package com.tamada.travel.orchestrator.service.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "security.encryption")
public record EncryptionProperties(
        @DefaultValue("true") boolean enabled,
        String secretKey
) {
    @ConstructorBinding
    public EncryptionProperties {
    }
}
