package com.tamada.travel.orchestrator.observability;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * HTTP фильтр для извлечения или генерации Correlation ID и установки базовых заголовков безопасности.
 * Защищает MDC/логи от CRLF-инъекций и слишком длинных значений заголовка.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@NullMarked
public class CorrelationIdFilter extends OncePerRequestFilter {

    private static final int MAX_CORRELATION_ID_LENGTH = 128;
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\r\\n\\p{Cntrl}]");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String rawCorrelationId = request.getHeader(CorrelationIdContext.HEADER_CORRELATION_ID);
        if (rawCorrelationId == null || rawCorrelationId.isBlank()) {
            rawCorrelationId = request.getHeader(CorrelationIdContext.HEADER_REQUEST_ID);
        }

        String correlationId = sanitizeCorrelationId(rawCorrelationId);
        if (correlationId == null) {
            correlationId = UUID.randomUUID().toString();
        }

        CorrelationIdContext.setCorrelationId(correlationId);
        response.setHeader(CorrelationIdContext.HEADER_CORRELATION_ID, correlationId);
        response.setHeader("X-Content-Type-Options", "nosniff");

        try {
            filterChain.doFilter(request, response);
        } finally {
            CorrelationIdContext.clear();
        }
    }

    private static @Nullable String sanitizeCorrelationId(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String sanitized = CONTROL_CHARACTERS.matcher(value).replaceAll("").trim();
        if (sanitized.isEmpty()) {
            return null;
        }
        return sanitized.length() > MAX_CORRELATION_ID_LENGTH
                ? sanitized.substring(0, MAX_CORRELATION_ID_LENGTH)
                : sanitized;
    }
}
