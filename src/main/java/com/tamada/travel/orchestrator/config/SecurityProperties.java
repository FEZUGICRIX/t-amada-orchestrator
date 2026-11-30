package com.tamada.travel.orchestrator.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "security.api-key")
public record SecurityProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("X-API-KEY") String headerName,
        String apiKey
) {
    @ConstructorBinding
    public SecurityProperties {
        if (headerName == null || headerName.isBlank()) {
            headerName = "X-API-KEY";
        }
    }
}
