"""Offline unit tests for legal_preprocessing and import_legal_data."""

from __future__ import annotations

import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from scripts.import_legal_data import (
    DatabaseConfig,
    DatasetSource,
    import_datasets,
    load_and_prepare_records,
    normalize_varchar,
)
from scripts.legal_preprocessing.embedder import validate_embedding_vector
from scripts.legal_preprocessing.flattener import flatten_legal_tree
from scripts.legal_preprocessing.metadata_extractor import extract_chunk_metadata
from scripts.legal_preprocessing.parsers import parse_lines_to_tree


class TestLegalParsers(unittest.TestCase):
    def test_pdf_parser_filters_noise_fixes_dieu_and_supports_vietnamese_diem_d(self) -> None:
        lines = [
            "QUỐC HỘI",  # Preamble before Chương I must not crash
            "CÔNG BÁO/Số 123 + 124/Ngày 01-01-2025",
            "CHƯƠNG I. NHỮNG QUY ĐỊNH CHUNG",
            "Trang 1",
            "Điều10. Quy tắc nhường đường",
            "tại nơi giao nhau",
            "1. Người điều khiển phương tiện phải giảm tốc độ:",
            "d) Nhường đường cho xe ưu tiên;",
            "đ) Tuân thủ hiệu lệnh của người điều khiển giao thông",
            "(Tiếp theo Công báo số 123)",
            "trên toàn tuyến đường.",
            "- 2 -",
        ]
        tree = parse_lines_to_tree(lines, source_mode="pdf")

        self.assertIn("CHƯƠNG I", tree)
        dieu10 = tree["CHƯƠNG I"]["content"]["Điều 10"]
        self.assertEqual(dieu10["title"], "Quy tắc nhường đường tại nơi giao nhau")

        points = dieu10["clauses"]["Khoản 1"]["points"]
        self.assertEqual(points["d"], "Nhường đường cho xe ưu tiên;")
        self.assertEqual(
            points["đ"],
            "Tuân thủ hiệu lệnh của người điều khiển giao thông trên toàn tuyến đường.",
        )

    def test_docx_parser_handles_uppercase_heading_with_punctuation_and_wrapped_clause(self) -> None:
        lines = [
            "CHÍNH PHỦ",
            "Chương II",
            "HÀNH VI VI PHẠM, HÌNH THỨC XỬ PHẠT - MỨC PHẠT",
            "Mục 1",
            "VI PHẠM QUY TẮC GIAO THÔNG ĐƯỜNG BỘ",
            "Điều 5. Xử phạt người điều khiển xe ô tô",
            "1. Phạt tiền từ 200.000 đồng đến 400.000 đồng",
            "đối với người điều khiển xe vi phạm:",
            "a) Không chấp hành hiệu lệnh biển báo;",
            "đ) Dừng xe không đúng nơi quy định.",
        ]
        tree = parse_lines_to_tree(lines, source_mode="docx")

        chuong = tree["Chương II"]
        self.assertEqual(chuong["title"], "HÀNH VI VI PHẠM, HÌNH THỨC XỬ PHẠT - MỨC PHẠT")
        muc1 = chuong["content"]["Mục 1"]
        self.assertEqual(muc1["title"], "VI PHẠM QUY TẮC GIAO THÔNG ĐƯỜNG BỘ")
        khoan1 = muc1["articles"]["Điều 5"]["clauses"]["Khoản 1"]
        self.assertIn("đối với người điều khiển xe vi phạm:", khoan1["raw_text"])
        self.assertEqual(khoan1["points"]["đ"], "Dừng xe không đúng nơi quy định.")


