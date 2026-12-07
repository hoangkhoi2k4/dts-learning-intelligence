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
    doc_category: str  # "law", "decree", "decree_road", or "circular"
    output_prefix: str
    final_json_name: str
    extra_filenames: tuple[str, ...] = ()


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
    "tt_38_2024": DocumentSpec(
        key="tt_38_2024",
        title="Thông tư quy định về tốc độ và khoảng cách an toàn của xe cơ giới, xe máy chuyên dùng tham gia giao thông trên đường bộ",
        document_number="38/2024/TT-BGTVT",
        source_type="pdf",
        default_filename="38-bgtvt.pdf",
        doc_category="circular",
        output_prefix="quy_dinh_toc_do_khoang_cach_38_2024",
        final_json_name="data_38_2024.json",
    ),
    "nd_168_2024": DocumentSpec(
        key="nd_168_2024",
        title="Nghị định quy định xử phạt vi phạm hành chính về trật tự, an toàn giao thông trong lĩnh vực giao thông đường bộ; trừ điểm, phục hồi điểm giấy phép lái xe",
        document_number="168/2024/NĐ-CP",
        source_type="docx",
        default_filename="168-2024-nd-cp-p1.docx",
        extra_filenames=("168-2024-nd-cp-p2.docx",),
        doc_category="decree_road",
        output_prefix="quy_dinh_xu_phat_168_2024",
        final_json_name="data_168_2024.json",
    ),
    "tt_12_2025": DocumentSpec(
        key="tt_12_2025",
        title="Thông tư quy định về sát hạch, cấp giấy phép lái xe; cấp, sử dụng giấy phép lái xe quốc tế",
        document_number="12/2025/TT-BCA",
        source_type="docx",
        default_filename="12-2025-tt-bca.docx",
        doc_category="circular",
        output_prefix="quy_dinh_sat_hach_gplx_12_2025",
        final_json_name="data_12_2025.json",
    ),
}

REBUILD_DOC_KEYS: tuple[str, ...] = (
    "luat_36_2024",
    "tt_38_2024",
    "nd_168_2024",
    "tt_12_2025",
)
