"""Unified CLI runner for the legal document preprocessing pipeline."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path
from typing import Sequence

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.legal_preprocessing.config import (
    DEFAULT_OUTPUT_DIR,
    DEFAULT_RAW_DIR,
    DOCUMENT_PRESETS,
    REBUILD_DOC_KEYS,
    DocumentSpec,
)
from scripts.legal_preprocessing.embedder import embed_documents
from scripts.legal_preprocessing.flattener import flatten_legal_tree
from scripts.legal_preprocessing.metadata_extractor import extract_chunk_metadata
from scripts.legal_preprocessing.parsers import parse_documents_to_tree


def process_document(
    spec: DocumentSpec,
    *,
    input_path: Path | Sequence[Path],
    output_dir: Path,
    skip_embed: bool = False,
    model_name: str = "BAAI/bge-m3",
    batch_size: int = 32,
) -> Path:
    """Run Stages 1-4 (or 1-3 when skip_embed=True) for a single legal document."""
    output_dir.mkdir(parents=True, exist_ok=True)
    input_paths = [input_path] if isinstance(input_path, Path) else list(input_path)

    tree_path = output_dir / f"{spec.output_prefix}_tree.json"
    flat_path = output_dir / f"{spec.output_prefix}_flattened.json"
    meta_path = output_dir / f"{spec.output_prefix}_metadata.json"
    final_path = output_dir / spec.final_json_name

    joined_names = " + ".join(path.name for path in input_paths)
    print(f"[1/4] Parsing {joined_names} ({spec.source_type.upper()}) -> {tree_path.name}")
    tree = parse_documents_to_tree(input_paths, source_type=spec.source_type, output_json_path=tree_path)

    print(f"[2/4] Flattening hierarchical tree -> {flat_path.name}")
    flattened = flatten_legal_tree(tree, output_json_path=flat_path)

    print(f"[3/4] Extracting metadata ({spec.document_number}) -> {meta_path.name}")
    enriched = extract_chunk_metadata(
        flattened,
        document_title=spec.title,
        document_number=spec.document_number,
        doc_category=spec.doc_category,
        output_json_path=meta_path,
    )
    print(f"      Generated {len(enriched)} chunks.")

    if skip_embed:
        print("[4/4] Skipping embedding generation (--skip-embed enabled).")
        return meta_path

    print(f"[4/4] Generating embeddings with {model_name} -> {final_path.name}")
    embed_documents(
        enriched,
        model_name=model_name,
        batch_size=batch_size,
        output_json_path=final_path,
    )
    return final_path


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Pipeline tiền xử lý dữ liệu pháp luật giao thông cho dts-learning-intelligence."
    )
    parser.add_argument(
        "--doc",
        choices=[*DOCUMENT_PRESETS.keys(), "rebuild", "all"],
        default="all",
        help="Chọn văn bản cần xử lý (mặc định: all; 'rebuild' chỉ chạy 4 văn bản hiện hành).",
    )
    parser.add_argument(
        "--input",
        type=Path,
        default=None,
        help="Đường dẫn file đầu vào tùy chỉnh (chỉ dùng khi --doc là 1 văn bản cụ thể).",
    )
    parser.add_argument(
        "--raw-dir",
        type=Path,
        default=DEFAULT_RAW_DIR,
        help=f"Thư mục chứa file nguồn thô (mặc định: {DEFAULT_RAW_DIR}).",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=DEFAULT_OUTPUT_DIR,
        help=f"Thư mục xuất kết quả trung gian & JSON vector (mặc định: {DEFAULT_OUTPUT_DIR}).",
    )
    parser.add_argument(
        "--model",
        default="BAAI/bge-m3",
        help="Tên model SentenceTransformer dùng để embed (mặc định: BAAI/bge-m3).",
    )
    parser.add_argument(
        "--batch-size",
        type=int,
        default=32,
        help="Kích thước batch khi sinh vector embedding (mặc định: 32).",
    )
    parser.add_argument(
        "--skip-embed",
        action="store_true",
        help="Chỉ chạy Stage 1-3 (parse, flatten, metadata), bỏ qua bước sinh vector embedding.",
    )
    parser.add_argument(
        "--import-db",
        action="store_true",
        help="Sau khi sinh vector, gọi import_legal_data để nạp vào PostgreSQL.",
    )
    parser.add_argument(
        "--force-import",
        action="store_true",
        help="Cho phép nạp bổ sung ngay cả khi bảng legal_knowledge_chunk đã có dữ liệu.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.input is not None and args.doc in {"all", "rebuild"}:
        parser.error("--input chỉ dùng khi --doc chỉ định 1 văn bản cụ thể.")

    if args.import_db and args.skip_embed:
        parser.error("Không thể dùng đồng thời --import-db và --skip-embed vì DB cần vector embedding.")

    if args.doc == "all":
        selected_keys = list(DOCUMENT_PRESETS.keys())
    elif args.doc == "rebuild":
        selected_keys = list(REBUILD_DOC_KEYS)
    else:
        selected_keys = [args.doc]

    for key in selected_keys:
        spec = DOCUMENT_PRESETS[key]
        if args.input is not None:
            input_paths: Path | list[Path] = args.input
        else:
            input_paths = [
                args.raw_dir / spec.default_filename,
                *(args.raw_dir / extra for extra in spec.extra_filenames),
            ]
        process_document(
            spec,
            input_path=input_paths,
            output_dir=args.output_dir,
            skip_embed=args.skip_embed,
            model_name=args.model,
            batch_size=args.batch_size,
        )

    if args.import_db:
        from scripts.import_legal_data import DatabaseConfig, build_default_datasets, import_datasets

        db_config = DatabaseConfig.from_env(require_password=True)
        datasets = build_default_datasets(args.output_dir)
        import_datasets(datasets, db_config, force=args.force_import)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
