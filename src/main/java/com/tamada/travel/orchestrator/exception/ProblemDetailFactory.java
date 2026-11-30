package com.tamada.travel.orchestrator.exception;

import com.tamada.travel.orchestrator.observability.CorrelationIdContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.net.URI;
import java.time.Instant;
import java.util.Map;

/**
 * Единая фабрика ответов об ошибках в формате RFC 9457 Problem Details
 * с обратной совместимостью полей контракта ({@code timestamp}, {@code error}, {@code message}, {@code path}, {@code validationErrors}).
 */
public final class ProblemDetailFactory {

    private ProblemDetailFactory() {
    }

    public static ProblemDetail create(
            HttpStatus status,
            String errorTypeSlug,
            String detail,
            String path,
            Map<String, String> validationErrors
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:tamada:error:" + errorTypeSlug));
        problem.setTitle(status.getReasonPhrase());
        if (path != null && !path.isBlank()) {
            problem.setInstance(URI.create(path));
        }
        problem.setProperty("timestamp", Instant.now().toString());
        problem.setProperty("error", status.getReasonPhrase());
        problem.setProperty("message", detail);
        problem.setProperty("path", path);

        String correlationId = CorrelationIdContext.getCorrelationId();
        if (correlationId != null && !correlationId.isBlank()) {
            problem.setProperty("correlationId", correlationId);
        }
        if (validationErrors != null && !validationErrors.isEmpty()) {
            problem.setProperty("validationErrors", validationErrors);
        }
        return problem;
    }
}
