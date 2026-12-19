package com.ragsprout.agent.repository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SessionRepositoryTest {

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;
    private SessionRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new SingleConnectionDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite::memory:");
        dataSource.setSuppressClose(true);
        jdbc = new JdbcTemplate(dataSource);

        String schema = new String(new ClassPathResource("schema.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        for (String statement : schema.split(";")) {
            if (!statement.isBlank()) {
                jdbc.execute(statement);
            }
        }
        // 模拟连接池中未开启外键约束的连接，验证删除逻辑不依赖 PRAGMA
        jdbc.execute("PRAGMA foreign_keys = OFF");
        repository = new SessionRepository(jdbc);
    }

    @AfterEach
    void tearDown() {
        dataSource.destroy();
    }

    private void addTurn(String sessionId, String title, String userMessage, String assistantReply) {
        repository.updateSessionOnMessage(sessionId, title, 2);
        repository.saveMessage(sessionId, "user", userMessage, null);
        repository.saveMessage(sessionId, "assistant", assistantReply, null);
    }

    @Test
    void deleteSessionRemovesMessagesEvenWithoutForeignKeyEnforcement() {
        addTurn("s1", "title", "hello", "world");
        assertFalse(repository.findMessagesBySessionId("s1").isEmpty());

        repository.deleteSession("s1");

        assertTrue(repository.findMessagesBySessionId("s1").isEmpty());
        assertFalse(repository.sessionExists("s1"));
    }

    @Test
    void searchTreatsPercentWildcardLiterally() {
        addTurn("s1", "s1", "进度 100% 完成", "reply");
        addTurn("s2", "s2", "进度 1000 完成", "reply");

        List<Map<String, Object>> results = repository.searchByKeyword("100%");

        assertEquals(1, results.size());
        assertEquals("s1", results.get(0).get("session_id"));
    }

    @Test
    void searchTreatsUnderscoreWildcardLiterally() {
        addTurn("s1", "s1", "file a_b.txt 说明", "reply");
        addTurn("s2", "s2", "file axb.txt 说明", "reply");

        List<Map<String, Object>> results = repository.searchByKeyword("a_b");

        assertEquals(1, results.size());
        assertEquals("s1", results.get(0).get("session_id"));
    }

    @Test
    void searchMatchesLiteralBackslash() {
        addTurn("s1", "s1", "路径 C:\\Users\\notes", "reply");
        addTurn("s2", "s2", "路径 C:/Users/notes", "reply");

        List<Map<String, Object>> results = repository.searchByKeyword("C:\\Users");

        assertEquals(1, results.size());
        assertEquals("s1", results.get(0).get("session_id"));
    }

    @Test
    void searchReturnsEachSessionOnceWithPreviewAroundMatch() {
        addTurn("s1", "标题一", "第一次提到 RAG 流程", "assistant");
        addTurn("s2", "标题二", "其他会话提到 RAG", "assistant");
        addTurn("s1", "标题一", "第二次提到 RAG 流程", "assistant");

        List<Map<String, Object>> results = repository.searchByKeyword("RAG");

        assertEquals(2, results.size());
        assertEquals("s1", results.get(0).get("session_id"));
        assertEquals("s2", results.get(1).get("session_id"));
        assertTrue(String.valueOf(results.get(0).get("matched_preview")).contains("RAG"));
    }

    @Test
    void searchIsCaseInsensitiveAndPreviewShowsContext() {
        addTurn("s1", "标题", "prefix words here and the rag pipeline details follow", "reply");

        List<Map<String, Object>> results = repository.searchByKeyword("RAG");

        assertEquals(1, results.size());
        assertTrue(String.valueOf(results.get(0).get("matched_preview")).toLowerCase().contains("rag"));
    }

    @Test
    void saveMessageStoresAttachmentsAndDeleteLastTurnReplacesLatestTurn() {
        addTurn("s1", "t", "q1", "a1");
        List<Map<String, Object>> attachments = List.of(Map.of(
                "id", "f1", "serverId", "doc1", "name", "notes.md",
                "size", 12, "isImage", false, "mimeType", "text/markdown"));
        repository.saveMessage("s1", "user", "q2", null, null, null, null, attachments);
        repository.saveMessage("s1", "assistant", "a2", null);

        List<Map<String, Object>> rows = repository.findMessagesBySessionId("s1");
        assertEquals(4, rows.size());
        assertNotNull(rows.get(2).get("attachments"));
        List<?> parsed = new com.google.gson.Gson().fromJson(
                String.valueOf(rows.get(2).get("attachments")), List.class);
        assertEquals("notes.md", ((Map<?, ?>) parsed.get(0)).get("name"));

        assertTrue(repository.deleteLastTurn("s1"));
        rows = repository.findMessagesBySessionId("s1");
        assertEquals(2, rows.size());
        assertEquals("q1", rows.get(0).get("content"));
        assertEquals("a1", rows.get(1).get("content"));
        assertFalse(repository.deleteLastTurn("missing-session"));
    }

    @Test
    void saveMessageStoresAgentStepsJson() {
        repository.updateSessionOnMessage("s1", "t", 2);
        repository.saveMessage("s1", "user", "q", null);
        List<Map<String, Object>> steps = List.of(Map.of(
                "stepIndex", 0, "tool", "search_knowledge", "status", "success", "summary", "命中 1 条切片"));
        repository.saveMessage("s1", "assistant", "a[1]", List.of(), "思考", 2,
                null, null, steps);

        List<Map<String, Object>> rows = repository.findMessagesBySessionId("s1");
        assertEquals(2, rows.size());
        assertNull(rows.get(0).get("agent_steps"));
        String agentStepsJson = String.valueOf(rows.get(1).get("agent_steps"));
        List<?> parsed = new com.google.gson.Gson().fromJson(agentStepsJson, List.class);
        assertEquals(1, parsed.size());
        assertEquals("search_knowledge", ((Map<?, ?>) parsed.get(0)).get("tool"));
        assertEquals("success", ((Map<?, ?>) parsed.get(0)).get("status"));
    }

    @Test
    void markLastAssistantInterruptedSetsFlagOnLatestAssistantOnly() {
        addTurn("s1", "title", "q1", "a1");
        repository.markLastAssistantInterrupted("s1");

        List<Map<String, Object>> rows = repository.findMessagesBySessionId("s1");
        assertEquals(2, rows.size());
        assertEquals("user", rows.get(0).get("role"));
        Object userFlag = rows.get(0).get("interrupted");
        assertTrue(userFlag == null || Integer.valueOf(0).equals(userFlag));
        assertEquals(1, ((Number) rows.get(1).get("interrupted")).intValue());
    }

}
