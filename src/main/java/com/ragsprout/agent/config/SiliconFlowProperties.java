package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "siliconflow")
public class SiliconFlowProperties {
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
    /** 图片内容识别（多模态）开关；关闭后图片文档不生成描述文本 */
    private boolean visionEnabled = true;
    /** 图片识别模型（SiliconFlow 多模态对话模型） */
    private String visionModel = "Qwen/Qwen3-VL-8B-Instruct";
    /** 图片识别输出 token 上限 */
    private int visionMaxTokens = 1024;
}
