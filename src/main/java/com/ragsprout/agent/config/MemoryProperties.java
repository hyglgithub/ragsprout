package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "memory")
public class MemoryProperties {
    private int maxRounds;
    private int tokenThreshold;
    private int sessionTimeoutMinutes;
    private String summaryModel;
}
