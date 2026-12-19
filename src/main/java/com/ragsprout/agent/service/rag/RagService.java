package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.domain.AgentStep;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchHit;
import com.ragsprout.agent.core.PiAgentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 应用入口到 Pi Agent 核心的唯一门面。
 *
 * <p>整个应用以 Pi（{@code dev.pi.agent.AgentLoop}）作为唯一 Agent 引擎：
 * 模型自主决定工具调用、技能加载与多步执行；本类只保留 Controller 层面的
 * 便捷重载与 SSE 回调契约 {@link StreamCallback}，不再包含旧的意图分流 /
 * 固定两轮工具调用链路。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagService {

    private final PiAgentService piAgentService;

    public RagResponse execute(String question) {
        return piAgentService.execute(question);
    }

    public RagResponse execute(String question, String sessionId) {
        return piAgentService.execute(question, sessionId);
    }

    public RagResponse execute(String question, String sessionId, boolean thinking, boolean search,
                               List<String> docIds, boolean replaceLastTurn, List<?> attachments) {
        return piAgentService.execute(question, sessionId, thinking, search, docIds,
                replaceLastTurn, attachments);
    }

    public void executeStreaming(String question, String sessionId, StreamCallback callback) {
        piAgentService.executeStreaming(question, sessionId, false, false, null, false, null, callback);
    }

    public void executeStreaming(String question, String sessionId, boolean thinking,
                                 StreamCallback callback) {
        piAgentService.executeStreaming(question, sessionId, thinking, false, null, false, null, callback);
    }

    public void executeStreaming(String question, String sessionId, boolean thinking,
                                 boolean search, StreamCallback callback) {
        piAgentService.executeStreaming(question, sessionId, thinking, search, null, false, null, callback);
    }

    public void executeStreaming(String question, String sessionId, boolean thinking,
                                 boolean search, List<String> docIds, StreamCallback callback) {
        piAgentService.executeStreaming(question, sessionId, thinking, search, docIds, false, null, callback);
    }

    public void executeStreaming(String question, String sessionId, boolean thinking,
                                 boolean search, List<String> docIds, boolean replaceLastTurn,
                                 List<?> attachments, StreamCallback callback) {
        piAgentService.executeStreaming(question, sessionId, thinking, search, docIds,
                replaceLastTurn, attachments, callback);
    }

    public interface StreamCallback {
        void onToken(String token);

        /** 思考模式下的推理增量 */
        default void onThinking(String thinking) {
        }

        /** 智能搜索命中的知识库文档 */
        default void onSearch(String query, List<SearchHit> hits) {
        }

        /** Agent 工具执行步骤（running / success / error） */
        default void onStep(AgentStep step) {
        }

        /** 客户端停止/断开时由 SSE 层置位，模型循环每轮/工具执行前检查 */
        default boolean isCancelled() {
            return false;
        }

        void onComplete(RagResponse response);
        void onError(Exception e);
    }
}
