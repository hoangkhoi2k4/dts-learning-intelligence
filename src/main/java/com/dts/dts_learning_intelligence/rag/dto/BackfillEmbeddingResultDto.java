package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BackfillEmbeddingResultDto {
    private int processed;
    private int succeeded;
    private int failed;
    private long remainingMissing;
    private String lastError;
}
