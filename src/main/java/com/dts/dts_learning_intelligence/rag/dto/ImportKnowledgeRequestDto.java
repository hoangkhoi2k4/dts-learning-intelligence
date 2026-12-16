package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ImportKnowledgeRequestDto {

    @NotEmpty(message = "Danh sách đoạn tri thức import không được rỗng")
    @Size(max = 500, message = "Mỗi lần import tối đa 500 đoạn tri thức")
    @Valid
    private List<CreateKnowledgeChunkRequestDto> items;

    @Builder.Default
    private boolean skipDuplicates = true;
}
