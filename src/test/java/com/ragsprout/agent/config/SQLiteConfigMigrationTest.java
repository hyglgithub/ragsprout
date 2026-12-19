package com.ragsprout.agent.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SQLiteConfigMigrationTest {

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dataSource = new SingleConnectionDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite::memory:");
        dataSource.setSuppressClose(true);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE documents (doc_id TEXT PRIMARY KEY, name TEXT, source TEXT, upload_time TEXT, chunk_count INTEGER, file_hash TEXT, file_path TEXT)");
        jdbc.execute("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, title TEXT, created_at TEXT, last_active_at TEXT, message_count INTEGER)");
        jdbc.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT, role TEXT, content TEXT, citations TEXT, created_at TEXT)");
    }

    @AfterEach
    void tearDown() {
        dataSource.destroy();
    }

    @Test
    void migrationAddsAgentStepsColumnIdempotently() throws Exception {
        SQLiteConfig config = new SQLiteConfig();
        config.knowledgeSchemaMigration(jdbc).run(null);

        List<String> columns = jdbc.query("PRAGMA table_info(messages)",
                (rs, rowNum) -> rs.getString("name"));
        assertTrue(columns.contains("agent_steps"));
        assertTrue(columns.contains("search_results"));
        assertTrue(columns.contains("attachments"));
        assertTrue(columns.contains("interrupted"));

        // 再执行一次迁移不应报错
        config.knowledgeSchemaMigration(jdbc).run(null);
        List<String> again = jdbc.query("PRAGMA table_info(messages)",
                (rs, rowNum) -> rs.getString("name"));
        assertEquals(1, again.stream().filter("agent_steps"::equals).count());
    }
}
