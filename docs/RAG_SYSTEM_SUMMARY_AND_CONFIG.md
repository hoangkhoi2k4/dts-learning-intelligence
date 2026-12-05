# Tóm tắt Hệ thống RAG & Cấu hình Kết nối (`dts-learning-intelligence`)

Tài liệu này tóm tắt ngắn gọn những gì hệ thống RAG đang làm, toàn bộ thông số kết nối, biến môi trường/secrets, và các lệnh vận hành/kiểm thử để tiện tra cứu về sau.

> **Lưu ý bảo mật:** File này **không** chứa mật khẩu hay API key thật. Các giá trị nhạy cảm được lưu trong **GitHub Repository Secrets** và file `.env` trên VPS.

---

## 1. Hệ thống hiện tại đang làm gì? (Tóm tắt nhanh)

1. **Kho tri thức pháp luật (`2,249` điều khoản):**
   - `723` chunk từ **Luật Trật tự, an toàn giao thông đường bộ (`36/2024/QH15`)**
   - `1,526` chunk từ **Nghị định xử phạt (`100/2019/NĐ-CP`)**
   - Đã nạp đủ vector `1024-dim` cho cả `embedding` (`BGE-M3`) và `embedding_gemini` (`gemini-embedding-001`), kèm `content_tsv` (Full-Text Search) và HNSW index trên `pgvector`.
2. **Luồng xử lý mỗi câu hỏi (`/api/learning-intelligence/v1/rag/chat`):**
   - Kiểm tra Rate Limit (`5` câu/phút) & Daily Quota (`30` câu/ngày, `40,000` token/ngày) theo từng `X-User-Id`.
   - Nếu đang ở ngữ cảnh `THEORY_QUESTION`, tự tra chi tiết câu hỏi từ DB `dts_practice` và ghép từ khóa kỹ năng từ `SkillTaxonomy`.
   - Tạo vector truy vấn `1024-dim` bằng `gemini-embedding-001` (ưu tiên `GEMINI_EMBEDDING_API_KEY`, fallback về `GEMINI_API_KEY`; nếu lỗi thì rơi an toàn về FTS thuần).
   - Chạy **Hybrid Search** (`Vector HNSW` + `Multi-Tier FTS` gộp hạng bằng RRF `k=60`, trọng số `0.5 / 0.5`), lấy **Top 3** điều luật (`validity_status = 'VALID'`, giữ nguyên văn `snippet`).
   - Sinh câu trả lời chuẩn **4 mục** bằng `gemini-flash-lite-latest` (`maxOutputTokens = 2048`, `temperature = 0.2`); nếu model chính lỗi (`503`/`429`/bị chặn) tự động chuyển sang `gemini-2.5-flash`, và nếu cả hai lỗi thì trả thẳng 3 điều luật (không trừ lượt hỏi của học viên).

---

## 2. Cấu hình kết nối & Hạ tầng

### A. Dịch vụ & Cổng kết nối

| Thành phần | Địa chỉ / Port | Container / Ghi chú |
| :--- | :--- | :--- |
| **Service RAG (`dts-learning-intelligence`)** | `http://103.20.96.85:8091` | Container `dts-learning-intelligence`, `mem_limit: 400m`, thư mục deploy `/dts/dts-learning-intelligence` |
| **API Gateway (`dts-gateway`)** | Route `Path=/api/learning-intelligence/**` | Forward sang `http://103.20.96.85:8091` |
| **PostgreSQL (`pgvector 0.8.7` trên Postgres 15)** | `103.20.96.85:5434` | Container `dts-postgres` (`postgres:15` + `postgresql-15-pgvector`) |
| **DB chính của RAG** | `dts_learning_intelligence` | Bảng `legal_knowledge_chunk`, `user_rag_usage` |
| **DB tra cứu câu hỏi thi** | `dts_practice` | Đọc bảng `questions` qua `HikariDataSource` (`maxPool=3`, `timeout=3000ms`) |
| **Kafka** | `kafka:9092` (external: `103.20.96.85:9092`) | Topic `dts.practice.learning-progress.v1` |
| **Docker Network** | `dts-network` (external) | Dùng chung giữa các container trên VPS |

### B. Endpoints API chính

- **Chat RAG:** `POST /api/learning-intelligence/v1/rag/chat`
  - Header: `X-User-Id: <UUID>`
  - Body: `{ "message": "...", "contextType": "GENERAL|THEORY_QUESTION|THEORY_SKILL", "contextRefId": "...", "licenseClass": "B" }`
- **Kiểm tra Quota:** `GET /api/learning-intelligence/v1/rag/quota`
  - Header: `X-User-Id: <UUID>`

