package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LegalDocumentSummaryDto {
    private String documentNumber;
    private String documentTitle;
    private long totalChunks;
    private long validChunks;
    private long expiredChunks;
    private long amendedChunks;
    private long embeddedChunks;
}
