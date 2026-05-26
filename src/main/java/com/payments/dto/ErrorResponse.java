package com.payments.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;

import java.time.Instant;
import java.util.List;

@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String code,
        String message,
        List<FieldError> fieldErrors,
        String traceId,
        Instant timestamp
) {
    @Builder
    public record FieldError(String field, String message) {}

    public static ErrorResponse of(String code, String message, String traceId) {
        return ErrorResponse.builder()
                .code(code)
                .message(message)
                .traceId(traceId)
                .timestamp(Instant.now())
                .build();
    }
}
