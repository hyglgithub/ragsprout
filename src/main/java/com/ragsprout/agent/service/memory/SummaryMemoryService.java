package com.ragsprout.agent.service.memory;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.MemoryProperties;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.domain.ChatSession;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.common.util.TextUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@EnableScheduling
@RequiredArgsConstructor
public class SummaryMemoryService implements SessionMemoryService {

    private final MemoryProperties config;
    private final SiliconFlowClient siliconFlowClient;
    private final SessionRepository sessionRepository;
    private final Map<String, ChatSession> sessionStore = new ConcurrentHashMap<>();
    /** 摘要压缩涉及一次 LLM 调用，放到后台线程避免阻塞流式回复的完成事件 */
    private final java.util.concurrent.ExecutorService compressionExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "memory-compression");
                thread.setDaemon(true);
                return thread;
            });
    private final java.util.Set<String> compressing = ConcurrentHashMap.newKeySet();

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        compressionExecutor.shutdownNow();
    }

    @Override
    public List<ChatMessage> getMessages(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        ChatSession session = getOrHydrate(sessionId);
        synchronized (session) {
            return new ArrayList<>(session.getMessages());
        }
    }

    @Override
    public void addMessage(String sessionId, String role, String content) {
        if (sessionId == null) {
            return;
        }
        ChatSession session = getOrHydrate(sessionId);
        synchronized (session) {
            session.addMessage(new ChatMessage(role, content));
            log.debug("Added message to session {}, total: {}",
                    sessionId, session.getMessages().size());

            int totalTokens = estimateTotalTokens(session);
            if (totalTokens > config.getTokenThreshold()) {
                scheduleCompression(session);
            }
        }
    }

    /** 异步压缩会话摘要；同一会话同时只允许一个后台任务 */
    private void scheduleCompression(ChatSession session) {
        String sessionId = session.getSessionId();
        if (!compressing.add(sessionId)) {
            return;
        }
        compressionExecutor.execute(() -> {
            try {
                synchronized (session) {
                    compress(session);
                }
            } catch (Exception e) {
                log.warn("Summary compression failed for session {}: {}", sessionId, e.getMessage());
            } finally {
                compressing.remove(sessionId);
            }
        });
    }

    @Override
    public void clearSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        sessionStore.remove(sessionId);
        log.info("Cleared session: {}", sessionId);
    }

    @Override
    public boolean sessionExists(String sessionId) {
        return sessionId != null && sessionStore.containsKey(sessionId);
    }

    @Scheduled(fixedDelay = 300000)
    @Override
    public void cleanupExpiredSessions() {
        long timeout = config.getSessionTimeoutMinutes() * 60 * 1000L;
        long now = System.currentTimeMillis();
        int before = sessionStore.size();
        sessionStore.entrySet().removeIf(entry -> {
            boolean expired = (now - entry.getValue().getLastActiveAt()) > timeout;
            if (expired) {
                log.info("Cleaning up expired session: {}", entry.getKey());
            }
            return expired;
        });
        int cleaned = before - sessionStore.size();
        if (cleaned > 0) {
            log.info("Cleaned up {} expired sessions, {} remaining", cleaned, sessionStore.size());
        }
    }

    @Override
    public String getSummary(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        ChatSession session = getOrHydrate(sessionId);
        synchronized (session) {
            return session.getSummary();
        }
    }

    @Override
    public void removeLastTurn(String sessionId) {
        if (sessionId == null) {
            return;
        }
        ChatSession session = getOrHydrate(sessionId);
        synchronized (session) {
            List<ChatMessage> messages = session.getMessages();
            for (int i = messages.size() - 1; i >= 0; i--) {
                if ("user".equals(messages.get(i).getRole())) {
                    messages.subList(i, messages.size()).clear();
                    return;
                }
            }
        }
    }

    /**
     * 获取内存会话；缓存未命中（应用重启或会话超时清理）时从 SQLite 恢复最近消息与摘要，
     * 保证 SQLite 中保存的历史在多轮对话、追问改写下仍然可用。
     */
    private ChatSession getOrHydrate(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        ChatSession existing = sessionStore.get(sessionId);
        if (existing != null) {
            return existing;
        }
        return sessionStore.computeIfAbsent(sessionId, this::loadFromRepository);
    }

    private ChatSession loadFromRepository(String sessionId) {
        ChatSession session = new ChatSession(sessionId);
        try {
            String summary = sessionRepository.findSummary(sessionId);
            if (summary != null && !summary.isEmpty()) {
                session.setSummary(summary);
            }
            List<Map<String, Object>> rows = sessionRepository.findMessagesBySessionId(sessionId);
            int keepCount = Math.max(1, config.getMaxRounds() * 2);
            int start = Math.max(0, rows.size() - keepCount);
            for (int i = start; i < rows.size(); i++) {
                Map<String, Object> row = rows.get(i);
                Object role = row.get("role");
                Object content = row.get("content");
                if (role == null || content == null) {
                    continue;
                }
                String roleStr = String.valueOf(role);
                String contentStr = String.valueOf(content);
                // 中断且无正文的 assistant 行仅用于承载 agent_steps，不进入跨轮记忆
                if ("assistant".equals(roleStr) && contentStr.isBlank()) {
                    continue;
                }
                session.getMessages().add(new ChatMessage(roleStr, contentStr));
            }
            if (!session.getMessages().isEmpty() || session.getSummary() != null) {
                log.info("Hydrated session {} from SQLite: {} recent messages, hasSummary={}",
                        sessionId, session.getMessages().size(), session.getSummary() != null);
            }
        } catch (Exception e) {
            log.warn("Failed to hydrate session {} from SQLite: {}", sessionId, e.getMessage());
        }
        return session;
    }

    private void compress(ChatSession session) {
        List<ChatMessage> allMessages = session.getMessages();
        int keepCount = config.getMaxRounds() * 2;

        if (allMessages.size() <= keepCount) {
            return;
        }

        // Split: early messages (to compress) + recent messages (to keep)
        List<ChatMessage> earlyMessages = new ArrayList<>(
                allMessages.subList(0, allMessages.size() - keepCount));
        List<ChatMessage> recentMessages = new ArrayList<>(
                allMessages.subList(allMessages.size() - keepCount, allMessages.size()));

        // Build conversation text from early messages
        StringBuilder conversationText = new StringBuilder();
        for (ChatMessage msg : earlyMessages) {
            String roleName = "user".equals(msg.getRole()) ? "用户" : "助手";
            conversationText.append(roleName).append("：").append(msg.getContent()).append("\n");
        }

        // Build summarization prompt
        String existingSummary = session.getSummary();
        StringBuilder summaryPrompt = new StringBuilder();
        summaryPrompt.append("请将以下对话历史压缩为一段简洁的摘要，要求：\n");
        summaryPrompt.append("1. 保留用户的核心意图和关注点\n");
        summaryPrompt.append("2. 保留所有关键实体（产品名、订单号、日期、金额等）\n");
        summaryPrompt.append("3. 保留已经确认的结论和决定\n");
        summaryPrompt.append("4. 保留尚未解决的问题\n");
        summaryPrompt.append("5. 省略寒暄、重复确认、无关细节\n");
        summaryPrompt.append("6. 摘要以第三人称描述，控制在 200 字以内\n");

        if (existingSummary != null && !existingSummary.isEmpty()) {
            summaryPrompt.append("\n已有的历史摘要：\n").append(existingSummary).append("\n");
        }
        summaryPrompt.append("\n需要压缩的新对话：\n").append(conversationText);

        // Call LLM to generate summary
        String summary = siliconFlowClient.chat(
                "你是一个对话摘要助手，负责将对话历史压缩为简洁的摘要。",
                summaryPrompt.toString(),
                config.getSummaryModel());

        // Update session: set summary and keep only recent messages
        session.setSummary(summary);
        try {
            sessionRepository.updateSummary(session.getSessionId(), summary);
        } catch (Exception e) {
            log.warn("Failed to persist summary for session {}: {}",
                    session.getSessionId(), e.getMessage());
        }
        session.getMessages().clear();
        session.getMessages().addAll(recentMessages);

        log.info("[摘要压缩] session={}, 压缩 {} 条早期消息, 摘要: {}",
                session.getSessionId(), earlyMessages.size(), summary);
    }

    private int estimateTotalTokens(ChatSession session) {
        int total = 0;
        String summary = session.getSummary();
        if (summary != null && !summary.isEmpty()) {
            total += TextUtil.estimateTokens(summary);
        }
        for (ChatMessage msg : session.getMessages()) {
            total += TextUtil.estimateTokens(msg.getContent());
        }
        return total;
    }
}
