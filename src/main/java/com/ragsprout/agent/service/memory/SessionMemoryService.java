package com.ragsprout.agent.service.memory;

import com.ragsprout.agent.domain.ChatMessage;

import java.util.List;

public interface SessionMemoryService {
    List<ChatMessage> getMessages(String sessionId);
    void addMessage(String sessionId, String role, String content);
    void clearSession(String sessionId);
    boolean sessionExists(String sessionId);
    void cleanupExpiredSessions();

    default String getSummary(String sessionId) {
        return null;
    }

    /** 移除最近一轮对话（最后一条 user 消息及其后的回复），用于重新生成/编辑时替换旧回答 */
    default void removeLastTurn(String sessionId) {
    }
}
