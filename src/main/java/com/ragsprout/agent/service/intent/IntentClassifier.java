package com.ragsprout.agent.service.intent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.IntentConfig;
import com.ragsprout.agent.model.ChatMessage;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class IntentClassifier {

    private final SiliconFlowClient client;
    private final IntentConfig config;
    private final Gson gson = new Gson();

    public static final String INTENT_KNOWLEDGE = "knowledge";
    public static final String INTENT_TOOL = "tool";
    public static final String INTENT_CHITCHAT = "chitchat";
    public static final String INTENT_CLARIFICATION = "clarification";

    private static final Set<String> VALID_INTENTS = Set.of(
            INTENT_KNOWLEDGE, INTENT_TOOL, INTENT_CHITCHAT, INTENT_CLARIFICATION);

    private static final Set<String> CHITCHAT_KEYWORDS = Set.of(
            "你好", "您好", "谢谢", "感谢", "再见", "拜拜",
            "哈哈", "嗯嗯", "好的", "收到", "明白了", "ok");

    private static final String CLASSIFY_PROMPT = """
            你是一个意图分类助手。根据对话历史和用户的最新消息，判断用户的意图类别。

            意图类别定义：
            1. knowledge - 知识检索：用户想从个人知识库、笔记、文档、表格、截图资料中查找、总结或解释信息。
               示例："我的笔记里部署流程是怎么写的""帮我总结一下上传的架构文档""2026年5月知芽Pro的销售额是多少？""产品评审会的时间和地点是什么？"
            2. tool - 工具调用：用户明确想使用业务工具查询订单状态、物流进度、年假余额等实时个人业务数据，或执行某个操作。
               示例："查一下我的订单状态""我还剩几天年假"
            3. chitchat - 闲聊对话：用户在打招呼、感谢、闲聊，不涉及具体知识问题。
               示例："你好""谢谢""你是AI吗""今天心情不好"
            4. clarification - 引导澄清：用户的问题太模糊，完全缺少关键信息且无法确定意图。
               示例："有什么推荐的""怎么办""帮我看看"

            判断规则：
            - 结合对话历史判断，相同的话在不同上下文中意图可能不同
            - 文档、表格、笔记、手册、截图里的内容（包括销售额、库存、负责人、时间地点、流程、政策、配置等）一律属于知识检索，即使问法像在查询数据
            - 只有问题明确涉及订单、物流、年假等业务工具时才是工具调用
            - 在无法判断意图时分类为 clarification，不要归为 tool
            - 助手身份是“知芽”个人知识库助手，不是智能客服；生成回复时保持该身份，不要使用客服话术
            - 以 JSON 格式输出：
              - 如果意图是 chitchat 或 clarification，同时生成回复内容：{"intent": "分类结果", "confidence": 置信度, "reply": "回复内容"}
              - 如果意图是 knowledge 或 tool：{"intent": "分类结果", "confidence": 置信度}
            - 不要输出 JSON 以外的任何内容

            对话历史：
            %s

            用户最新消息：%s
            """;

    /** 短问候快速路径判定（不调用 LLM） */
    public static boolean isGreetingFastPath(String query) {
        return query != null && query.length() <= 6 && CHITCHAT_KEYWORDS.contains(query.trim());
    }

    public IntentResult classify(List<ChatMessage> history, String query) {
        if (!config.isEnabled()) {
            return new IntentResult(INTENT_KNOWLEDGE, 1.0);
        }

        if (isGreetingFastPath(query)) {
            log.debug("Intent classified by rules: chitchat (query='{}')", query);
            return new IntentResult(INTENT_CHITCHAT, 0.99);
        }

        try {
            IntentResult result = classifyByLLM(history, query);

            if (result.getConfidence() < config.getConfidenceThreshold()) {
                log.warn("Low confidence intent: {}, falling back to knowledge",
                        result.getConfidence());
                return new IntentResult(INTENT_KNOWLEDGE, 0.5);
            }

            log.info("Intent classified: {} (confidence={})", result.getIntent(), result.getConfidence());
            return result;
        } catch (Exception e) {
            log.warn("Intent classification failed, defaulting to knowledge: {}", e.getMessage());
            return new IntentResult(INTENT_KNOWLEDGE, 0.5);
        }
    }

    private IntentResult classifyByLLM(List<ChatMessage> history, String query) {
        String historyText = com.ragsprout.agent.util.TextUtil.formatHistory(history,
                com.ragsprout.agent.util.TextUtil.CONTEXT_HISTORY_MAX_CHARS,
                com.ragsprout.agent.util.TextUtil.CONTEXT_HISTORY_MESSAGE_MAX_CHARS);
        if (historyText.isEmpty()) {
            historyText = "（无历史对话）";
        }

        String prompt = String.format(CLASSIFY_PROMPT, historyText, query);
        String response = client.chat(null, prompt, config.getModel());

        return parseIntentResult(response);
    }

    private IntentResult parseIntentResult(String content) {
        try {
            JsonObject result = gson.fromJson(content.trim(), JsonObject.class);
            String intent = result.get("intent").getAsString();
            double confidence = result.has("confidence")
                    ? result.get("confidence").getAsDouble() : 0.8;
            String reply = result.has("reply") && !result.get("reply").isJsonNull()
                    ? result.get("reply").getAsString() : null;

            if (!VALID_INTENTS.contains(intent)) {
                log.warn("Invalid intent from LLM: '{}', falling back to knowledge", intent);
                return new IntentResult(INTENT_KNOWLEDGE, 0.5);
            }

            return new IntentResult(intent, confidence, reply);
        } catch (JsonSyntaxException | NullPointerException | IllegalStateException e) {
            log.warn("Failed to parse intent JSON: '{}', falling back to knowledge", content);
            return new IntentResult(INTENT_KNOWLEDGE, 0.5);
        }
    }

    @Data
    @AllArgsConstructor
    public static class IntentResult {
        private String intent;
        private double confidence;
        private String reply;

        public IntentResult(String intent, double confidence) {
            this(intent, confidence, null);
        }
    }
}
