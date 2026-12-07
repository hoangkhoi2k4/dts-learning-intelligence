"""
Script nạp dữ liệu pháp luật giao thông đã tiền xử lý vào bảng legal_knowledge_chunk (PostgreSQL).
Hỗ trợ kiểm tra hợp lệ vector/schema, nạp theo batch trong 1 transaction (atomic), và chế độ --dry-run.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import sys
from typing import Any

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from scripts.legal_preprocessing.config import DEFAULT_OUTPUT_DIR, DOCUMENT_PRESETS, REBUILD_DOC_KEYS
from scripts.legal_preprocessing.embedder import validate_embedding_vector

_COLUMN_LIMITS = {
    "document_title": 500,
    "document_number": 100,
    "chapter": 100,
    "article": 50,
    "clause": 50,
    "point": 50,
}


@dataclass(frozen=True)
class DatasetSource:
    file_path: Path
    default_doc_title: str
    default_doc_number: str


@dataclass(frozen=True)
class DatabaseConfig:
    host: str
    port: str
    dbname: str
    user: str
    password: str

    @classmethod
    def from_env(
        cls,
        *,
        password_override: str | None = None,
        require_password: bool = True,
    ) -> "DatabaseConfig":
        password = password_override if password_override is not None else os.getenv("DB_PASSWORD", "")
        if require_password and not password:
            raise ValueError(
                "Thiếu mật khẩu cơ sở dữ liệu. Vui lòng thiết lập biến môi trường DB_PASSWORD "
                "hoặc truyền --db-password (không lưu mật khẩu trong mã nguồn)."
            )
        return cls(
            host=os.getenv("DB_HOST", "localhost"),
            port=os.getenv("DB_PORT", "5434"),
            dbname=os.getenv("DB_NAME", "dts_learning_intelligence"),
            user=os.getenv("DB_USER", "postgres"),
            password=password,
        )


def normalize_varchar(value: Any, max_len: int) -> str | None:
    """Convert metadata value to stripped string bounded by PostgreSQL VARCHAR limit."""
    if value is None:
        return None
    text = str(value).strip()
    if not text:
        return None
    if len(text) > max_len:
        return text[:max_len]
    return text


def build_default_datasets(data_dir: Path | None = None) -> list[DatasetSource]:
    resolved_dir = data_dir or Path(os.getenv("LEGAL_DATA_DIR", str(DEFAULT_OUTPUT_DIR)))
    return [
        DatasetSource(
            file_path=resolved_dir / DOCUMENT_PRESETS["luat_36_2024"].final_json_name,
            default_doc_title="Luật Trật tự an toàn giao thông đường bộ 2024",
            default_doc_number=DOCUMENT_PRESETS["luat_36_2024"].document_number,
        ),
        DatasetSource(
            file_path=resolved_dir / DOCUMENT_PRESETS["nd_100_2019"].final_json_name,
            default_doc_title="Nghị định quy định xử phạt vi phạm hành chính giao thông",
            default_doc_number=DOCUMENT_PRESETS["nd_100_2019"].document_number,
        ),
    ]


def build_rebuild_datasets(data_dir: Path | None = None) -> list[DatasetSource]:
    resolved_dir = data_dir or Path(os.getenv("LEGAL_DATA_DIR", str(DEFAULT_OUTPUT_DIR)))
    datasets: list[DatasetSource] = []
    for key in REBUILD_DOC_KEYS:
        spec = DOCUMENT_PRESETS[key]
        datasets.append(
            DatasetSource(
                file_path=resolved_dir / f"{spec.output_prefix}_metadata.json",
                default_doc_title=spec.title,
                default_doc_number=spec.document_number,
            )
        )
    return datasets


def load_and_prepare_records(
    dataset: DatasetSource,
    *,
    expected_dim: int | None = 1024,
) -> list[tuple[Any, ...]]:
    """Load JSON chunks and validate fields & embedding vectors before DB insertion."""
    if not dataset.file_path.is_file():
        raise FileNotFoundError(f"Không tìm thấy file dữ liệu: {dataset.file_path}")

    with dataset.file_path.open("r", encoding="utf-8") as handle:
        items = json.load(handle)

    if not isinstance(items, list):
        raise ValueError(f"File {dataset.file_path} phải chứa một mảng JSON các chunk.")

    records: list[tuple[Any, ...]] = []
    for idx, item in enumerate(items):
        if not isinstance(item, dict):
            raise ValueError(f"Bản ghi #{idx} trong {dataset.file_path.name} không phải JSON object.")

        content = (item.get("content") or item.get("page_content") or "").strip()
        if not content:
            continue

        raw_meta = item.get("metadata") or {}
        if not isinstance(raw_meta, dict):
            raise ValueError(f"Metadata ở bản ghi #{idx} ({dataset.file_path.name}) không hợp lệ.")
        path_meta = raw_meta.get("path") or {}
        if not isinstance(path_meta, dict):
            path_meta = {}

        doc_num = normalize_varchar(
            path_meta.get("nghi_dinh") or raw_meta.get("so_hieu") or dataset.default_doc_number,
            _COLUMN_LIMITS["document_number"],
        )
        doc_title = normalize_varchar(
            raw_meta.get("ten_van_ban") or dataset.default_doc_title,
            _COLUMN_LIMITS["document_title"],
        )
        chapter = normalize_varchar(
            path_meta.get("chuong") or raw_meta.get("chuong"),
            _COLUMN_LIMITS["chapter"],
        )
        article = normalize_varchar(
            path_meta.get("dieu_so") if path_meta.get("dieu_so") is not None else raw_meta.get("dieu"),
            _COLUMN_LIMITS["article"],
        )
        clause = normalize_varchar(
            path_meta.get("khoan_so") if path_meta.get("khoan_so") is not None else raw_meta.get("khoan"),
            _COLUMN_LIMITS["clause"],
        )
        point = normalize_varchar(
            path_meta.get("diem_chu") if path_meta.get("diem_chu") is not None else raw_meta.get("diem"),
            _COLUMN_LIMITS["point"],
        )

        embedding = item.get("embedding")
        embedding_str: str | None = None
        if embedding is not None:
            validated_vec = validate_embedding_vector(embedding, expected_dim=expected_dim)
            embedding_str = json.dumps(validated_vec)

        records.append(
            (
                doc_title,
                doc_num,
                chapter,
                article,
                clause,
                point,
                content,
                json.dumps(raw_meta, ensure_ascii=False),
                embedding_str,
                "VALID",
            )
        )

    return records


def import_datasets(
    datasets: list[DatasetSource],
    db_config: DatabaseConfig | None,
    *,
    force: bool = False,
    replace_all: bool = False,
    dry_run: bool = False,
    batch_size: int = 500,
    expected_dim: int | None = 1024,
) -> int:
    """Validate and atomically import legal knowledge chunks into PostgreSQL."""
    prepared_batches: list[tuple[DatasetSource, list[tuple[Any, ...]]]] = []
    total_records = 0

    for dataset in datasets:
        records = load_and_prepare_records(dataset, expected_dim=expected_dim)
        prepared_batches.append((dataset, records))
        total_records += len(records)
        print(f"[VALIDATED] {dataset.file_path.name}: {len(records)} bản ghi hợp lệ.")

    if dry_run:
        print(f"[DRY-RUN] Tổng {total_records} bản ghi sẵn sàng nạp (không ghi vào DB).")
        return total_records

    if db_config is None:
        raise ValueError("Cần DatabaseConfig khi chạy chế độ ghi DB.")

    import psycopg2
    from psycopg2.extras import execute_values

    conn = psycopg2.connect(
        host=db_config.host,
        port=db_config.port,
        dbname=db_config.dbname,
        user=db_config.user,
        password=db_config.password,
    )
    conn.autocommit = False

    insert_sql = """
    INSERT INTO legal_knowledge_chunk (
        document_title, document_number, chapter, article, clause, point, content, metadata, embedding, validity_status
    ) VALUES %s
    """

    try:
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) FROM legal_knowledge_chunk;")
            existing_count = cur.fetchone()[0]
            if replace_all:
                cur.execute("DELETE FROM legal_knowledge_chunk;")
                print(f"[REPLACE] Đã xóa {existing_count} bản ghi cũ trong legal_knowledge_chunk (cùng transaction).")
            elif existing_count > 0 and not force:
                print(
                    f"[SKIP] Bảng legal_knowledge_chunk đã có sẵn {existing_count} bản ghi. "
                    "Dùng --force nếu muốn nạp bổ sung."
                )
                return 0

            for dataset, records in prepared_batches:
                if not records:
                    continue
                execute_values(cur, insert_sql, records, page_size=batch_size)
                print(f"[INSERTED] {len(records)} bản ghi từ {dataset.file_path.name}")

            cur.execute(
                "UPDATE legal_knowledge_chunk "
                "SET content_tsv = to_tsvector('simple', content) "
                "WHERE content_tsv IS NULL;"
            )

        conn.commit()
        print(f"[DONE] Nạp thành công {total_records} bản ghi và cập nhật chỉ mục TSVECTOR.")
        return total_records
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Nạp dữ liệu pháp luật giao thông đã tiền xử lý vào bảng legal_knowledge_chunk."
    )
    parser.add_argument(
        "--data-dir",
        type=Path,
        default=None,
        help="Thư mục chứa data4.json và data3.json (mặc định: LEGAL_DATA_DIR hoặc scripts/legal_preprocessing/output).",
    )
    parser.add_argument(
        "--db-password",
        default=None,
        help="Mật khẩu PostgreSQL (khuyến nghị truyền qua biến môi trường DB_PASSWORD).",
    )
    parser.add_argument(
        "--batch-size",
        type=int,
        default=500,
        help="Số bản ghi mỗi batch execute_values (mặc định: 500).",
    )
    parser.add_argument(
        "--expected-dim",
        type=int,
        default=1024,
        help="Số chiều vector kỳ vọng (mặc định: 1024 cho BAAI/bge-m3; truyền 0 để bỏ kiểm tra số chiều).",
    )
    parser.add_argument(
        "--dataset",
        choices=["default", "rebuild"],
        default="default",
        help="Bộ dữ liệu cần nạp: 'default' (data4/data3) hoặc 'rebuild' (4 *_metadata.json hiện hành).",
    )
    parser.add_argument(
        "--replace-all",
        action="store_true",
        help="Xóa toàn bộ legal_knowledge_chunk hiện có và nạp mới hoàn toàn trong cùng 1 transaction.",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="Cho phép nạp ngay cả khi bảng legal_knowledge_chunk đã có dữ liệu.",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Chỉ đọc và kiểm tra hợp lệ dữ liệu JSON/vector, không kết nối hay ghi DB.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    datasets = build_rebuild_datasets(args.data_dir) if args.dataset == "rebuild" else build_default_datasets(args.data_dir)
    expected_dim = None if args.expected_dim == 0 else args.expected_dim
    db_config = None if args.dry_run else DatabaseConfig.from_env(
        password_override=args.db_password,
        require_password=True,
    )

    try:
        import_datasets(
            datasets,
            db_config,
            force=args.force,
            replace_all=args.replace_all,
            dry_run=args.dry_run,
            batch_size=args.batch_size,
            expected_dim=expected_dim,
        )
    except Exception as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
