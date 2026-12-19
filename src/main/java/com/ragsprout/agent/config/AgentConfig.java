package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Agentic RAG 配置。agent.web-search.deepseek.api-key 来自环境变量 DEEPSEEK_API_KEY（默认空）。
 */
@Data
@ConfigurationProperties(prefix = "agent")
public class AgentConfig {

    /** 是否启用统一 agent loop；false 时回退旧的意图分流 + 固定两轮工具调用链路 */
    private boolean enabled = true;

    /**
     * agent 规划与回答使用的模型（SiliconFlow），默认 Qwen/Qwen3-32B。
     * 可通过 AGENT_MODEL / agent.model 覆盖；实测多步工具调用与引用稳定性不足时，
     * 可切换为工具调用更强的模型（如 deepseek-ai/DeepSeek-V4.1-Flash）。
     */
    private String model = "Qwen/Qwen3-32B";

    /** agent 最大工具调用轮次，达到后强制不带工具生成最终回答 */
    private int maxSteps = 6;

    /** 单次工具结果回填给模型的最大字符数 */
    private int toolResultMaxChars = 2000;

    /** 回填给模型的全部工具结果累计字符预算 */
    private int contextBudgetChars = 30000;

    private WebSearch webSearch = new WebSearch();

    @Data
    public static class WebSearch {
        private DeepSeek deepseek = new DeepSeek();
        /** 单次联网请求超时（毫秒） */
        private int timeoutMs = 10000;
        /** web_search 默认返回条数 */
        private int defaultCount = 5;
        /** web_search 最大返回条数 */
        private int maxCount = 10;
        /** fetch_url 返回正文最大字符数 */
        private int maxContentChars = 4000;
        /** 408/429/5xx/网络错误重试基线延迟（毫秒） */
        private long retryBaseDelayMs = 500;
        /** 最大重试次数 */
        private int maxRetries = 3;

        @Data
        public static class DeepSeek {
            private String baseUrl = "https://api.deepseek.com/v1";
            private String apiKey = "";
        }
    }
}
