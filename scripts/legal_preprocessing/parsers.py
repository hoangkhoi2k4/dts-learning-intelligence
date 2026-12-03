"""Parsers for extracting hierarchical legal structure from PDF and DOCX documents."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any, Iterable

_NOISE_LINE_RE = re.compile(
    r"^CÔNG BÁO.*|^-?\s*\d+\s*-?$|^Trang\s+\d+|^\(Tiếp.*Công báo.*",
    re.IGNORECASE,
)
_CHUONG_RE = re.compile(r"^(Chương\s+[IVXLCDM]+)[\.\:\s]*(.*)", re.IGNORECASE)
_MUC_RE = re.compile(r"^(Mục\s+\d+)[\.\:\s]*(.*)", re.IGNORECASE)
_DIEU_RE = re.compile(r"^(Điều\s*\d+)[\.\:\s]*(.*)", re.IGNORECASE)
_KHOAN_RE = re.compile(r"^(\d+)[\.\:]\s+(.*)")
_DIEM_RE = re.compile(r"^([a-zđ])\)\s*(.*)")


def _normalize_line(text: str) -> str:
    return re.sub(r"\s+", " ", text).strip()


def _is_uppercase_heading(text: str) -> bool:
    return any(ch.isalpha() for ch in text) and text == text.upper()


def _get_dieu_target(
    tree: dict[str, Any],
    chuong: str,
    muc: str | None,
    dieu: str,
) -> dict[str, Any]:
    if muc:
        return tree[chuong]["content"][muc]["articles"][dieu]
    return tree[chuong]["content"][dieu]


def _append_continuation(
    tree: dict[str, Any],
    line: str,
    *,
    source_mode: str,
    curr_chuong: str | None,
    curr_muc: str | None,
    curr_dieu: str | None,
    curr_khoan: str | None,
    curr_diem: str | None,
) -> None:
    if curr_chuong is None:
        return

    if curr_khoan and curr_dieu:
        target_khoan = _get_dieu_target(tree, curr_chuong, curr_muc, curr_dieu)["clauses"][curr_khoan]
        if curr_diem:
            existing = target_khoan["points"][curr_diem]
            target_khoan["points"][curr_diem] = f"{existing} {line}".strip()
        else:
            target_khoan["raw_text"] = f"{target_khoan['raw_text']} {line}".strip()
        return

    if curr_dieu:
        target_dieu = _get_dieu_target(tree, curr_chuong, curr_muc, curr_dieu)
        if source_mode == "pdf" and not target_dieu["description"] and line[0].islower():
            target_dieu["title"] = f"{target_dieu['title']} {line}".strip()
        elif target_dieu["description"]:
            target_dieu["description"] = f"{target_dieu['description']} {line}"
        else:
            target_dieu["description"] = line
        return

    if curr_muc:
        target_muc = tree[curr_chuong]["content"][curr_muc]
        if source_mode == "pdf" or _is_uppercase_heading(line):
            target_muc["title"] = f"{target_muc['title']} {line}".strip()
        return

    if source_mode == "pdf" or _is_uppercase_heading(line):
        tree[curr_chuong]["title"] = f"{tree[curr_chuong]['title']} {line}".strip()


def parse_lines_to_tree(lines: Iterable[str], *, source_mode: str = "pdf") -> dict[str, Any]:
    """Parse normalized text lines into a Chương -> Mục -> Điều -> Khoản -> Điểm tree."""
    if source_mode not in {"pdf", "docx"}:
        raise ValueError(f"Unsupported source_mode: {source_mode}")

    tree: dict[str, Any] = {}
    curr_chuong: str | None = None
    curr_muc: str | None = None
    curr_dieu: str | None = None
    curr_khoan: str | None = None
    curr_diem: str | None = None

    for raw_line in lines:
        line = _normalize_line(raw_line)
        if not line:
            continue
        if source_mode == "pdf" and _NOISE_LINE_RE.match(line):
            continue

        match_chuong = _CHUONG_RE.match(line)
        if match_chuong:
            raw_chuong = _normalize_line(match_chuong.group(1))
            curr_chuong = raw_chuong.upper() if source_mode == "pdf" else raw_chuong
            title = match_chuong.group(2).strip()
            if curr_chuong not in tree:
                tree[curr_chuong] = {"title": title, "content": {}}
            elif title and not tree[curr_chuong]["title"]:
                tree[curr_chuong]["title"] = title
            curr_muc = curr_dieu = curr_khoan = curr_diem = None
            continue

        match_muc = _MUC_RE.match(line)
        if match_muc and curr_chuong is not None:
            curr_muc = _normalize_line(match_muc.group(1)).capitalize()
            if curr_muc not in tree[curr_chuong]["content"]:
                tree[curr_chuong]["content"][curr_muc] = {
                    "title": match_muc.group(2).strip(),
                    "articles": {},
                }
            curr_dieu = curr_khoan = curr_diem = None
            continue

        match_dieu = _DIEU_RE.match(line)
        if match_dieu and curr_chuong is not None:
            curr_dieu = re.sub(r"Điều\s*(\d+)", r"Điều \1", match_dieu.group(1), flags=re.IGNORECASE)
            parent = tree[curr_chuong]["content"]
            if curr_muc:
                if curr_muc not in parent:
                    parent[curr_muc] = {"title": "", "articles": {}}
                parent = parent[curr_muc]["articles"]
            parent[curr_dieu] = {
                "title": match_dieu.group(2).strip(),
                "description": "",
                "clauses": {},
            }
            curr_khoan = curr_diem = None
            continue

        match_khoan = _KHOAN_RE.match(line)
        if match_khoan and curr_chuong is not None and curr_dieu is not None:
            curr_khoan = f"Khoản {match_khoan.group(1)}"
            target_dieu = _get_dieu_target(tree, curr_chuong, curr_muc, curr_dieu)
            target_dieu["clauses"][curr_khoan] = {"raw_text": line, "points": {}}
            curr_diem = None
            continue

        match_diem = _DIEM_RE.match(line)
        if match_diem and curr_chuong is not None and curr_dieu is not None and curr_khoan is not None:
            curr_diem = match_diem.group(1)
            point_body = match_diem.group(2).strip()
            target_khoan = _get_dieu_target(tree, curr_chuong, curr_muc, curr_dieu)["clauses"][curr_khoan]
            target_khoan["points"][curr_diem] = point_body
            continue

        _append_continuation(
            tree,
            line,
            source_mode=source_mode,
            curr_chuong=curr_chuong,
            curr_muc=curr_muc,
            curr_dieu=curr_dieu,
            curr_khoan=curr_khoan,
            curr_diem=curr_diem,
        )

    return tree


def parse_pdf_to_tree(pdf_path: str | Path, output_json_path: str | Path | None = None) -> dict[str, Any]:
    """Extract text lines from a PDF legal document and build its hierarchical tree."""
    try:
        import pdfplumber
    except ImportError as exc:
        raise ImportError(
            "Thiếu thư viện 'pdfplumber'. Cài đặt bằng: pip install -r scripts/legal_preprocessing/requirements.txt"
        ) from exc

    source = Path(pdf_path)
    if not source.is_file():
        raise FileNotFoundError(f"Không tìm thấy file PDF: {source}")

    lines: list[str] = []
    with pdfplumber.open(source) as pdf:
        for page in pdf.pages:
            text = page.extract_text()
            if text:
                lines.extend(text.split("\n"))

    tree = parse_lines_to_tree(lines, source_mode="pdf")
    if output_json_path is not None:
        _write_json(output_json_path, tree)
    return tree


def parse_docx_to_tree(docx_path: str | Path, output_json_path: str | Path | None = None) -> dict[str, Any]:
    """Extract paragraphs from a DOCX legal document and build its hierarchical tree."""
    try:
        import docx
    except ImportError as exc:
        raise ImportError(
            "Thiếu thư viện 'python-docx'. Cài đặt bằng: pip install -r scripts/legal_preprocessing/requirements.txt"
        ) from exc

    source = Path(docx_path)
    if not source.is_file():
        raise FileNotFoundError(f"Không tìm thấy file DOCX: {source}")

    document = docx.Document(str(source))
    lines = [para.text for para in document.paragraphs]
    tree = parse_lines_to_tree(lines, source_mode="docx")
    if output_json_path is not None:
        _write_json(output_json_path, tree)
    return tree


def parse_document_to_tree(
    input_path: str | Path,
    source_type: str | None = None,
    output_json_path: str | Path | None = None,
) -> dict[str, Any]:
    """Dispatch parsing based on explicit source_type or file extension."""
    path = Path(input_path)
    resolved_type = (source_type or path.suffix.lstrip(".")).lower()
    if resolved_type == "pdf":
        return parse_pdf_to_tree(path, output_json_path=output_json_path)
    if resolved_type == "docx":
        return parse_docx_to_tree(path, output_json_path=output_json_path)
    raise ValueError(f"Định dạng nguồn không được hỗ trợ: {resolved_type}")


def _write_json(output_path: str | Path, payload: Any) -> None:
    target = Path(output_path)
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=4)
