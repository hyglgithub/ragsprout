package com.ragsprout.agent.repository;

import com.ragsprout.agent.domain.ChatMessage;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.lang.reflect.Type;
import java.util.*;

@Slf4j
@Repository
@RequiredArgsConstructor
public class SessionRepository {

    private final JdbcTemplate jdbc;
    private final Gson gson = new Gson();
    private static final Type CITATIONS_TYPE = new TypeToken<List<Map<String, Object>>>(){}.getType();

    public void saveSession(String sessionId, String title) {
        jdbc.update(
                "INSERT OR IGNORE INTO sessions (session_id, title) VALUES (?, ?)",
                sessionId, title
        );
    }

    public void updateSessionOnMessage(String sessionId, String title, int messageCount) {
        jdbc.update(
                "INSERT INTO sessions (session_id, title, message_count, last_active_at) " +
                "VALUES (?, ?, ?, datetime('now')) " +
                "ON CONFLICT(session_id) DO UPDATE SET " +
                "title = CASE WHEN sessions.title IS NULL OR sessions.title = '' " +
                "THEN excluded.title ELSE sessions.title END, " +
                "message_count = ?, " +
                "last_active_at = datetime('now')",
                sessionId, title, messageCount, messageCount
        );
    }

    public void saveMessage(String sessionId, String role, String content, List<?> citations) {
        saveMessage(sessionId, role, content, citations, null, null, null);
    }

    public void saveMessage(String sessionId, String role, String content, List<?> citations,
                            String thinking, Integer thinkingSeconds, List<?> searchResults) {
        saveMessage(sessionId, role, content, citations, thinking, thinkingSeconds,
                searchResults, null);
    }

    /** 保存消息；attachments 为用户消息附带的文件元数据（刷新后用于恢复附件卡片） */
    public void saveMessage(String sessionId, String role, String content, List<?> citations,
                            String thinking, Integer thinkingSeconds, List<?> searchResults,
                            List<?> attachments) {
        saveMessage(sessionId, role, content, citations, thinking, thinkingSeconds,
                searchResults, attachments, null);
    }

    /** 保存消息；agentSteps 为 agent 执行步骤 JSON（刷新后恢复步骤区与网页来源） */
    public void saveMessage(String sessionId, String role, String content, List<?> citations,
                            String thinking, Integer thinkingSeconds, List<?> searchResults,
                            List<?> attachments, List<?> agentSteps) {
        saveMessage(sessionId, role, content, citations, thinking, thinkingSeconds, null,
                searchResults, attachments, agentSteps);
    }

    /** 保存消息；thinkingDurationMs 为最后一轮思考的精确耗时（毫秒），优先于整秒字段用于刷新后展示 */
    public void saveMessage(String sessionId, String role, String content, List<?> citations,
                            String thinking, Integer thinkingSeconds, Long thinkingDurationMs,
                            List<?> searchResults, List<?> attachments, List<?> agentSteps) {
        String citationsJson = (citations != null && !citations.isEmpty())
                ? gson.toJson(citations) : null;
        String searchResultsJson = (searchResults != null && !searchResults.isEmpty())
                ? gson.toJson(searchResults) : null;
        String attachmentsJson = (attachments != null && !attachments.isEmpty())
                ? gson.toJson(attachments) : null;
        String agentStepsJson = (agentSteps != null && !agentSteps.isEmpty())
                ? gson.toJson(agentSteps) : null;
        jdbc.update(
                "INSERT INTO messages (session_id, role, content, citations, thinking, thinking_seconds, thinking_duration_ms, search_results, attachments, agent_steps) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                sessionId, role, content, citationsJson, thinking, thinkingSeconds, thinkingDurationMs,
                searchResultsJson, attachmentsJson, agentStepsJson
        );
    }

    /** 标记会话最近一条 assistant 消息为中断轮（用于刷新后恢复“执行已中断”状态） */
    public void markLastAssistantInterrupted(String sessionId) {
        jdbc.update(
                "UPDATE messages SET interrupted = 1 WHERE id = (" +
                        "SELECT id FROM messages WHERE session_id = ? AND role = 'assistant' " +
                        "ORDER BY id DESC LIMIT 1)",
                sessionId
        );
    }

