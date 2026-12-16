package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "rag")
public class RagConfig {
    private int chunkSize;
    private int chunkOverlap;
    private int topK;
    private int denseRecallTopK;
    private int sparseRecallTopK;
    private int rrfK;
    /** SSE 流式响应超时（毫秒），需覆盖思考模式下的完整生成时间 */
    private long streamTimeoutMs = 300000L;
}
