"""Rule-based metadata extraction for flattened legal knowledge chunks."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

_CHUONG_META_RE = re.compile(r"CHƯƠNG\s+([IVXLCDM]+)[\.\:\s]*(.*)", re.IGNORECASE)
_MUC_META_RE = re.compile(r"Mục\s+(\d+)(?:\.|\:|\s|$)", re.IGNORECASE)
_DIEU_META_RE = re.compile(r"Điều\s+(\d+)\.?\s*(.*)", re.IGNORECASE)
_FINE_RANGE_RE = re.compile(
    r"Phạt tiền từ\s+([\d\.,]+\s*(?:triệu\s+)?đồng)\s+đến\s+([\d\.,]+\s*(?:triệu\s+)?đồng)",
    re.IGNORECASE,
)
_FINE_SINGLE_RE = re.compile(r"Phạt tiền\s+([\d\.,]+\s*(?:triệu\s+)?đồng)", re.IGNORECASE)

_SUBJECT_PATTERNS: tuple[tuple[str, str], ...] = (
    ("xe ô tô", "xe ô tô"),
    ("xe mô tô", "xe mô tô"),
    ("xe gắn máy", "xe gắn máy"),
    ("xe máy điện", "xe máy điện"),
    ("người đi bộ", "người đi bộ"),
    ("xe đạp", "xe thô sơ (xe đạp, xe điện)"),
    ("máy kéo", "máy kéo, xe máy chuyên dùng"),
)

_SUPPLEMENTARY_PENALTY_KEYWORDS: tuple[str, ...] = (
    "tước quyền sử dụng",
    "tịch thu",
    "xử phạt bổ sung",
    "tạm giữ",
)


def _resolve_domain(doc_category: str, chuong_num: str | None) -> str:
    if doc_category in {"law", "circular", "decree_road"}:
        return "giao thông đường bộ"
    if chuong_num == "II":
        return "giao thông đường bộ"
    if chuong_num == "III":
        return "giao thông đường sắt"
    return "chung"


def _extract_fine_amount(noi_dung: str) -> str | None:
    range_match = _FINE_RANGE_RE.search(noi_dung)
    if range_match:
        return f"{range_match.group(1).strip()} - {range_match.group(2).strip()}"
    single_match = _FINE_SINGLE_RE.search(noi_dung)
    if single_match:
        return single_match.group(1).strip()
    return None


def extract_chunk_metadata(
    flattened_chunks: list[dict[str, Any]],
    *,
    document_title: str,
    document_number: str,
    doc_category: str = "law",
    output_json_path: str | Path | None = None,
) -> list[dict[str, Any]]:
    """Enrich flattened chunks with structured legal hierarchy, subjects, and penalty metadata."""
    enriched_docs: list[dict[str, Any]] = []

    for item in flattened_chunks:
        chuong_num: str | None = None
        ten_chuong: str | None = None
        chuong_match = _CHUONG_META_RE.search(item.get("chuong") or "")
        if chuong_match:
            chuong_num = chuong_match.group(1).upper()
            ten_chuong = chuong_match.group(2).strip()

        muc: str | None = None
        muc_match = _MUC_META_RE.match(item.get("muc") or "")
        if muc_match:
            muc = muc_match.group(1)

        dieu_num: int | None = None
        ten_dieu: str | None = None
        doi_tuong: list[str] = []
        dieu_match = _DIEU_META_RE.match(item.get("dieu") or "")
        if dieu_match:
            dieu_num = int(dieu_match.group(1))
            ten_dieu = dieu_match.group(2).strip()
            ten_dieu_lower = ten_dieu.lower()
            doi_tuong = [label for kw, label in _SUBJECT_PATTERNS if kw in ten_dieu_lower]

        khoan_str = (item.get("khoan") or "").strip()
        khoan_num = khoan_str.replace("Khoản ", "").strip() if khoan_str else None

        diem_str = (item.get("diem") or "").strip()
        diem_num = diem_str.replace("Điểm ", "").strip() if diem_str else None

        noi_dung = item.get("noi_dung_chi_tiet") or ""
        noi_dung_lower = noi_dung.lower()

        enriched_docs.append(
            {
                "page_content": item.get("page_content", ""),
                "metadata": {
                    "chuong": chuong_num,
                    "ten_chuong": ten_chuong,
                    "muc": muc,
                    "dieu": dieu_num,
                    "ten_dieu": ten_dieu,
                    "khoan": khoan_num or None,
                    "diem": diem_num or None,
                    "linh_vuc": _resolve_domain(doc_category, chuong_num),
                    "doi_tuong": doi_tuong,
                    "muc_phat_tien": _extract_fine_amount(noi_dung),
                    "hinh_phat_bo_sung": any(kw in noi_dung_lower for kw in _SUPPLEMENTARY_PENALTY_KEYWORDS),
                    "ten_van_ban": document_title,
                    "so_hieu": document_number,
                },
            }
        )

    if output_json_path is not None:
        target = Path(output_json_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("w", encoding="utf-8") as handle:
            json.dump(enriched_docs, handle, ensure_ascii=False, indent=4)

    return enriched_docs
