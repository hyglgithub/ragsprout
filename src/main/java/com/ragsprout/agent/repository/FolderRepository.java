package com.ragsprout.agent.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

@Slf4j
@Repository
@RequiredArgsConstructor
public class FolderRepository {

    private final JdbcTemplate jdbc;

    public void insert(String folderId, String name, int sortOrder) {
        jdbc.update(
                "INSERT INTO knowledge_folders (folder_id, name, sort_order) VALUES (?, ?, ?)",
                folderId, name, sortOrder
        );
    }

    public List<Map<String, Object>> findAll() {
        return jdbc.queryForList(
                "SELECT folder_id, name, sort_order, created_at FROM knowledge_folders " +
                        "ORDER BY sort_order ASC, created_at ASC"
        );
    }

    public Map<String, Object> findById(String folderId) {
        List<Map<String, Object>> results = jdbc.queryForList(
                "SELECT folder_id, name, sort_order, created_at FROM knowledge_folders " +
                        "WHERE folder_id = ? LIMIT 1",
                folderId
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public boolean exists(String folderId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_folders WHERE folder_id = ?",
                Integer.class, folderId
        );
        return count != null && count > 0;
    }

    public void updateName(String folderId, String name) {
        jdbc.update("UPDATE knowledge_folders SET name = ? WHERE folder_id = ?", name, folderId);
    }

    public void updateSortOrder(String folderId, int sortOrder) {
        jdbc.update("UPDATE knowledge_folders SET sort_order = ? WHERE folder_id = ?", sortOrder, folderId);
    }

    public void delete(String folderId) {
        jdbc.update("DELETE FROM knowledge_folders WHERE folder_id = ?", folderId);
    }

    public Integer minSortOrder() {
        return jdbc.queryForObject(
                "SELECT MIN(sort_order) FROM knowledge_folders",
                Integer.class
        );
    }
}
