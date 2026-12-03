# Quy trình Tiền xử lý Dữ liệu Pháp luật Giao thông (`dts-learning-intelligence`)

Tài liệu này mô tả chuẩn kỹ thuật của pipeline tiền xử lý dữ liệu pháp luật giao thông phục vụ hệ thống **AI RAG (Legal Knowledge Assistant)** trong microservice `dts-learning-intelligence`.

---

## 1. Kiến trúc tổng thể 5 giai đoạn

```mermaid
flowchart LR
    A["Văn bản nguồn thô<br/>36-2024-qh15.pdf<br/>100_2019_ND-CP_426369.docx"] --> B["Stage 1: Parse phân cấp<br/>(parsers.py)<br/>Lọc nhiễu Công báo, nối dòng,<br/>cây Chương-Mục-Điều-Khoản-Điểm"]
    B --> C["Stage 2: Contextual Chunking<br/>(flattener.py)<br/>Phân rã tới Điểm/Khoản<br/>+ ghép ngữ cảnh cha"]
    C --> D["Stage 3: Metadata Enrichment<br/>(metadata_extractor.py)<br/>Số hiệu, điều/khoản/điểm,<br/>đối tượng, mức phạt, hình phạt BS"]
    D --> E["Stage 4: Vector Embedding<br/>(embedder.py)<br/>BAAI/bge-m3 (1024 chiều)<br/>Batch encode -> JSON"]
    E --> F["Stage 5: DB Ingestion<br/>(import_legal_data.py)<br/>Validate vector/schema, atomic TX,<br/>legal_knowledge_chunk + TSVECTOR"]
```

### Nguồn dữ liệu đầu vào (`scripts/legal_preprocessing/raw/`)
1. **Luật Trật tự, an toàn giao thông đường bộ (`36/2024/QH15`)**: file PDF [36-2024-qh15.pdf](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/scripts/legal_preprocessing/raw/36-2024-qh15.pdf).
2. **Nghị định xử phạt vi phạm hành chính giao thông đường bộ và đường sắt (`100/2019/NĐ-CP`)**: file DOCX [100_2019_ND-CP_426369.docx](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/scripts/legal_preprocessing/raw/100_2019_ND-CP_426369.docx).

---

## 2. Chi tiết từng giai đoạn xử lý

### Stage 1: Trích xuất & Làm sạch cấu trúc phân cấp (`parsers.py`)
- **Mục tiêu**: Chuyển văn bản pháp quy phi cấu trúc (`.pdf` / `.docx`) thành cây phân cấp JSON `Chương -> Mục -> Điều -> Khoản -> Điểm`.
- **Kỹ thuật làm sạch**:
  - Chuẩn hóa mọi khoảng trắng/ký tự ẩn (`\xa0`, `\t`, nhiều dấu cách liên tiếp) về 1 dấu cách.
  - Với PDF: loại bỏ header/footer lặp của Công báo (`CÔNG BÁO...`, số trang `- 12 -`, `Trang X`, `(Tiếp theo Công báo...)`), tự động tách lỗi dính chữ (`Điều10` → `Điều 10`), nối các dòng bị ngắt giữa chừng vào đúng tiêu đề `Chương`/`Mục`/`Điều` hoặc thân `Khoản`/`Điểm`.
  - Hỗ trợ đầy đủ hệ thống điểm tiếng Việt bao gồm `đ)` (`^([a-zđ])\)\s*(.*)`), tách phần tiền tố `a)` / `đ)` nhất quán giữa PDF và DOCX.

### Stage 2: Làm phẳng theo ngữ cảnh cha — Contextual Chunking (`flattener.py`)
- **Vấn đề của Fixed-size Chunking**: Nếu cắt văn bản luật theo số ký tự cố định (ví dụ 500 ký tự), một điểm `a)` hoặc `đ)` ở giữa khoản sẽ mất hẳn ngữ cảnh về việc **hành vi này thuộc Điều nào, Khoản nào, và áp dụng mức phạt nào**.
- **Giải pháp Contextual Hierarchical Chunking**: Xử lý 3 trường hợp theo cấu trúc pháp lý:
  1. **Điều chỉ có mô tả chung (không có Khoản)**: tạo 1 chunk cho cả Điều.
  2. **Khoản không chia Điểm**: tạo 1 chunk cho Khoản, kèm mô tả chung của Điều (nếu có).
  3. **Khoản có các Điểm (`a, b, c, đ...`)**: phân rã thành từng chunk ở mức `Điểm`, nhưng **ghép ngữ cảnh cha** (`ten_chuong`, `ten_muc`, `ten_dieu`, `dieu_desc`, và câu dẫn nhập của `Khoản`) vào phía trước nội dung của `Điểm`.
