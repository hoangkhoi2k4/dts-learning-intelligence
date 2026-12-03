"""Flatten hierarchical legal tree into contextual chunks ready for metadata enrichment."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any


def flatten_legal_tree(
    tree_data: dict[str, Any],
    output_json_path: str | Path | None = None,
) -> list[dict[str, str]]:
    """Flatten a parsed legal tree into granular Điểm/Khoản chunks preserving parent context."""
    flattened: list[dict[str, str]] = []

    for chuong_key, chuong_val in tree_data.items():
        chuong_title = (chuong_val.get("title") or "").strip()
        ten_chuong = f"{chuong_key}. {chuong_title}".strip() if chuong_title else chuong_key

        content = chuong_val.get("content", {})
        for content_key, content_val in content.items():
            if content_key.startswith("Mục"):
                muc_title = (content_val.get("title") or "").strip()
                ten_muc = f"{content_key}. {muc_title}" if muc_title else content_key
                for dieu_key, dieu_val in content_val.get("articles", {}).items():
                    _process_dieu(ten_chuong, ten_muc, dieu_key, dieu_val, flattened)
            elif content_key.startswith("Điều"):
                _process_dieu(ten_chuong, "", content_key, content_val, flattened)

    if output_json_path is not None:
        target = Path(output_json_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("w", encoding="utf-8") as handle:
            json.dump(flattened, handle, ensure_ascii=False, indent=4)

    return flattened


def _process_dieu(
    ten_chuong: str,
    ten_muc: str,
    dieu_key: str,
    dieu_val: dict[str, Any],
    flattened: list[dict[str, str]],
) -> None:
    dieu_title = (dieu_val.get("title") or "").strip()
    ten_dieu = f"{dieu_key}. {dieu_title}".strip() if dieu_title else f"{dieu_key}."
    dieu_desc = (dieu_val.get("description") or "").strip()
    clauses = dieu_val.get("clauses", {})

    # Case 1: Article has description only and no clauses.
    if not clauses and dieu_desc:
        page_content = " - ".join(filter(None, [ten_chuong, ten_muc, ten_dieu, dieu_desc]))
        flattened.append(
            {
                "chuong": ten_chuong,
                "muc": ten_muc,
                "dieu": ten_dieu,
                "khoan": "",
                "diem": "",
                "noi_dung_chi_tiet": dieu_desc,
                "page_content": page_content,
            }
        )
        return

    for khoan_key, khoan_val in clauses.items():
        khoan_text = (khoan_val.get("raw_text") or "").strip()
        context_parts = [part for part in (dieu_desc, khoan_text) if part]
        context_str = "\n".join(context_parts)
        points = khoan_val.get("points", {})

        # Case 2: Clause decomposes into Points (a, b, c, đ...). Prepend parent context.
        if points:
            for point_key, point_text in points.items():
                diem_label = f"Điểm {point_key}"
                clean_point = (point_text or "").strip()
                # Guard against pre-prefixed point text from legacy inputs.
                clean_point = clean_point.removeprefix(f"{point_key})").strip()
                noi_dung_chi_tiet = f"{context_str}\n{point_key}) {clean_point}".strip()
                page_content = " - ".join(
                    filter(None, [ten_chuong, ten_muc, ten_dieu, khoan_key, diem_label, noi_dung_chi_tiet])
                )
                flattened.append(
                    {
                        "chuong": ten_chuong,
                        "muc": ten_muc,
                        "dieu": ten_dieu,
                        "khoan": khoan_key,
                        "diem": diem_label,
                        "noi_dung_chi_tiet": noi_dung_chi_tiet,
                        "page_content": page_content,
                    }
                )
            continue

        # Case 3: Clause is the smallest structural unit.
        page_content = " - ".join(filter(None, [ten_chuong, ten_muc, ten_dieu, khoan_key, context_str]))
        flattened.append(
            {
                "chuong": ten_chuong,
                "muc": ten_muc,
                "dieu": ten_dieu,
                "khoan": khoan_key,
                "diem": "",
                "noi_dung_chi_tiet": context_str,
                "page_content": page_content,
            }
        )