### C. Biến môi trường & GitHub Repository Secrets

Repo GitHub: `hoangkhoi2k4/dts-learning-intelligence` (nhánh `main`, workflow `.github/workflows/deploy.yml`).

| Tên Secret / Env | Bắt buộc | Vai trò |
| :--- | :---: | :--- |
| `DB_PASSWORD` | Có | Mật khẩu user `postgres` trên `103.20.96.85:5434` |
| `GEMINI_API_KEY` | Có | API key Gemini chuyên dùng cho **sinh câu trả lời (`generateContent`)** |
| `GEMINI_EMBEDDING_API_KEY` | Khuyên dùng | API key Gemini chuyên dùng cho **trích xuất vector 1024-dim (`embedContent`)** *(nếu bỏ trống sẽ tự dùng `GEMINI_API_KEY`)* |
| `VPS_HOST` | Có (CI/CD) | IP VPS (`103.20.96.85`) |
| `VPS_USER` | Có (CI/CD) | User SSH VPS |
| `VPS_PASSWORD` | Có (CI/CD) | Mật khẩu SSH VPS |

Các biến tùy chỉnh mặc định trong `src/main/resources/application.yaml` (có thể override qua env):
- `GEMINI_MODEL` = `gemini-flash-lite-latest`
- `GEMINI_FALLBACK_MODEL` = `gemini-2.5-flash`
- `GEMINI_LLM_TIMEOUT_MS` = `12000`
- `GEMINI_EMBEDDING_MODEL` = `gemini-embedding-001`
- `GEMINI_EMBEDDING_DIMENSIONS` = `1024`
- `GEMINI_EMBEDDING_TIMEOUT_MS` = `2500`
- `RAG_MAX_QUERY_CHARS` = `500`
- `RAG_MAX_OUTPUT_TOKENS` = `2048`
- `RAG_RATE_LIMIT_PER_MINUTE` = `5`
- `RAG_DAILY_MAX_QUERIES` = `30`
- `RAG_DAILY_MAX_TOKENS` = `40000`

---

## 3. Các lệnh vận hành & kiểm tra hay dùng

### Chạy trên máy cá nhân (PowerShell, tại `C:\Users\LongBeo\Desktop\dts-learning-intelligence`)
```powershell
# Chạy toàn bộ unit test Java
.\mvnw.cmd test -B -o

# Chạy toàn bộ unit test Python (preprocessing & backfill)
python -m unittest discover -s scripts/legal_preprocessing/tests -v

# Kiểm tra số dòng còn thiếu embedding_gemini trên VPS (không ghi DB)
$env:DB_PASSWORD="<DB_PASSWORD>"
python -m scripts.legal_preprocessing.backfill_gemini_embeddings --host 103.20.96.85 --dry-run
```

### Chạy trên VPS (qua SSH)
```bash
# Xem log xử lý RAG / Gemini / tìm kiếm gần nhất
docker logs dts-learning-intelligence --tail 100 | grep -iE "Gemini|embedding|formulated|RAG"

# Kiểm tra số lượng dữ liệu & vector trong PostgreSQL
docker exec dts-postgres psql -U postgres -d dts_learning_intelligence -c "SELECT COUNT(*) AS total, COUNT(embedding) AS has_bge, COUNT(embedding_gemini) AS has_gemini FROM legal_knowledge_chunk;"

# Kiểm tra cấu trúc bảng & index (pgvector HNSW + GIN)
docker exec dts-postgres psql -U postgres -d dts_learning_intelligence -c "\d legal_knowledge_chunk"

# Khởi động lại service khi cần
cd /dts/dts-learning-intelligence && docker compose up -d
```

---

## 4. Trạng thái hiện tại & Định hướng tiếp theo

- **Đã hoàn thành (commit `3115aab`):**
  - Chuẩn hóa pipeline tiền xử lý + nạp `2,249` điều luật + cài `pgvector` + backfill `2,249/2,249` cột `embedding_gemini`.
  - Hybrid Search (`Gemini 1024-dim` + `Multi-Tier FTS` + RRF), tách 2 API key Gemini, gỡ nhánh HuggingFace, thêm `fallback-model: gemini-2.5-flash` và CI/CD tự động deploy lên VPS.
- **Việc tiếp theo khi quay lại làm:**
  1. Test lại các câu hỏi mẫu trên giao diện (đối chiếu log nếu vẫn gặp fallback).
  2. Xây dựng phần **Admin quản lý hạn mức & thống kê token** trong `dts-system-fontend` (`/admin/...`) kết hợp bảo vệ JWT `ROLE_ADMIN` ở `dts-learning-intelligence`.
