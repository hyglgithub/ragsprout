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
public class DocumentRepository {

    private static final String COLUMNS =
            "doc_id, name, source, upload_time, chunk_count, file_hash, file_path, folder_id, sort_order";

    private final JdbcTemplate jdbc;

    public void save(String docId, String name, String source, int chunkCount,
                     String fileHash, String filePath, String folderId, int sortOrder) {
        jdbc.update(
                "INSERT INTO documents (doc_id, name, source, chunk_count, file_hash, file_path, folder_id, sort_order) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                docId, name, source, chunkCount, fileHash, filePath, folderId, sortOrder
        );
    }

    public List<Map<String, Object>> findAll() {
        return jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents ORDER BY sort_order ASC, upload_time DESC"
        );
    }

    public Map<String, Object> findById(String docId) {
        List<Map<String, Object>> results = jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents WHERE doc_id = ? LIMIT 1",
                docId
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public Map<String, Object> findByHash(String fileHash) {
        List<Map<String, Object>> results = jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents WHERE file_hash = ? LIMIT 1",
                fileHash
        );
        return results.isEmpty() ? null : results.get(0);
    }

    /** 某个作用域内的文档（folderId 为 null 表示根目录），按排序值升序 */
    public List<Map<String, Object>> listByFolderOrdered(String folderId) {
        if (folderId == null) {
            return jdbc.queryForList(
                    "SELECT " + COLUMNS + " FROM documents WHERE folder_id IS NULL " +
                            "ORDER BY sort_order ASC, upload_time DESC"
            );
        }
        return jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents WHERE folder_id = ? " +
                        "ORDER BY sort_order ASC, upload_time DESC",
                folderId
        );
    }

    public Integer minSortOrder(String folderId) {
        if (folderId == null) {
            return jdbc.queryForObject(
                    "SELECT MIN(sort_order) FROM documents WHERE folder_id IS NULL",
                    Integer.class
            );
        }
        return jdbc.queryForObject(
                "SELECT MIN(sort_order) FROM documents WHERE folder_id = ?",
                Integer.class, folderId
        );
    }

    public String findFilePath(String docId) {
        List<String> results = jdbc.queryForList(
                "SELECT file_path FROM documents WHERE doc_id = ? LIMIT 1",
                String.class, docId
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public void updateName(String docId, String name) {
        jdbc.update("UPDATE documents SET name = ? WHERE doc_id = ?", name, docId);
    }

    public void updateFolderAndSortOrder(String docId, String folderId, int sortOrder) {
        jdbc.update(
                "UPDATE documents SET folder_id = ?, sort_order = ? WHERE doc_id = ?",
                folderId, sortOrder, docId
        );
    }

    /** 标题模糊搜索，命中按上传时间倒序 */
    public List<Map<String, Object>> searchByName(String escapedQuery) {
        return jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents " +
                        "WHERE name LIKE ? ESCAPE '\\' ORDER BY upload_time DESC LIMIT 50",
                "%" + escapedQuery + "%"
        );
    }

    public void incrementChunkCount(String docId) {
        jdbc.update(
                "UPDATE documents SET chunk_count = chunk_count + 1 WHERE doc_id = ?",
                docId
        );
    }

    public void decrementChunkCount(String docId) {
        jdbc.update(
                "UPDATE documents SET chunk_count = MAX(chunk_count - 1, 0) WHERE doc_id = ?",
                docId
        );
    }

    public void updateChunkCount(String docId, int chunkCount) {
        jdbc.update(
                "UPDATE documents SET chunk_count = ? WHERE doc_id = ?",
                chunkCount, docId
        );
    }

    public String findNameByDocId(String docId) {
        List<String> results = jdbc.queryForList(
                "SELECT name FROM documents WHERE doc_id = ? LIMIT 1",
                String.class, docId
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public void delete(String docId) {
        jdbc.update("DELETE FROM documents WHERE doc_id = ?", docId);
    }

    public boolean exists(String docId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM documents WHERE doc_id = ?",
                Integer.class, docId
        );
        return count != null && count > 0;
    }
}
