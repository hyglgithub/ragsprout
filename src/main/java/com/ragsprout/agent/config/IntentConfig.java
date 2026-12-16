package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "intent")
public class IntentConfig {
    private boolean enabled;
    private String model;
    private double confidenceThreshold;
}
