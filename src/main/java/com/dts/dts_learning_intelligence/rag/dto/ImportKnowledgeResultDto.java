package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ImportKnowledgeResultDto {
    private int totalSubmitted;
    private int inserted;
    private int skippedDuplicates;
    private int embedded;
    private int failedEmbeddings;
    private String lastError;
}
