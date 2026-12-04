package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HuggingFaceEmbeddingClientTest {

    private RAGProperties properties;
    private HuggingFaceEmbeddingClient client;

    @BeforeEach
    void setUp() {
        properties = new RAGProperties();
        client = new HuggingFaceEmbeddingClient(properties, new ObjectMapper());
    }

    @Test
    @DisplayName("Trả về empty ngay khi thiếu HF_TOKEN")
    void returnsEmptyWhenTokenMissing() {
        properties.getHuggingface().setApiToken("");
        assertEquals(Optional.empty(), client.embed("nồng độ cồn"));
    }

    @Test
    @DisplayName("Parse thành công mảng 1D hoặc 2D từ HuggingFace Router")
    void parses1DAnd2DVectorResponses() {
        Optional<String> from1D = client.parseEmbeddingResponse("[0.1, -0.2, 0.3]", 3);
        Optional<String> from2D = client.parseEmbeddingResponse("[[0.1, -0.2, 0.3]]", 3);

        assertEquals(Optional.of("[0.1,-0.2,0.3]"), from1D);
        assertEquals(Optional.of("[0.1,-0.2,0.3]"), from2D);
    }

    @Test
    @DisplayName("Loại bỏ vector sai số chiều hoặc chứa phần tử không hợp lệ")
    void rejectsWrongDimensionOrInvalidValues() {
        assertEquals(Optional.empty(), client.parseEmbeddingResponse("[0.1, 0.2]", 3));
        assertEquals(Optional.empty(), client.parseEmbeddingResponse("{\"error\":\"Loading\"}", 3));
    }

    @Test
    @DisplayName("Bật cooldown ngay khi gặp HTTP 402 để không làm chậm các câu hỏi tiếp theo")
    void entersCooldownOn402PaymentRequired() {
        properties.getHuggingface().setApiToken("hf_dummy");
        AtomicInteger attempts = new AtomicInteger(0);
        RestClient failingRestClient = RestClient.builder()
                .requestFactory((uri, method) -> {
                    attempts.incrementAndGet();
                    throw HttpClientErrorException.create(
                            HttpStatusCode.valueOf(402),
                            "Payment Required",
                            HttpHeaders.EMPTY,
                            new byte[0],
                            null
                    );
                })
                .build();

        HuggingFaceEmbeddingClient cooldownClient = new HuggingFaceEmbeddingClient(
                properties, new ObjectMapper(), failingRestClient);

        assertEquals(Optional.empty(), cooldownClient.embed("nồng độ cồn"));
        assertEquals(Optional.empty(), cooldownClient.embed("đội mũ bảo hiểm"));
        assertEquals(1, attempts.get());
    }
}