    /**
     * 删除会话最近一轮（最后一条 user 消息及其后的助手回复），
     * 用于重新生成/编辑最新提问时替换旧回答，避免历史重复。
     */
    public boolean deleteLastTurn(String sessionId) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM messages WHERE session_id = ? AND role = 'user' ORDER BY id DESC LIMIT 1",
                Long.class, sessionId
        );
        if (ids.isEmpty()) {
            return false;
        }
        return jdbc.update("DELETE FROM messages WHERE session_id = ? AND id >= ?",
                sessionId, ids.get(0)) > 0;
    }

    public List<Map<String, Object>> findAllSessions() {
        return jdbc.queryForList(
                "SELECT s.session_id, s.title, s.message_count, s.created_at, s.last_active_at, " +
                "s.pinned, s.pinned_at, " +
                "(SELECT content FROM messages WHERE session_id = s.session_id ORDER BY id DESC LIMIT 1) as last_message " +
                "FROM sessions s " +
                "ORDER BY s.pinned DESC, COALESCE(s.pinned_at, s.last_active_at) DESC, s.last_active_at DESC"
        );
    }

    /** 批量置顶/取消置顶，返回实际存在并已更新的会话 ID。 */
    @org.springframework.transaction.annotation.Transactional
    public List<String> setPinned(List<String> sessionIds, boolean pinned) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return List.of();
        }
        List<String> updated = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String sessionId : sessionIds) {
            if (sessionId == null || !seen.add(sessionId)) {
                continue;
            }
            int rows = pinned
                    ? jdbc.update("UPDATE sessions SET pinned = 1, pinned_at = datetime('now') WHERE session_id = ?", sessionId)
                    : jdbc.update("UPDATE sessions SET pinned = 0, pinned_at = NULL WHERE session_id = ?", sessionId);
            if (rows > 0) {
                updated.add(sessionId);
            }
        }
        return updated;
    }

    public List<Map<String, Object>> findMessagesBySessionId(String sessionId) {
        return jdbc.queryForList(
                "SELECT role, content, citations, thinking, thinking_seconds, thinking_duration_ms, search_results, attachments, agent_steps, interrupted, created_at FROM messages " +
                "WHERE session_id = ? ORDER BY id ASC",
                sessionId
        );
    }

    @org.springframework.transaction.annotation.Transactional
    public void deleteSession(String sessionId) {
        // SQLite 的 PRAGMA foreign_keys 是连接级别的，连接池里其他连接可能未开启级联删除，
        // 因此显式删除消息，避免孤儿消息留在库里
        jdbc.update("DELETE FROM messages WHERE session_id = ?", sessionId);
        jdbc.update("DELETE FROM sessions WHERE session_id = ?", sessionId);
    }

    public String findSummary(String sessionId) {
        List<String> results = jdbc.queryForList(
                "SELECT summary FROM sessions WHERE session_id = ? LIMIT 1",
                String.class, sessionId
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public void updateSummary(String sessionId, String summary) {
        jdbc.update("UPDATE sessions SET summary = ? WHERE session_id = ?", summary, sessionId);
    }

    public int countMessages(String sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM messages WHERE session_id = ?",
                Integer.class, sessionId
        );
        return count == null ? 0 : count;
    }

    public void updateTitle(String sessionId, String title) {
        jdbc.update("UPDATE sessions SET title = ? WHERE session_id = ?", title, sessionId);
    }

    private static final int SEARCH_LIMIT = 20;
    private static final int SEARCH_SCAN_LIMIT = 200;

    static String escapeLike(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public List<Map<String, Object>> searchByKeyword(String keyword) {
        if (keyword == null || keyword.isEmpty()) {
            return List.of();
        }
        String escaped = escapeLike(keyword);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.session_id, s.title, m.content, m.created_at " +
                "FROM sessions s " +
                "JOIN messages m ON s.session_id = m.session_id " +
                "WHERE m.content LIKE '%' || ? || '%' ESCAPE '\\' " +
                "ORDER BY m.created_at DESC, m.id DESC " +
                "LIMIT ?",
                escaped, SEARCH_SCAN_LIMIT
        );

        List<Map<String, Object>> sessions = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String sessionId = String.valueOf(row.get("session_id"));
            if (!seen.add(sessionId)) {
                continue;
            }
            String content = row.get("content") == null ? "" : String.valueOf(row.get("content"));
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("session_id", row.get("session_id"));
            session.put("title", row.get("title"));
            session.put("created_at", row.get("created_at"));
            session.put("matched_preview", buildPreview(content, keyword));
            sessions.add(session);
            if (sessions.size() >= SEARCH_LIMIT) {
                break;
            }
        }
        return sessions;
    }

    /** 截取命中关键词前后的 60 字符作为预览，大小写不敏感。 */
    private static String buildPreview(String content, String keyword) {
        String flat = content.replaceAll("\\s+", " ").trim();
        int index = flat.toLowerCase(Locale.ROOT).indexOf(keyword.toLowerCase(Locale.ROOT));
        int start = index < 0 ? 0 : Math.max(0, index - 20);
        int end = Math.min(flat.length(), start + 60);
        String preview = flat.substring(start, end);
        if (start > 0) {
            preview = "…" + preview;
        }
        if (end < flat.length()) {
            preview = preview + "…";
        }
        return preview;
    }

    public boolean sessionExists(String sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sessions WHERE session_id = ?",
                Integer.class, sessionId
        );
        return count != null && count > 0;
    }
}
