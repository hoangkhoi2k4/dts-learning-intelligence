package com.dts.dts_learning_intelligence.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PracticeQuestionLookupServiceTest {

    @Test
    @DisplayName("Gọi Internal HTTP API với X-Internal-Key và cache kết quả cho các lượt hỏi tiếp theo")
    void fetchesQuestionViaHttpAndCachesSubsequentLookups() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://dts-practice-service:8087");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder.build();

        PracticeQuestionLookupService service = new PracticeQuestionLookupService(
                client, new ObjectMapper(), "secret-key", false, null);

        server.expect(once(), requestTo("http://dts-practice-service:8087/api/v1/questions/internal/867"))
                .andExpect(header("X-Internal-Key", "secret-key"))
                .andRespond(withSuccess("""
                        {
                          "success": true,
                          "data": {
                            "questionId": 867,
                            "sourceQuestionId": 267,
                            "bankVersion": "dts-2026-600-v2",
                            "chapter": 4,
                            "questionText": "Xe ô tô phải có đủ các loại đèn nào?",
                            "options": [{"label": "A", "text": "Đèn chiếu sáng gần và xa"}],
                            "correctAnswer": "D",
                            "isCritical": false,
                            "explanation": "Đèn bắt buộc..."
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        var first = service.findQuestionDetail(867);
        var second = service.findQuestionDetail(867);

        assertTrue(first.isPresent());
        assertTrue(second.isPresent());
        assertEquals("dts-2026-600-v2", first.get().getBankVersion());
        assertEquals(267, first.get().getSourceQuestionId());
        server.verify();
    }
}
