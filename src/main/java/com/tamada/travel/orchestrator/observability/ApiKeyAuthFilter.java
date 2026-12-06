package com.tamada.travel.orchestrator.observability;

import org.jspecify.annotations.NullMarked;
import com.tamada.travel.orchestrator.config.SecurityProperties;
import com.tamada.travel.orchestrator.exception.ProblemDetailFactory;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Фильтр проверки API-ключа / авторизации (OWASP A01: Broken Access Control).
 * Контролируется флагом {@code security.api-key.enabled} (по умолчанию false).
 * При включении защищает все бизнес-эндпоинты и чувствительные actuator-эндпоинты (/metrics, /prometheus, /info),
 * оставляя открытыми только health-пробы (/actuator/health/**) и OpenAPI/Swagger.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
@EnableConfigurationProperties(SecurityProperties.class)
@Slf4j
@NullMarked
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private final SecurityProperties properties;
    private final JsonMapper jsonMapper;

    public ApiKeyAuthFilter(SecurityProperties properties, JsonMapper jsonMapper) {
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @PostConstruct
    void validateConfiguration() {
        if (properties.enabled() && (properties.apiKey() == null || properties.apiKey().isBlank())) {
            throw new IllegalStateException("security.api-key.api-key must be configured when security.api-key.enabled=true");
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!properties.enabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        if (path.equals("/actuator/health")
                || path.startsWith("/actuator/health/")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")) {
            filterChain.doFilter(request, response);
            return;
        }

        String headerName = properties.headerName() != null ? properties.headerName() : "X-API-KEY";
        String providedKey = request.getHeader(headerName);

        boolean isKeyValid = providedKey != null
                && properties.apiKey() != null
                && !properties.apiKey().isBlank()
                && MessageDigest.isEqual(
                        providedKey.getBytes(StandardCharsets.UTF_8),
                        properties.apiKey().getBytes(StandardCharsets.UTF_8));

        if (!isKeyValid) {
            log.warn("Unauthorized request to {}: missing or invalid API key", path);
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            ProblemDetail problem = ProblemDetailFactory.create(
                    HttpStatus.UNAUTHORIZED,
                    "unauthorized",
                    "Missing or invalid API key in header " + headerName,
                    path,
                    null
            );
            response.getWriter().write(jsonMapper.writeValueAsString(problem));
            return;
        }

        filterChain.doFilter(request, response);
    }
}
