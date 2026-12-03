"""Document configuration presets for the legal preprocessing pipeline."""

from dataclasses import dataclass
from pathlib import Path

PACKAGE_DIR = Path(__file__).resolve().parent
DEFAULT_RAW_DIR = PACKAGE_DIR / "raw"
DEFAULT_OUTPUT_DIR = PACKAGE_DIR / "output"


@dataclass(frozen=True)
class DocumentSpec:
    """Configuration describing a legal source document to preprocess."""

    key: str
    title: str
    document_number: str
    source_type: str  # "pdf" or "docx"
    default_filename: str
    doc_category: str  # "law" or "decree"
    output_prefix: str
    final_json_name: str


DOCUMENT_PRESETS: dict[str, DocumentSpec] = {
    "luat_36_2024": DocumentSpec(
        key="luat_36_2024",
        title="Luật Trật tự, an toàn giao thông đường bộ",
        document_number="36/2024/QH15",
        source_type="pdf",
        default_filename="36-2024-qh15.pdf",
        doc_category="law",
        output_prefix="quy_dinh_ve_luat_giao_thong",
        final_json_name="data4.json",
    ),
    "nd_100_2019": DocumentSpec(
        key="nd_100_2019",
        title="Nghị định Quy định xử phạt vi phạm hành chính trong lĩnh vực giao thông đường bộ và đường sắt",
        document_number="100/2019/NĐ-CP",
        source_type="docx",
        default_filename="100_2019_ND-CP_426369.docx",
        doc_category="decree",
        output_prefix="quy_dinh_xu_phat",
        final_json_name="data3.json",
    ),
}
