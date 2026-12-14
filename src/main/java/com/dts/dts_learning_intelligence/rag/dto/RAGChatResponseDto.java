package com.dts.dts_learning_intelligence.rag.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

import java.util.List;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RAGChatResponseDto {

    private UUID historyId;
    private String answer;
    private List<LegalSourceDto> sources;
    private String contextUsed;
    private int remainingDailyQueries;
    private boolean isFallback;
    private Boolean outOfScope;
    private List<String> suggestedActions;
    private QuestionDetailDto questionDetail;
    private String provider;
    private String modelUsed;
}
