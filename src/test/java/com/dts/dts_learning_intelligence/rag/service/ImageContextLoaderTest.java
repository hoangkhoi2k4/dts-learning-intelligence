package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.QuestionDetailDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ImageContextLoaderTest {

    @Test
    @DisplayName("Decode thành công ảnh base64 có data URL prefix hợp lệ")
    void decodesValidDataUrlImage() {
        ImageContextLoader loader = new ImageContextLoader();
        byte[] sample = new byte[]{10, 20, 30, 40};
        String dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(sample);

        RAGChatRequestDto req = RAGChatRequestDto.builder()
                .message("Biển này là gì?")
                .imageBase64(dataUrl)
                .build();

        Optional<ImageContextLoader.LoadedImage> loaded = loader.loadImage(req, null);
        assertTrue(loaded.isPresent());
        assertTrue(loaded.get().fromUserUpload());
        assertEquals("image/png", loaded.get().mimeType());
        assertArrayEquals(sample, loaded.get().bytes());
    }

    @Test
    @DisplayName("Tải và cache ảnh câu hỏi lý thuyết từ imageUrl")
    void fetchesAndCachesQuestionImageUrl() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ImageContextLoader loader = new ImageContextLoader(builder.build());

        byte[] imageBytes = new byte[]{1, 2, 3, 4, 5};
        server.expect(requestTo("https://cdn.dts.test/signs/p102.webp"))
                .andRespond(withSuccess(imageBytes, MediaType.APPLICATION_OCTET_STREAM));

        QuestionDetailDto detail = QuestionDetailDto.builder()
                .questionId(10)
                .imageUrl("https://cdn.dts.test/signs/p102.webp")
                .build();

        Optional<ImageContextLoader.LoadedImage> first = loader.loadImage(RAGChatRequestDto.builder().message("Giải thích").build(), detail);
        Optional<ImageContextLoader.LoadedImage> second = loader.loadImage(RAGChatRequestDto.builder().message("Hỏi thêm").build(), detail);

        server.verify(); // Chỉ gọi HTTP 1 lần nhờ cache
        assertTrue(first.isPresent());
        assertFalse(first.get().fromUserUpload());
        assertEquals("image/webp", first.get().mimeType());
        assertTrue(second.isPresent());
        assertArrayEquals(imageBytes, second.get().bytes());
    }
}
