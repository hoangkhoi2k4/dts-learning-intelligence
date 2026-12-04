package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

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
}
