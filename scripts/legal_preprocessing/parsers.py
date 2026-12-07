"""Parsers for extracting hierarchical legal structure from PDF and DOCX documents."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any, Iterable, Sequence

_NOISE_LINE_RE = re.compile(
    r"^CÔNG BÁO.*|^-?\s*\d+\s*-?$|^Trang\s+\d+|^\(Tiếp.*Công báo.*|^VĂN BẢN QUY PHẠM PHÁP LUẬT$",
    re.IGNORECASE,
)
_END_OF_BODY_RE = re.compile(
    r"^(?:Nơi nhận:|TM\.\s*CHÍNH PHỦ|CHỦ TỊCH QUỐC HỘI|(?:KT\.\s*)?BỘ TRƯỞNG|Phụ lục(?:\s+[IVXLCDM0-9]+)?)$"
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
        if _NOISE_LINE_RE.match(line):
            continue
        if curr_dieu is not None and _END_OF_BODY_RE.match(line):
            break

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


def _clean_table_rows(raw_table: list[list[str | None]]) -> list[list[str]]:
    cleaned: list[list[str]] = []
    for row in raw_table:
        cells = [_normalize_line(cell or "") for cell in row]
        if any(cells):
            cleaned.append(cells)
    return cleaned


def _format_speed_table(rows: list[list[str]]) -> str:
    header = rows[0]
    sub_header = rows[1] if len(rows) > 1 else []
    col1 = sub_header[1] if len(sub_header) > 1 and sub_header[1] and not any(ch.isdigit() for ch in sub_header[1]) else (
        header[1] if len(header) > 1 and header[1] and "tối đa (km/h)" not in header[1].lower()
        else "Đường đôi; đường một chiều có từ hai làn xe cơ giới trở lên"
    )
    col2 = sub_header[2] if len(sub_header) > 2 and sub_header[2] and not any(ch.isdigit() for ch in sub_header[2]) else (
        header[2] if len(header) > 2 and header[2]
        else "Đường hai chiều; đường một chiều có một làn xe cơ giới"
    )
    formatted_rows: list[str] = []
    for row in rows[1:]:
        if len(row) < 3:
            continue
        vehicle, speed_dual, speed_single = row[0], row[1], row[2]
        if not vehicle or not (any(ch.isdigit() for ch in speed_dual) or any(ch.isdigit() for ch in speed_single)):
            continue
        formatted_rows.append(
            f"- {vehicle}: {col1} tối đa {speed_dual} km/h; {col2} tối đa {speed_single} km/h."
        )
    return "\n".join(formatted_rows)


def _format_distance_table(rows: list[list[str]]) -> str:
    formatted_rows: list[str] = []
    for row in rows[1:]:
        if len(row) < 2:
            continue
        speed_range, distance = row[0], row[1]
        if not speed_range or not any(ch.isdigit() for ch in distance):
            continue
        formatted_rows.append(
            f"- Vận tốc lưu hành {speed_range} km/h: khoảng cách an toàn tối thiểu {distance} m."
        )
    return "\n".join(formatted_rows)


def _iter_tree_articles(tree: dict[str, Any]) -> Iterable[tuple[str, dict[str, Any]]]:
    for chapter_data in tree.values():
        content = chapter_data.get("content", {})
        for key, value in content.items():
            if key.startswith("Mục "):
                for dieu_key, dieu_data in value.get("articles", {}).items():
                    yield dieu_key, dieu_data
            else:
                yield key, value


def _enrich_tt38_tables(pdf: Any, tree: dict[str, Any]) -> None:
    """Replace wrapped table text in 38/2024/TT-BGTVT with structured pdfplumber tables."""
    speed_tables: list[str] = []
    distance_tables: list[str] = []

    for page in pdf.pages:
        for raw_table in page.extract_tables() or []:
            rows = _clean_table_rows(raw_table)
            if len(rows) < 2 or not rows[0]:
                continue
            first_header = rows[0][0].lower()
            if "loại xe cơ giới" in first_header:
                formatted = _format_speed_table(rows)
                if formatted:
                    speed_tables.append(formatted)
            elif "tốc độ lưu hành" in first_header or "vận tốc lưu hành" in first_header:
                formatted = _format_distance_table(rows)
                if formatted:
                    distance_tables.append(formatted)

    if not speed_tables and not distance_tables:
        return

    articles = dict(_iter_tree_articles(tree))
    dieu_6 = articles.get("Điều 6")
    if dieu_6:
        clauses_6 = dieu_6.get("clauses", {})
        if len(speed_tables) >= 1 and "Khoản 1" in clauses_6:
            clauses_6["Khoản 1"]["raw_text"] = (
                "1. Tốc độ tối đa cho phép xe cơ giới tham gia giao thông trong khu vực đông dân cư "
                "(trừ các xe được quy định tại Điều 7 và Điều 8 Thông tư 38/2024/TT-BGTVT):\n"
                f"{speed_tables[0]}"
            )
        if len(speed_tables) >= 2 and "Khoản 2" in clauses_6:
            clauses_6["Khoản 2"]["raw_text"] = (
                "2. Tốc độ tối đa cho phép xe cơ giới tham gia giao thông ngoài khu vực đông dân cư "
                "(trừ các xe được quy định tại Điều 7 và Điều 8 Thông tư 38/2024/TT-BGTVT):\n"
                f"{speed_tables[1]}"
            )

    dieu_11 = articles.get("Điều 11")
    if dieu_11 and distance_tables:
        khoan_2 = dieu_11.get("clauses", {}).get("Khoản 2")
        if khoan_2 and "a" in khoan_2.get("points", {}):
            khoan_2["points"]["a"] = (
                "Khi mặt đường khô ráo, khoảng cách an toàn ứng với mỗi tốc độ được quy định như sau:\n"
                f"{distance_tables[0]}"
            )


def parse_pdf_to_tree(pdf_path: str | Path, output_json_path: str | Path | None = None) -> dict[str, Any]:
    """Extract text lines from a PDF legal document and build its hierarchical tree."""
    return parse_pdfs_to_tree([pdf_path], output_json_path=output_json_path)


def parse_pdfs_to_tree(
    pdf_paths: Sequence[str | Path],
    output_json_path: str | Path | None = None,
) -> dict[str, Any]:
    """Extract text lines from one or more PDF files and build a single hierarchical tree."""
    try:
        import pdfplumber
    except ImportError as exc:
        raise ImportError(
            "Thiếu thư viện 'pdfplumber'. Cài đặt bằng: pip install -r scripts/legal_preprocessing/requirements.txt"
        ) from exc

    lines: list[str] = []
    opened_pdfs: list[Any] = []
    try:
        for pdf_path in pdf_paths:
            source = Path(pdf_path)
            if not source.is_file():
                raise FileNotFoundError(f"Không tìm thấy file PDF: {source}")
            pdf = pdfplumber.open(source)
            opened_pdfs.append(pdf)
            for page in pdf.pages:
                text = page.extract_text()
                if text:
                    lines.extend(text.split("\n"))

        tree = parse_lines_to_tree(lines, source_mode="pdf")
        for pdf in opened_pdfs:
            _enrich_tt38_tables(pdf, tree)
    finally:
        for pdf in opened_pdfs:
            pdf.close()

    if output_json_path is not None:
        _write_json(output_json_path, tree)
    return tree


def parse_docx_to_tree(docx_path: str | Path, output_json_path: str | Path | None = None) -> dict[str, Any]:
    """Extract paragraphs from a DOCX legal document and build its hierarchical tree."""
    return parse_docxs_to_tree([docx_path], output_json_path=output_json_path)


def parse_docxs_to_tree(
    docx_paths: Sequence[str | Path],
    output_json_path: str | Path | None = None,
) -> dict[str, Any]:
    """Extract paragraphs from one or more DOCX files and build a single hierarchical tree."""
    try:
        import docx
    except ImportError as exc:
        raise ImportError(
            "Thiếu thư viện 'python-docx'. Cài đặt bằng: pip install -r scripts/legal_preprocessing/requirements.txt"
        ) from exc

    lines: list[str] = []
    for docx_path in docx_paths:
        source = Path(docx_path)
        if not source.is_file():
            raise FileNotFoundError(f"Không tìm thấy file DOCX: {source}")
        document = docx.Document(str(source))
        lines.extend(para.text for para in document.paragraphs)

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
    return parse_documents_to_tree([input_path], source_type=source_type, output_json_path=output_json_path)


def parse_documents_to_tree(
    input_paths: Sequence[str | Path],
    source_type: str | None = None,
    output_json_path: str | Path | None = None,
) -> dict[str, Any]:
    """Dispatch parsing for one or more sequential files of the same legal document."""
    if not input_paths:
        raise ValueError("Cần ít nhất một file đầu vào để phân tích.")
    first_path = Path(input_paths[0])
    resolved_type = (source_type or first_path.suffix.lstrip(".")).lower()
    if resolved_type == "pdf":
        return parse_pdfs_to_tree(input_paths, output_json_path=output_json_path)
    if resolved_type == "docx":
        return parse_docxs_to_tree(input_paths, output_json_path=output_json_path)
    raise ValueError(f"Định dạng nguồn không được hỗ trợ: {resolved_type}")


def _write_json(output_path: str | Path, payload: Any) -> None:
    target = Path(output_path)
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=4)
