package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatTurnDto {

    @NotBlank(message = "Vai trò hội thoại không được để trống")
    @Pattern(regexp = "(?i)^(user|assistant)$", message = "Vai trò hội thoại phải là user hoặc assistant")
    private String role;

    @NotBlank(message = "Nội dung hội thoại không được để trống")
    @Size(max = 2000, message = "Mỗi lượt hội thoại tối đa 2000 ký tự")
    private String content;
}
