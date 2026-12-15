package com.dts.dts_learning_intelligence.rag.exception;

import lombok.Getter;

import java.time.OffsetDateTime;

@Getter
public class UserAiBlockedException extends RuntimeException {

    private final boolean permanent;
    private final OffsetDateTime blockedUntil;
    private final String reason;

    public UserAiBlockedException(String message, boolean permanent, OffsetDateTime blockedUntil, String reason) {
        super(message);
        this.permanent = permanent;
        this.blockedUntil = blockedUntil;
        this.reason = reason;
    }
}
