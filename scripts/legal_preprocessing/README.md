# Legal Data Preprocessing Pipeline (`dts-learning-intelligence`)

Package chuẩn hóa quy trình tiền xử lý văn bản quy phạm pháp luật giao thông (từ PDF/DOCX thô tới dữ liệu chunk có ngữ cảnh, metadata JSONB và vector embedding 1024 chiều `BAAI/bge-m3`) để phục vụ hệ thống AI RAG.

## Cấu trúc thư mục

```text
scripts/legal_preprocessing/
├── raw/                      # Văn bản nguồn thô (.pdf, .docx)
├── tests/                    # Unit test tự động (unittest, chạy offline)
├── __init__.py
├── config.py                 # Preset cấu hình văn bản (Luật 36/2024/QH15, NĐ 100/2019/NĐ-CP)
├── parsers.py                # Stage 1: Trích xuất & làm sạch văn bản -> Cây phân cấp JSON
├── flattener.py              # Stage 2: Làm phẳng cây theo ngữ cảnh cha (Contextual Chunking)
├── metadata_extractor.py     # Stage 3: Bóc tách metadata pháp lý, đối tượng, mức phạt
├── embedder.py               # Stage 4: Tạo vector embedding 1024-dim (BAAI/bge-m3)
├── run_pipeline.py           # CLI điều phối toàn bộ pipeline
└── requirements.txt
```

## Cài đặt phụ thuộc

```bash
pip install -r scripts/legal_preprocessing/requirements.txt
```

## Cách chạy

### 1. Chạy thử Stage 1–3 (không cần tải model embedding, không ghi DB)
```bash
python -m scripts.legal_preprocessing.run_pipeline --doc all --skip-embed
```

### 2. Chạy đầy đủ Stage 1–4 sinh `data3.json` và `data4.json` vào `scripts/legal_preprocessing/output/`
```bash
python -m scripts.legal_preprocessing.run_pipeline --doc all
```
*(Nếu cần token HuggingFace riêng, truyền qua biến môi trường `HF_TOKEN`, tuyệt đối không ghi vào code).*

### 3. Nạp dữ liệu vào PostgreSQL (`legal_knowledge_chunk`)
```bash
# Đặt mật khẩu DB qua biến môi trường (không hardcode)
set DB_HOST=localhost
set DB_PORT=5434
set DB_NAME=dts_learning_intelligence
set DB_USER=postgres
set DB_PASSWORD=<your_db_password>

# Kiểm tra hợp lệ dữ liệu trước khi ghi DB
python scripts/import_legal_data.py --data-dir scripts/legal_preprocessing/output --dry-run

# Nạp thực tế (atomic transaction)
python scripts/import_legal_data.py --data-dir scripts/legal_preprocessing/output
```

### 4. Chạy Unit Tests
```bash
python -m unittest discover -s scripts/legal_preprocessing/tests -v
```
