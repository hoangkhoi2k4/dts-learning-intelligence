# Luồng xử lý RAG Online (Retrieval & Generation) trong `dts-learning-intelligence`

Tài liệu này mô tả **phần sau của hệ thống RAG** — từ lúc học viên gửi câu hỏi qua API đến khi nhận câu trả lời có trích dẫn pháp luật — bao gồm: các bước thực hiện, dữ liệu đầu vào/đầu ra, quá trình biến đổi dữ liệu, mã nguồn đang xử lý thực tế và đối chiếu với bản nghiên cứu trước đó (`Do_An-Long-Khoi-2026/search-engine`).

---

## 1. Sơ đồ luồng xử lý tổng thể (`POST /api/learning-intelligence/v1/rag/chat`)

```mermaid
sequenceDiagram
    actor User as Học viên / Frontend
    participant Ctrl as RAGChatController
    participant Orch as RAGOrchestrationService
    participant Quota as TokenQuotaGuardService
    participant Ctx as PracticeQuestionLookupService<br/>& DTSContextAdapterService
    participant Clean as VietnameseQueryCleaner
    participant Search as HybridSearchService
    participant DB as PostgreSQL<br/>(legal_knowledge_chunk)
    participant LLM as GeminiLLMClient

    User->>Ctrl: POST /chat (X-User-Id, RAGChatRequestDto)
    Ctrl->>Orch: processChat(userId, request)
    Orch->>Quota: 1. checkRateLimit (5/phút) & validateDailyQuota (30/ngày)
    alt Vượt ngưỡng
        Quota-->>User: 429 Too Many Requests
    end

    opt contextType == THEORY_QUESTION
        Orch->>Ctx: 2. Truy vấn câu hỏi từ DB dts_practice
    end
    Orch->>Ctx: 3. Build contextSnippet & contextSearchKeywords
    Orch->>Clean: 4. Làm sạch message + ghép contextSearchKeywords
    Orch->>Search: 5. search(effectiveSearchQuery, queryVector=null, topK=3)
    Search->>DB: Multi-Tier FTS (AND -> OR ts_rank -> ILIKE)
    DB-->>Search: Top 3 LegalKnowledgeChunk
    Orch->>LLM: 6. generateAnswer(message, retrievedDocs, contextSnippet)
    LLM-->>Orch: GeminiGenerationResult (hoặc Fallback nếu lỗi)
    Orch->>Orch: 7. CitationValidatorService.hasValidCitations()
    Orch->>Quota: 8. recordUsage(userId, totalTokens)
    Orch-->>User: 9. RAGChatResponseDto (200 OK)
```

---

## 2. Chi tiết 9 bước xử lý, Biến đổi dữ liệu & Code thực thi

