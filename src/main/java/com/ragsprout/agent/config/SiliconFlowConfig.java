package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "siliconflow")
public class SiliconFlowConfig {
    private String apiKey;
    private String baseUrl;
    private String embeddingModel;
    private String chatModel;
    private String rerankerModel;
    /** 流式回复的 completion token 上限（非思考模式） */
    private int streamMaxTokens = 2048;
    /** 流式回复的 completion token 上限（思考模式，reasoning_content 与正文共享） */
    private int thinkingMaxTokens = 8192;
    /** 批量向量化时单次请求的最大文本条数 */
    private int embeddingBatchSize = 32;
    /** 重试退避的起始间隔（毫秒），按 1x、2x、4x 递增 */
    private long retryBaseDelayMs = 1000;
    /** 语音转写模型（SiliconFlow /audio/transcriptions） */
    private String transcriptionModel = "FunAudioLLM/SenseVoiceSmall";
}
