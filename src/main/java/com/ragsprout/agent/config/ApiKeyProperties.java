package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "security.api-key")
public class ApiKeyProperties {
    
    private boolean enabled;
}
