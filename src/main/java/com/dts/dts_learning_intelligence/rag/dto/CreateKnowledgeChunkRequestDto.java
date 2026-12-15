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
public class CreateKnowledgeChunkRequestDto {

    @NotBlank(message = "Tên văn bản không được để trống.")
    @Size(max = 500)
    private String documentTitle;

    @NotBlank(message = "Số hiệu văn bản không được để trống.")
    @Size(max = 100)
    private String documentNumber;

    @Size(max = 100)
    private String chapter;

    @Size(max = 50)
    private String article;

    @Size(max = 50)
    private String clause;

    @Size(max = 50)
    private String point;

    @NotBlank(message = "Nội dung tri thức không được để trống.")
    @Size(min = 10, max = 10000)
    private String content;

    @Pattern(regexp = "VALID|EXPIRED|AMENDED", message = "Trạng thái phải là VALID, EXPIRED hoặc AMENDED.")
    @Builder.Default
    private String validityStatus = "VALID";
}