### Đầu vào ban đầu (Input)
- **Endpoint**: `POST /api/learning-intelligence/v1/rag/chat` tại [RAGChatController.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/controller/RAGChatController.java#L23-L29).
- **Header bắt buộc**: `X-User-Id` (`UUID` của học viên).
- **Request Body** ([RAGChatRequestDto.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/dto/RAGChatRequestDto.java)):
  ```json
  {
    "message": "Tại sao câu hỏi này tôi lại chọn sai?",
    "contextType": "THEORY_QUESTION",
    "contextRefId": "15",
    "licenseClass": "B"
  }
  ```
  *(Các giá trị `contextType`: `GENERAL`, `THEORY_QUESTION`, `THEORY_SKILL`, `SIMULATION_SCENARIO`; `message` tối đa 500 ký tự).*

---

### Bước 1: Kiểm soát tần suất & Hạn mức ngày (`TokenQuotaGuardService`)
- **Code xử lý**: [TokenQuotaGuardService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/TokenQuotaGuardService.java#L37-L67) (`checkRateLimit`, `validateDailyQuota`).
- **Cách hoạt động**:
  - **Rate limit (chống spam)**: Dùng thư viện **Bucket4j** lưu in-memory (`ConcurrentHashMap<UUID, Bucket>`), giới hạn mặc định `5` request/phút ([application.yaml](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/resources/application.yaml#L48)). Vượt ngưỡng ném `RateLimitExceededException` (HTTP `429`).
  - **Daily quota**: Truy vấn bảng `user_rag_usage` theo `(userId, today)`. Nếu `queryCount >= 30` ném `DailyQuotaExceededException` (HTTP `429`).

---

### Bước 2 & 3: Trích xuất ngữ cảnh học tập (`PracticeQuestionLookupService` & `DTSContextAdapterService`)
- **Code xử lý**:
  - [RAGOrchestrationService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/RAGOrchestrationService.java#L31-L47) và `buildLearningContextSnippet` ([RAGOrchestrationService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/RAGOrchestrationService.java#L86-L110)).
  - [PracticeQuestionLookupService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/PracticeQuestionLookupService.java#L41-L81).
  - [DTSContextAdapterService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/DTSContextAdapterService.java#L25-L120).
- **Biến đổi dữ liệu**:
  - **Nếu `contextType == "THEORY_QUESTION"`**:
    1. Query JDBC trực tiếp sang bảng `questions` của DB `dts_practice` lấy `question_text`, `options`, `correct_answer`, `explanation` → đóng gói thành `QuestionDetailDto` và format thành chuỗi `contextSnippet` gửi cho LLM.
    2. Tra `question_skill_mapping` & `skill_taxonomy` để lấy `skillName` (ví dụ: `"Quy tắc nhường đường"`), sau đó làm sạch qua `VietnameseQueryCleaner` thành `contextSearchKeywords`.
  - **Nếu `contextType == "THEORY_SKILL"`**:
    - Map mã kỹ năng (có hỗ trợ alias như `RIGHT_OF_WAY` → `RULE_RIGHT_OF_WAY`, `ALCOHOL` → `RULE_PROHIBITED`, `SPEED` → `RULE_SPEED_DIST`, `CONCEPT` → `RULE_CONCEPT`) sang `skillName` để tạo `contextSnippet` và `contextSearchKeywords`.
  - **Nếu `contextType == "GENERAL"`**: `contextSnippet = ""` và `contextSearchKeywords = ""`.

---

### Bước 4: Làm sạch & Tạo câu truy vấn tìm kiếm (`VietnameseQueryCleaner`)
- **Code xử lý**:
  - [VietnameseQueryCleaner.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/util/VietnameseQueryCleaner.java#L14-L66).
  - `buildEffectiveSearchQuery` tại [RAGOrchestrationService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/RAGOrchestrationService.java#L112-L121).
- **Cách hoạt động**:
  - Chuyển chữ thường, tách token `[\p{L}0-9]+`, loại bỏ tập `STOPWORDS` giao tiếp/bài làm (`"tại"`, `"sao"`, `"giải"`, `"thích"`, `"cho"`, `"tôi"`, `"câu"`, `"hỏi"`, `"chọn"`, `"sai"`, `"đáp"`, `"án"`...).
  - Nếu câu bị lọc sạch toàn bộ (do câu toàn từ đệm), fallback giữ lại các từ có độ dài `> 2`.
  - Ghép thêm `contextSearchKeywords` (nếu có và chưa xuất hiện trong câu đã lọc).
- **Ví dụ biến đổi dữ liệu**:
  - *Trường hợp 1 (Hỏi tự do)*:
    - Input: `"Nồng độ cồn khi lái xe ô tô bị xử phạt thế nào?"`
    - Sau khi bỏ stopwords (`khi`, `bị`, `thế`, `nào`):
      - `rawKeywords` = `"nồng độ cồn lái xe ô tô xử phạt"`
      - `orTsQuery` = `"nồng | độ | cồn | lái | xe | ô | tô | xử | phạt"`
  - *Trường hợp 2 (Hỏi trong câu hỏi lý thuyết số 15)*:
    - Input `message`: `"Tại sao câu hỏi này tôi lại chọn sai?"` + `contextKeywords`: `"quy tắc nhường đường"`
    - Kết quả `effectiveSearchQuery` được bổ trợ ngữ cảnh kỹ năng để tìm đúng điều luật liên quan.

---

### Bước 5: Tìm kiếm kho tri thức (`HybridSearchService` & `LegalKnowledgeChunkRepository`)
- **Code xử lý**:
  - [HybridSearchService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/HybridSearchService.java#L25-L101).
  - [LegalKnowledgeChunkRepository.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/repository/LegalKnowledgeChunkRepository.java#L17-L45).
- **Cơ chế RRF & Truy vấn DB**:
  - Công thức **Reciprocal Rank Fusion (RRF)** với `RRF_K = 60`, `WEIGHT_VECTOR = 0.5`, `WEIGHT_KEYWORD = 0.5`:
    $$\text{rrfScore}(d) = \frac{0.5}{60 + \text{vectorRank}(d)} + \frac{0.5}{60 + \text{keywordRank}(d)}$$
  - Lấy tập ứng viên `candidateLimit = max(topK * 3, 15)` (= 15 với `topK = 3`), sau đó sắp xếp theo `rrfScore` giảm dần và cắt lấy **Top 3** chunk (`ScoredDocumentDto`), chuyển tiếp thành `LegalSourceDto` (cắt `snippet` tối đa 300 ký tự).
  - **Nhánh Vector Search** (`searchSimilarVectors`): sắp xếp theo khoảng cách cosine pgvector `embedding <=> cast(:queryVector as vector)` trên các bản ghi `validity_status = 'VALID' AND embedding IS NOT NULL`.
  - **Nhánh Keyword Search 3 tầng** (`searchMultiTierKeywordMatches`):
    1. **Tier 1 (Ưu tiên cao nhất — Khớp AND)**: `to_tsvector('simple', content) @@ plainto_tsquery('simple', :cleanKeywords)`
    2. **Tier 2 (Khớp OR + xếp hạng `ts_rank`)**: `to_tsvector('simple', content) @@ to_tsquery('simple', :orKeywords)`
    3. **Tier 3 (Khớp chuỗi con)**: `content ILIKE CONCAT('%', :cleanKeywords, '%')`

> [!NOTE]
> **Trạng thái thực thi tại runtime hiện tại**: Tại [RAGOrchestrationService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/RAGOrchestrationService.java#L55), lệnh gọi là `hybridSearchService.search(effectiveSearchQuery, null, 3)`. Vì `queryVector` đang truyền `null`, nhánh Vector Search chưa chạy ở runtime; hệ thống hiện truy xuất Top 3 điều luật hoàn toàn qua **Multi-Tier Full-Text Search**.

---

### Bước 6: Lắp ghép Prompt & Sinh câu trả lời (`GeminiLLMClient`)
- **Code xử lý**: [GeminiLLMClient.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/GeminiLLMClient.java#L37-L173).
- **Biến đổi thành Prompt gửi Gemini**:
  - **`systemInstruction`**: Đóng vai *Trợ lý Tri thức Pháp luật & Giảng viên Đào tạo Lái xe DTS*, bắt buộc trả lời theo 4 mục tách dòng rõ ràng (*1. TRẢ LỜI TRỰC DIỆN*, *2. PHÂN TÍCH CHI TIẾT & MẸO GHI NHỚ*, *3. CĂN CỨ PHÁP LÝ*, *4. LỜI KHUYÊN AN TOÀN*) và chỉ dựa vào `TÀI LIỆU THAM KHẢO`.
  - **`contents` (User message gửi LLM)** gồm 3 khối ghép lại:
    ```text
    【NGỮ CẢNH HỌC TẬP】:
    (Thông tin câu hỏi lý thuyết/kỹ năng từ Bước 2-3, nếu có)

    【TÀI LIỆU THAM KHẢO】:
    --- Tài liệu 1: 100/2019/NĐ-CP - Điều 5 Khoản 10 Điểm d ---
    <content của chunk 1 từ Bước 5>
    ...

    【CÂU HỎI CỦA HỌC VIÊN】:
    <userQuestion>
    ```
  - **Cấu hình gọi API**: `POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent` (mặc định `gemini-flash-lite-latest` trong `application.yaml`), `maxOutputTokens = 600`, `temperature = 0.2`, `topP = 0.8`.
- **Cơ chế Fallback an toàn**:
  - Chưa cấu hình `GEMINI_API_KEY` hoặc gọi API lỗi/timeout → `buildFallbackResult` trả trực tiếp tối đa 3 điều luật đã tìm được (`isFallback = true`, `totalTokens = 0`).
  - Không tìm thấy chunk nào (`contextDocuments` rỗng) → trả thông báo chưa tìm thấy căn cứ pháp lý (`isFallback = false`, không gọi Gemini).

---

### Bước 7, 8 & 9: Hậu kiểm trích dẫn, Ghi Usage & Trả Response
- **Bước 7 (`CitationValidatorService`)**: Kiểm tra câu trả lời có chứa số hiệu văn bản hoặc `Điều X` từ danh sách nguồn hay không ([CitationValidatorService.java](file:///c:/Users/LongBeo/Desktop/dts-learning-intelligence/src/main/java/com/dts/dts_learning_intelligence/rag/service/CitationValidatorService.java#L14-L40)). *(Hiện phương thức trả về `true` ở dòng cuối như fallback và giá trị trả về chưa được kiểm tra ở `RAGOrchestrationService`).*
- **Bước 8 (`recordUsage`)**: Cộng `queryCount + 1` và `totalTokensConsumed + genResult.getTotalTokens()` vào bảng `user_rag_usage`.
- **Bước 9 (`RAGChatResponseDto`)**: Trả về `answer`, `sources` (danh sách `LegalSourceDto`), `contextUsed`, `remainingDailyQueries`, `isFallback`, `suggestedActions` và `questionDetail` (nếu có).

---

## 3. Đối chiếu với bản nghiên cứu (`Do_An-Long-Khoi-2026/search-engine`)

| Thành phần | Bản nghiên cứu Python (`Do_An-Long-Khoi-2026/search-engine`) | Bản Production Java (`dts-learning-intelligence`) |
| :--- | :--- | :--- |
| **Tiền xử lý câu hỏi** | Dùng LLM (`QueryPreProcessor`: Qwen2.5-1.5B hoặc Gemini) trích JSON `phuong_tien`, `hanh_vi`, `keyword_rag` ([query_pre_processing.py](file:///c:/Users/LongBeo/Desktop/Do_An-Long-Khoi-2026/search-engine/query_pre_processing.py)). | Dùng rule-based `VietnameseQueryCleaner` (lọc stopwords trong RAM, 0ms, 0 token) + ngữ cảnh từ DB học tập (`DTSContextAdapterService`). |
| **Vector Search** | Encode câu hỏi bằng `BAAI/bge-m3` (1024-dim) trên RAM rồi query `pgvector` bảng `luat_giao_thong` ([search_flow.py](file:///c:/Users/LongBeo/Desktop/Do_An-Long-Khoi-2026/search-engine/search_flow.py)). | Repository có sẵn SQL `pgvector` (`searchSimilarVectors`), nhưng runtime đang truyền `queryVector = null` nên chưa bật Vector Search. |
| **Keyword Search** | `BM25Okapi` giữ toàn bộ corpus trong RAM Python (`search.py`, `search_flow.py`). | Đẩy xuống PostgreSQL với Multi-Tier FTS (`content_tsv` + GIN index + `ts_rank` + `ILIKE`). |
| **Sinh câu trả lời** | `LegalAnswerGenerator` (Qwen2.5-1.5B hoặc Gemini) dùng `<thinking>` + `<answer>` ([generative_answer.py](file:///c:/Users/LongBeo/Desktop/Do_An-Long-Khoi-2026/search-engine/generative_answer.py)). | `GeminiLLMClient` gọi Gemini REST API (`maxOutputTokens=600`, `temperature=0.2`), có context câu hỏi `dts_practice`, có fallback và Quota Guard. |

---

## 4. Các điểm kỹ thuật đáng lưu ý ở phần Online RAG (cho bảo vệ đồ án hoặc nâng cấp sau)

1. **Vector Search đang ở trạng thái chờ kích hoạt**: Toàn bộ dữ liệu `1024` chiều từ `BAAI/bge-m3` đã có sẵn trong `legal_knowledge_chunk.embedding`, chỉ cần bổ sung bước encode câu hỏi thành vector `1024` chiều trước khi gọi `hybridSearchService.search(...)` (lưu ý `application.yaml` đang để `text-embedding-004` 768 chiều nên cần đồng bộ model embedding nếu bật lại).
2. **Kiểm soát chi phí & Fallback**: Dù không chạy embedding model trên JVM (`mem_limit: 400m` trong `docker-compose.prod.yml`), luồng Multi-Tier FTS + `VietnameseQueryCleaner` + `DTSContextAdapterService` giúp service nhẹ RAM và vẫn trích xuất chính xác điều luật gửi Gemini.
3. **Các điểm có thể hoàn thiện thêm nếu muốn nâng cấp code Java sau này**:
   - Kiểm tra thêm `dailyMaxTokens` trong `TokenQuotaGuardService.validateDailyQuota` (hiện mới kiểm tra `dailyMaxQueries`), và đọc `maxDailyQueries` / `rateLimitPerMinute` từ `RAGProperties` trong `RAGChatController.getQuota`.
   - Cân nhắc miễn trừ cộng `queryCount` khi `isFallback == true`.
   - Kích hoạt logic kiểm tra thực sự trong `CitationValidatorService` thay vì `return true` mặc định.
