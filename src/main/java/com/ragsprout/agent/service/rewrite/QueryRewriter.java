package com.ragsprout.agent.service.rewrite;

import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.RewriteConfig;
import com.ragsprout.agent.model.ChatMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class QueryRewriter {

    private final SiliconFlowClient client;
    private final RewriteConfig config;

    private static final String REWRITE_PROMPT = """
            你是一个查询改写助手。根据对话历史和用户的最新问题，
            将问题改写为一个独立的完整的检索查询。

            要求：
            1. 如果最新问题中包含代词（它、这个、那个等）或省略了关键信息，请结合对话历史补全
            2. 如果问题已经足够完整清晰，请原样输出，不要画蛇添足
            3. 不要添加用户没有提到的信息
            4. 只输出改写后的查询，不要输出任何解释、前缀或多余内容
            5. 改写后的查询应该是一个独立的句子，脱离对话历史也能理解

            对话历史：
            %s

            用户最新问题：%s

            改写后的查询：""";

    /** 单轮完整问题无需改写；只有带指代/省略线索或存在对话历史时才调用模型 */
    private static boolean needsRewrite(List<ChatMessage> history, String query) {
        if (history != null && !history.isEmpty()) {
            return true;
        }
        if (query == null) {
            return false;
        }
        return java.util.regex.Pattern.compile("它|她|他|这个|那个|这些|那些|上述|前面|刚才|那么|该文档|该文件|该方案|此|呢")
                .matcher(query).find();
    }

    public String rewrite(List<ChatMessage> history, String currentQuery) {
        if (!config.isEnabled()) {
            return currentQuery;
        }
        if (!needsRewrite(history, currentQuery)) {
            return currentQuery;
        }

        try {
            String historyText = com.ragsprout.agent.util.TextUtil.formatHistory(history,
                    com.ragsprout.agent.util.TextUtil.CONTEXT_HISTORY_MAX_CHARS,
                    com.ragsprout.agent.util.TextUtil.CONTEXT_HISTORY_MESSAGE_MAX_CHARS);
            if (historyText.isEmpty()) {
                historyText = "（无历史对话）";
            }

            String prompt = String.format(REWRITE_PROMPT,
                    historyText, currentQuery);

            String rewritten = client.chat(null, prompt, config.getModel());

            if (rewritten != null && !rewritten.isEmpty() && rewritten.length() < 500) {
                log.debug("Query rewritten: '{}' -> '{}'", currentQuery, rewritten);
                return rewritten.trim();
            }
        } catch (Exception e) {
            log.warn("Query rewrite failed, using original: {}", e.getMessage());
        }

        return currentQuery;
    }
}
