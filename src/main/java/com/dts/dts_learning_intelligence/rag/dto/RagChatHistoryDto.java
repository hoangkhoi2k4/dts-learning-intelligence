package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RagChatHistoryDto {

    private UUID id;
    private String question;
    private String answer;
    private List<LegalSourceDto> sources;
    private String contextType;
    private String contextRefId;
    private boolean isFallback;
    private OffsetDateTime createdAt;
}
