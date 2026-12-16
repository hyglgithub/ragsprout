package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "tool")
public class ToolConfig {
    private boolean enabled;
    private String model;
}
