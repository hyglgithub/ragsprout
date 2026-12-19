package com.ragsprout.agent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

@Slf4j
@Configuration
public class SQLiteConfig {

    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) throws SQLException {
        // Enable foreign keys for SQLite
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON");
            log.info("SQLite foreign keys enabled");
        }
        return new JdbcTemplate(dataSource);
    }

    /** 服务启动时把上次进程遗留的 processing 任务标记为失败（可重试），返回受影响行数。 */
    public static int recoverInterruptedProcessing(JdbcTemplate jdbc) {
        return jdbc.update(
                "UPDATE documents SET process_status = 'failed', process_stage = 'interrupted', "
                        + "process_error = '服务重启，处理任务已中断，请重试' "
                        + "WHERE process_status = 'processing'");
    }

    /** 为已有数据库补齐知识库页面新增的列（CREATE TABLE IF NOT EXISTS 不会修改旧表）。 */
    @Bean
    public ApplicationRunner knowledgeSchemaMigration(JdbcTemplate jdbc) {
        return args -> {
            List<String> columns = jdbc.query(
                    "PRAGMA table_info(documents)",
                    (rs, rowNum) -> rs.getString("name"));
            if (!columns.contains("folder_id")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN folder_id TEXT");
                log.info("Migrated documents table: added folder_id");
            }
            if (!columns.contains("sort_order")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0");
                log.info("Migrated documents table: added sort_order");
            }
            if (!columns.contains("import_url")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN import_url TEXT");
                log.info("Migrated documents table: added import_url");
            }
            if (!columns.contains("import_time")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN import_time TEXT");
                log.info("Migrated documents table: added import_time");
            }
            if (!columns.contains("process_status")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_status TEXT");
                log.info("Migrated documents table: added process_status");
            }
            if (!columns.contains("process_stage")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_stage TEXT");
                log.info("Migrated documents table: added process_stage");
            }
            if (!columns.contains("process_progress")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_progress INTEGER");
                log.info("Migrated documents table: added process_progress");
            }
            if (!columns.contains("process_error")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_error TEXT");
                log.info("Migrated documents table: added process_error");
            }
            if (!columns.contains("process_started_at")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_started_at TEXT");
                log.info("Migrated documents table: added process_started_at");
            }
            if (!columns.contains("process_finished_at")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN process_finished_at TEXT");
                log.info("Migrated documents table: added process_finished_at");
            }
            if (!columns.contains("file_size")) {
                jdbc.execute("ALTER TABLE documents ADD COLUMN file_size INTEGER");
                log.info("Migrated documents table: added file_size");
            }
            // 进程重启后，上次仍在 processing 的任务不再有线程执行：标记失败并允许重试
            int interrupted = recoverInterruptedProcessing(jdbc);
            if (interrupted > 0) {
                log.warn("Marked {} interrupted processing document(s) as failed after restart", interrupted);
            }

            List<String> messageColumns = jdbc.query(
                    "PRAGMA table_info(messages)",
                    (rs, rowNum) -> rs.getString("name"));
            if (!messageColumns.contains("thinking")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN thinking TEXT");
                log.info("Migrated messages table: added thinking");
            }
            if (!messageColumns.contains("thinking_seconds")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN thinking_seconds INTEGER");
                log.info("Migrated messages table: added thinking_seconds");
            }
            if (!messageColumns.contains("thinking_duration_ms")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN thinking_duration_ms INTEGER");
                log.info("Migrated messages table: added thinking_duration_ms");
            }
            if (!messageColumns.contains("search_results")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN search_results TEXT");
                log.info("Migrated messages table: added search_results");
            }
            if (!messageColumns.contains("attachments")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN attachments TEXT");
                log.info("Migrated messages table: added attachments");
            }
            if (!messageColumns.contains("agent_steps")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN agent_steps TEXT");
                log.info("Migrated messages table: added agent_steps");
            }
            if (!messageColumns.contains("interrupted")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN interrupted INTEGER NOT NULL DEFAULT 0");
                log.info("Migrated messages table: added interrupted");
            }

            List<String> sessionColumns = jdbc.query(
                    "PRAGMA table_info(sessions)",
                    (rs, rowNum) -> rs.getString("name"));
            if (!sessionColumns.contains("summary")) {
                jdbc.execute("ALTER TABLE sessions ADD COLUMN summary TEXT");
                log.info("Migrated sessions table: added summary");
            }
            if (!sessionColumns.contains("pinned")) {
                jdbc.execute("ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0");
                log.info("Migrated sessions table: added pinned");
            }
            if (!sessionColumns.contains("pinned_at")) {
                jdbc.execute("ALTER TABLE sessions ADD COLUMN pinned_at TEXT");
                log.info("Migrated sessions table: added pinned_at");
            }
        };
    }
}
