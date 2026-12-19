package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "rewrite")
public class RewriteProperties {
    private boolean enabled;
    private String model;
}