class TestFlattenerAndMetadata(unittest.TestCase):
    def test_flatten_three_cases_without_duplicated_point_prefix(self) -> None:
        lines = [
            "CHƯƠNG I. NHỮNG QUY ĐỊNH CHUNG",
            "Điều 1. Phạm vi điều chỉnh",
            "Luật này quy định về trật tự, an toàn giao thông đường bộ.",
            "Điều 2. Đối tượng áp dụng",
            "1. Cá nhân, tổ chức tham gia giao thông.",
            "2. Tổ chức quy định gồm:",
            "a) Cơ quan nhà nước;",
            "đ) Tổ chức chính trị - xã hội.",
        ]
        tree = parse_lines_to_tree(lines, source_mode="pdf")
        chunks = flatten_legal_tree(tree)

        self.assertEqual(len(chunks), 4)
        self.assertEqual(chunks[0]["khoan"], "")
        self.assertEqual(chunks[1]["khoan"], "Khoản 1")
        self.assertEqual(chunks[2]["diem"], "Điểm a")
        self.assertEqual(chunks[3]["diem"], "Điểm đ")
        self.assertIn("a) Cơ quan nhà nước;", chunks[2]["noi_dung_chi_tiet"])
        self.assertNotIn("a) a)", chunks[2]["page_content"])
        self.assertIn("2. Tổ chức quy định gồm:\nđ) Tổ chức chính trị - xã hội.", chunks[3]["noi_dung_chi_tiet"])

    def test_metadata_extraction_law_vs_decree_and_penalties(self) -> None:
        sample_chunks = [
            {
                "chuong": "CHƯƠNG III. PHƯƠNG TIỆN THAM GIA GIAO THÔNG ĐƯỜNG BỘ",
                "muc": "",
                "dieu": "Điều 34.",
                "khoan": "Khoản 1",
                "diem": "",
                "noi_dung_chi_tiet": "1. Xe cơ giới tham gia giao thông phải bảo đảm điều kiện an toàn kỹ thuật.",
                "page_content": "CHƯƠNG III - Điều 34 - Khoản 1 - Xe cơ giới...",
            },
            {
                "chuong": "Chương II. HÀNH VI VI PHẠM",
                "muc": "Mục 1",
                "dieu": "Điều 5. Xử phạt người điều khiển xe ô tô",
                "khoan": "Khoản 10",
                "diem": "Điểm a",
                "noi_dung_chi_tiet": (
                    "Phạt tiền từ 30.000.000 đồng đến 40.000.000 đồng; "
                    "tước quyền sử dụng Giấy phép lái xe từ 22 tháng đến 24 tháng."
                ),
                "page_content": "Chương II - Mục 1 - Điều 5 - Khoản 10 - Điểm a - Phạt tiền...",
            },
        ]

        law_meta = extract_chunk_metadata(
            [sample_chunks[0]],
            document_title="Luật Trật tự, an toàn giao thông đường bộ",
            document_number="36/2024/QH15",
            doc_category="law",
        )[0]["metadata"]
        self.assertEqual(law_meta["linh_vuc"], "giao thông đường bộ")
        self.assertEqual(law_meta["dieu"], 34)
        self.assertEqual(law_meta["so_hieu"], "36/2024/QH15")

        decree_meta = extract_chunk_metadata(
            [sample_chunks[1]],
            document_title="Nghị định xử phạt",
            document_number="100/2019/NĐ-CP",
            doc_category="decree",
        )[0]["metadata"]
        self.assertEqual(decree_meta["muc"], "1")
        self.assertEqual(decree_meta["linh_vuc"], "giao thông đường bộ")
        self.assertEqual(decree_meta["doi_tuong"], ["xe ô tô"])
        self.assertEqual(decree_meta["muc_phat_tien"], "30.000.000 đồng - 40.000.000 đồng")
        self.assertTrue(decree_meta["hinh_phat_bo_sung"])


class TestImporterValidationAndSecurity(unittest.TestCase):
    def test_validate_embedding_vector_rejects_nan_and_wrong_dimension(self) -> None:
        self.assertEqual(validate_embedding_vector([0.1, -0.2, 0.3], expected_dim=3), [0.1, -0.2, 0.3])
        with self.assertRaises(ValueError):
            validate_embedding_vector([0.1, float("nan")], expected_dim=2)
        with self.assertRaises(ValueError):
            validate_embedding_vector([0.1, 0.2], expected_dim=3)
        with self.assertRaises(ValueError):
            validate_embedding_vector([True, False], expected_dim=2)

    def test_database_config_requires_password_from_env(self) -> None:
        with patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(ValueError):
                DatabaseConfig.from_env(require_password=True)

    def test_importer_dry_run_and_varchar_truncation(self) -> None:
        self.assertEqual(normalize_varchar("x" * 60, 50), "x" * 50)
        with tempfile.TemporaryDirectory() as tmp_dir:
            json_path = Path(tmp_dir) / "sample.json"
            payload = [
                {
                    "content": "Điều 5 - Khoản 1 - Phạt tiền...",
                    "embedding": [0.1] * 4,
                    "metadata": {
                        "so_hieu": "100/2019/NĐ-CP",
                        "chuong": "II",
                        "dieu": 5,
                        "khoan": "1",
                        "diem": None,
                        "ten_van_ban": "Nghị định xử phạt",
                    },
                }
            ]
            json_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            ds = DatasetSource(json_path, "Default Title", "100/2019/NĐ-CP")

            records = load_and_prepare_records(ds, expected_dim=4)
            self.assertEqual(len(records), 1)
            self.assertEqual(records[0][1], "100/2019/NĐ-CP")
            self.assertEqual(records[0][8], "[0.1, 0.1, 0.1, 0.1]")

            count = import_datasets([ds], None, dry_run=True, expected_dim=4)
            self.assertEqual(count, 1)

    def test_no_hardcoded_secrets_in_scripts_directory(self) -> None:
        import re

        scripts_dir = Path(__file__).resolve().parents[2]
        forbidden_patterns = (
            re.compile(r"hf_[A-Za-z0-9]{10,}"),
            re.compile(r"(?:DB_PASS|DB_PASSWORD|password)\s*=\s*[\"'][^\"']+[\"']"),
        )
        legacy_literals = ("khoi" + "0000", "password" + "123", "K59" + "Ptl")
        for py_file in scripts_dir.rglob("*.py"):
            if py_file.resolve() == Path(__file__).resolve():
                continue
            content = py_file.read_text(encoding="utf-8")
            for pattern in forbidden_patterns:
                self.assertIsNone(
                    pattern.search(content),
                    f"Phát hiện pattern secret/mật khẩu cứng trong {py_file}",
                )
            for literal in legacy_literals:
                self.assertNotIn(literal, content, f"Phát hiện mật khẩu cũ trong {py_file}")


if __name__ == "__main__":
    unittest.main()
