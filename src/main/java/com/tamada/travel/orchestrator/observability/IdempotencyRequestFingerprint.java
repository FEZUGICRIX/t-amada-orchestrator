package com.tamada.travel.orchestrator.observability;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Computes the stable fingerprint used to compare idempotent HTTP requests. */
final class IdempotencyRequestFingerprint {

    private IdempotencyRequestFingerprint() {
    }

    static String compute(String method, HttpServletRequest request, byte[] requestBody) {
        String requestPath = request.getRequestURI();
        String canonicalQuery = canonicalizeQuery(request);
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

    private static String canonicalizeQuery(HttpServletRequest request) {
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

}
