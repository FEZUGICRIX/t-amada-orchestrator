package com.tamada.travel.orchestrator.observability;

import com.tamada.travel.orchestrator.exception.PayloadTooLargeException;
import com.tamada.travel.orchestrator.exception.ProblemDetailFactory;
import com.tamada.travel.orchestrator.service.idempotency.IdempotencyAcquisition;
import com.tamada.travel.orchestrator.service.idempotency.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Фильтр идемпотентности API запросов (IETF Idempotency-Key HTTP Header).
 * Перехватывает мутирующие запросы (POST, PUT, PATCH) с заголовком Idempotency-Key.
 * Обеспечивает:
 * 1. Немедленный возврат кэшированного ответа при повторе запроса (с заголовком Idempotent-Replayed: true).
 * 2. 409 Conflict при одновременных параллельных запросах с одним ключом.
 * 3. 422 Unprocessable Entity при попытке повторить ключ с другим телом запроса.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
@Slf4j
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String HEADER_IDEMPOTENT_REPLAYED = "Idempotent-Replayed";
    private static final int MAX_KEY_LENGTH = 128;
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH");

    private final @Nullable IdempotencyService idempotencyService;
    private final JsonMapper jsonMapper;

    public IdempotencyFilter(
            @Nullable IdempotencyService idempotencyService,
            JsonMapper jsonMapper
    ) {
        this.idempotencyService = idempotencyService;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (idempotencyService == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String idempotencyKey = request.getHeader(HEADER_IDEMPOTENCY_KEY);
        String method = request.getMethod() != null ? request.getMethod().toUpperCase(Locale.ROOT) : "";
        if (idempotencyKey == null || idempotencyKey.isBlank() || !MUTATING_METHODS.contains(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        idempotencyKey = idempotencyKey.trim();
        if (idempotencyKey.length() > MAX_KEY_LENGTH) {
            writeErrorResponse(response, HttpStatus.BAD_REQUEST, "invalid-idempotency-key",
                    "Idempotency-Key header exceeds maximum length of " + MAX_KEY_LENGTH + " characters",
                    request.getRequestURI());
            return;
        }
        CachedBodyHttpServletRequest requestWrapper;
        try {
            requestWrapper = new CachedBodyHttpServletRequest(request);
        } catch (PayloadTooLargeException ex) {
            log.warn("Payload too large on request to {}: {}", request.getRequestURI(), ex.getMessage());
            writeErrorResponse(response, HttpStatus.CONTENT_TOO_LARGE, "payload-too-large",
                    ex.getMessage(), request.getRequestURI());
            return;
        }
        ContentCachingResponseWrapper responseWrapper = new ContentCachingResponseWrapper(response);

        byte[] requestBody = requestWrapper.getCachedBody();
        String requestPath = request.getRequestURI();
        String payloadHash = computeRequestHash(method, requestPath, canonicalizeQuery(requestWrapper), requestBody);

        IdempotencyAcquisition acquisition;
        try {
            acquisition = idempotencyService.acquire(
                    idempotencyKey,
                    requestPath,
                    payloadHash,
                    Duration.ofMinutes(5)
            );
        } catch (Exception ex) {
            log.warn("Exception during idempotency acquire for key={}: {}, treating as conflict", idempotencyKey, ex.getMessage());
            acquisition = IdempotencyAcquisition.conflict(null);
        }

        switch (acquisition.outcome()) {
            case REPLAY -> {
                log.info("Serving replayed idempotency response for key={}", idempotencyKey);
                response.setStatus(acquisition.record().getResponseStatus() != null ? acquisition.record().getResponseStatus() : 200);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setHeader(HEADER_IDEMPOTENT_REPLAYED, "true");
                if (acquisition.record().getResponseBody() != null) {
                    response.getWriter().write(acquisition.record().getResponseBody());
                }
            }
            case CONFLICT -> {
                log.warn("Idempotency conflict for key={}", idempotencyKey);
                writeErrorResponse(response, HttpStatus.CONFLICT, "idempotency-conflict",
                        "A request with idempotency key '" + idempotencyKey + "' is currently being processed", requestPath);
            }
            case PAYLOAD_MISMATCH -> {
                log.warn("Idempotency payload mismatch for key={}", idempotencyKey);
                writeErrorResponse(response, HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-payload-mismatch",
                        "Idempotency key '" + idempotencyKey + "' was previously used with a different request payload", requestPath);
            }
            case PROCEED -> {
                try {
                    filterChain.doFilter(requestWrapper, responseWrapper);
                    int status = responseWrapper.getStatus();
                    byte[] responseBytes = responseWrapper.getContentAsByteArray();
                    String responseBody = new String(responseBytes, StandardCharsets.UTF_8);

                    if (status < 500) {
                        idempotencyService.markCompleted(idempotencyKey, status, responseBody);
                    } else {
                        idempotencyService.markFailed(idempotencyKey);
                    }
                } catch (Exception ex) {
                    idempotencyService.markFailed(idempotencyKey);
                    throw ex;
                } finally {
                    responseWrapper.copyBodyToResponse();
                }
            }
        }
    }

    private void writeErrorResponse(
            HttpServletResponse response,
            HttpStatus status,
            String errorSlug,
            String message,
            String path
    ) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        ProblemDetail problem = ProblemDetailFactory.create(status, errorSlug, message, path, null);
        response.getWriter().write(jsonMapper.writeValueAsString(problem));
    }

    private String computeRequestHash(String method, String requestPath, String canonicalQuery, byte[] requestBody) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateWithLengthPrefix(digest, safeUtf8(method));
            updateWithLengthPrefix(digest, safeUtf8(requestPath));
            updateWithLengthPrefix(digest, safeUtf8(canonicalQuery));
            updateWithLengthPrefix(digest, requestBody);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    private static void updateWithLengthPrefix(MessageDigest digest, byte[] data) {
        int len = data != null ? data.length : 0;
        digest.update((byte) (len >>> 24));
        digest.update((byte) (len >>> 16));
        digest.update((byte) (len >>> 8));
        digest.update((byte) len);
        if (len > 0) {
            digest.update(data);
        }
    }

    private static byte[] safeUtf8(String value) {
        return value != null ? value.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    private String canonicalizeQuery(HttpServletRequest request) {
        String queryString = request.getQueryString();
        if (queryString != null && !queryString.isBlank()) {
            Map<String, List<String>> grouped = new TreeMap<>();
            for (String segment : queryString.split("&")) {
                if (segment.isEmpty()) {
                    continue;
                }
                int eqIdx = segment.indexOf('=');
                String key = eqIdx >= 0 ? segment.substring(0, eqIdx) : segment;
                String value = eqIdx >= 0 ? segment.substring(eqIdx + 1) : null;
                grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            }
            return formatCanonicalQuery(grouped);
        }

        String contentType = request.getContentType();
        boolean isFormBody = contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE);
        if (!isFormBody) {
            Map<String, String[]> paramMap = request.getParameterMap();
            if (paramMap != null && !paramMap.isEmpty()) {
                Map<String, List<String>> grouped = new TreeMap<>();
                paramMap.forEach((key, values) -> {
                    if (key != null && values != null) {
                        grouped.put(key, Arrays.asList(values));
                    }
                });
                return formatCanonicalQuery(grouped);
            }
        }
        return "";
    }

    private static String formatCanonicalQuery(Map<String, List<String>> grouped) {
        if (grouped.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
            for (String value : entry.getValue()) {
                if (!sb.isEmpty()) {
                    sb.append('&');
                }
                sb.append(entry.getKey());
                if (value != null) {
                    sb.append('=').append(value);
                }
            }
        }
        return sb.toString();
    }

    private static class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {
        private static final int MAX_BODY_SIZE = 2 * 1024 * 1024; // 2 MB
        private final byte[] cachedBody;

        public CachedBodyHttpServletRequest(HttpServletRequest request) throws IOException {
            super(request);
            int contentLength = request.getContentLength();
            if (contentLength > MAX_BODY_SIZE) {
                throw new com.tamada.travel.orchestrator.exception.PayloadTooLargeException(
                        "Request payload exceeds maximum allowed size of " + MAX_BODY_SIZE + " bytes"
                );
            }
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int bytesRead;
            int totalBytes = 0;
            try (InputStream is = request.getInputStream()) {
                while ((bytesRead = is.read(buffer)) != -1) {
                    totalBytes += bytesRead;
                    if (totalBytes > MAX_BODY_SIZE) {
                        throw new com.tamada.travel.orchestrator.exception.PayloadTooLargeException(
                                "Request payload exceeds maximum allowed size of " + MAX_BODY_SIZE + " bytes"
                        );
                    }
                    baos.write(buffer, 0, bytesRead);
                }
            }
            this.cachedBody = baos.toByteArray();
        }

        public byte[] getCachedBody() {
            return cachedBody;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream byteArrayInputStream = new ByteArrayInputStream(this.cachedBody);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return byteArrayInputStream.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                }

                @Override
                public int read() {
                    return byteArrayInputStream.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
