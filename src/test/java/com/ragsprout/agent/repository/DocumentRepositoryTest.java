package com.ragsprout.agent.repository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentRepositoryTest {

    private SingleConnectionDataSource dataSource;
    private DocumentRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new SingleConnectionDataSource();
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setUrl("jdbc:sqlite::memory:");
        dataSource.setSuppressClose(true);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String schema = new String(new ClassPathResource("schema.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        for (String statement : schema.split(";")) {
            if (!statement.isBlank()) {
                jdbc.execute(statement);
            }
        }
        repository = new DocumentRepository(jdbc);
    }

    @AfterEach
    void tearDown() {
        dataSource.destroy();
    }

    @Test
    void updateChunkCountReplacesPreviousValue() {
        repository.save("doc-1", "notes.md", "用户上传", 5, "hash", "path", null, 0);

        repository.updateChunkCount("doc-1", 12);

        Map<String, Object> row = repository.findById("doc-1");
        assertEquals(12, ((Number) row.get("chunk_count")).intValue());
        assertEquals("notes.md", row.get("name"));
    }

    @Test
    void chunkOrderIsSavedAndReadBackInOrder() {
        repository.saveChunkOrder("doc-1", java.util.List.of(30L, 10L, 20L));

        assertEquals(java.util.List.of(30L, 10L, 20L), repository.findChunkOrder("doc-1"));
    }

    @Test
    void replaceChunkInOrderKeepsPosition() {
        repository.saveChunkOrder("doc-1", java.util.List.of(30L, 10L, 20L));

        repository.replaceChunkInOrder("doc-1", 10L, 99L);

        assertEquals(java.util.List.of(30L, 99L, 20L), repository.findChunkOrder("doc-1"));
    }

    @Test
    void removeChunkFromOrderDeletesOnlyThatEntry() {
        repository.saveChunkOrder("doc-1", java.util.List.of(30L, 10L, 20L));

        repository.removeChunkFromOrder("doc-1", 10L);

        assertEquals(java.util.List.of(30L, 20L), repository.findChunkOrder("doc-1"));
    }

    @Test
    void appendChunksToOrderAddsOnlyNewIds() {
        repository.saveChunkOrder("doc-1", java.util.List.of(30L, 10L));

        repository.appendChunksToOrder("doc-1", java.util.List.of(10L, 40L, 50L));

        assertEquals(java.util.List.of(30L, 10L, 40L, 50L), repository.findChunkOrder("doc-1"));
    }

    @Test
    void deleteDocumentClearsChunkOrder() {
        repository.save("doc-1", "notes.md", "用户上传", 2, "hash", "path", null, 0);
        repository.saveChunkOrder("doc-1", java.util.List.of(1L, 2L));

        repository.delete("doc-1");

        assertEquals(java.util.List.of(), repository.findChunkOrder("doc-1"));
    }
}
