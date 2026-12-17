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
            if (!messageColumns.contains("search_results")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN search_results TEXT");
                log.info("Migrated messages table: added search_results");
            }
            if (!messageColumns.contains("attachments")) {
                jdbc.execute("ALTER TABLE messages ADD COLUMN attachments TEXT");
                log.info("Migrated messages table: added attachments");
            }

            List<String> sessionColumns = jdbc.query(
                    "PRAGMA table_info(sessions)",
                    (rs, rowNum) -> rs.getString("name"));
            if (!sessionColumns.contains("summary")) {
                jdbc.execute("ALTER TABLE sessions ADD COLUMN summary TEXT");
                log.info("Migrated sessions table: added summary");
            }
        };
    }
}
