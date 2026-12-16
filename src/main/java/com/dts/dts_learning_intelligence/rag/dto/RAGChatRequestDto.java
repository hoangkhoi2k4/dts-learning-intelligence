package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RAGChatRequestDto {

    @NotBlank(message = "Câu hỏi không được để trống")
    @Size(max = 500, message = "Câu hỏi không được vượt quá 500 ký tự")
    private String message;

    private String contextType; // GENERAL, THEORY_QUESTION, SIMULATION_SCENARIO, THEORY_SKILL
    private String contextRefId; // ID câu hỏi hoặc mã kỹ năng

    @Size(max = 10, message = "Đáp án đã chọn không hợp lệ")
    private String selectedAnswer;

    @Builder.Default
    private String licenseClass = "B";

    @Valid
    @Size(max = 10, message = "Lịch sử hội thoại tối đa 10 lượt gần nhất")
    private List<ChatTurnDto> conversationHistory;

    @Size(max = 6_000_000, message = "Kích thước ảnh đính kèm vượt quá giới hạn cho phép (tối đa ~4MB)")
    private String imageBase64;

    @Size(max = 50, message = "Định dạng ảnh không hợp lệ")
    private String imageMimeType;
}
