package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网页链接导入配置（单篇 URL 正文提取）。
 */
@Data
@ConfigurationProperties(prefix = "url-import")
public class UrlImportProperties {
    private boolean enabled = true;
    /** 仅测试/内网部署时允许访问本机或私有地址；默认禁止以防 SSRF */
    private boolean allowPrivateHosts = false;
    private int connectTimeoutMs = 10_000;
    private int readTimeoutMs = 15_000;
    private int maxRedirects = 5;
    private int maxBytes = 5 * 1024 * 1024;
    private int minContentChars = 40;
}