- **Ví dụ Before → After**:
  - *Before (trong cây JSON)*: `Điểm a` chỉ có `"Không chấp hành hiệu lệnh, chỉ dẫn của biển báo hiệu, vạch kẻ đường;"`.
  - *After (`page_content`)*: `"Chương II - Mục 1 - Điều 5. Xử phạt người điều khiển xe ô tô... - Khoản 1 - Điểm a - 1. Phạt tiền từ 200.000 đồng đến 400.000 đồng đối với người điều khiển xe thực hiện một trong các hành vi vi phạm sau đây:\na) Không chấp hành hiệu lệnh, chỉ dẫn của biển báo hiệu, vạch kẻ đường;"`.

### Stage 3: Bóc tách Metadata pháp lý (`metadata_extractor.py`)
- Trích xuất tự động từ text và cấu hình `DocumentSpec`:
  - **Định danh trích dẫn**: `ten_van_ban`, `so_hieu` (`36/2024/QH15`, `100/2019/NĐ-CP`), `chuong`, `ten_chuong`, `muc`, `dieu` (số nguyên), `ten_dieu`, `khoan`, `diem`.
  - **Phân loại ngữ nghĩa (Rule-based)**:
    - `linh_vuc`: phân biệt theo loại văn bản (`law` đường bộ vs `decree` đường bộ/đường sắt).
    - `doi_tuong`: nhận diện nhóm phương tiện/đối tượng (`xe ô tô`, `xe mô tô`, `xe gắn máy`, `xe máy điện`, `người đi bộ`, `xe thô sơ`, `máy kéo`).
    - `muc_phat_tien`: trích xuất khoảng phạt (`Phạt tiền từ ... đến ...`) hoặc mức phạt cố định (`đồng` / `triệu đồng`).
    - `hinh_phat_bo_sung`: cờ boolean phát hiện tước GPLX, tịch thu, tạm giữ, xử phạt bổ sung.

### Stage 4: Sinh Vector Embedding (`embedder.py`)
- Sử dụng mô hình đa ngữ **`BAAI/bge-m3`** sinh vector **1024 chiều** theo batch (`batch_size=32`) trên chuỗi `page_content` đã có đủ ngữ cảnh.
- Kiểm tra tính hợp lệ của vector đầu ra (`math.isfinite`, không chứa `NaN`/`Inf`, đúng số chiều kỳ vọng) trước khi ghi JSON.

### Stage 5: Nạp vào PostgreSQL & Lập chỉ mục Hybrid Search (`import_legal_data.py` & `schema-rag.sql`)
- Nạp vào bảng `legal_knowledge_chunk` ([schema-rag.sql](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/resources/schema-rag.sql)):
  - Kiểm tra giới hạn độ dài các cột `VARCHAR`, kiểm tra vector hợp lệ, nạp theo batch trong **1 transaction thống nhất (atomic)** có rollback nếu lỗi.
  - Cập nhật cột `content_tsv = to_tsvector('simple', content)` phục vụ Full-Text Search (kết hợp cùng chỉ mục GIN `idx_legal_knowledge_tsv` và chỉ mục vector HNSW `idx_legal_knowledge_embedding`).

---

## 3. Các cải tiến Bảo mật & Sửa lỗi đã thực hiện khi chuẩn hóa

| Hạng mục | Hiện trạng cũ (`Do_An-Long-Khoi-2026`) | Đã chuẩn hóa trong `dts-learning-intelligence` |
| :--- | :--- | :--- |
| **Token & Mật khẩu** | Hardcode `HF_TOKEN` trong script embedding và mật khẩu DB mặc định trong importer. | Xóa 100% secret khỏi source code; bắt buộc truyền qua biến môi trường (`DB_PASSWORD`, `HF_TOKEN`) hoặc CLI. |
| **Parser PDF** | Thiếu ký tự `đ)` trong regex; lưu lặp tiền tố `a) a)` ở bước flatten; chạy code ở top-level khi import. | Hỗ trợ `[a-zđ]\)`, chuẩn hóa format điểm giữa PDF/DOCX, tách hàm thuần không side-effect. |
| **Parser DOCX** | Dễ `KeyError` khi có phần mở đầu trước Chương I; mất dòng nối trong Khoản/Điểm. | Bổ sung guard con trỏ và logic nối dòng đa đoạn thống nhất. |
| **Metadata** | Hardcode Chương III là `"giao thông đường sắt"` làm sai Luật `36/2024/QH15`. | Phân loại theo `doc_category` (`law` vs `decree`), hợp nhất 2 bước metadata thành 1 pass. |
| **DB Importer** | Đường dẫn cứng ra ngoài repo, commit từng file riêng lẻ (dễ lệch dữ liệu nếu lỗi giữa chừng). | Hỗ trợ `--data-dir`, `--dry-run`, kiểm tra vector/VARCHAR và nạp atomic transaction. |
