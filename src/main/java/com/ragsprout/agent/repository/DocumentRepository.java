package com.ragsprout.agent.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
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
        jdbc.update("DELETE FROM chunk_order WHERE doc_id = ?", docId);
        jdbc.update("DELETE FROM documents WHERE doc_id = ?", docId);
    }

    /** 按显示顺序返回文档的 Milvus 切片主键列表（未记录过顺序的旧文档返回空列表） */
    public List<Long> findChunkOrder(String docId) {
        return jdbc.queryForList(
                "SELECT milvus_id FROM chunk_order WHERE doc_id = ? ORDER BY position ASC",
                Long.class, docId
        );
    }

    public void deleteChunkOrder(String docId) {
        jdbc.update("DELETE FROM chunk_order WHERE doc_id = ?", docId);
    }

    /** 整体替换某个文档的切片顺序 */
    public void saveChunkOrder(String docId, List<Long> milvusIds) {
        jdbc.update("DELETE FROM chunk_order WHERE doc_id = ?", docId);
        for (int i = 0; i < milvusIds.size(); i++) {
            jdbc.update(
                    "INSERT OR REPLACE INTO chunk_order (doc_id, milvus_id, position) VALUES (?, ?, ?)",
                    docId, milvusIds.get(i), i
            );
        }
    }

    /** 编辑切片后主键变化：在原位置替换为新主键；若未记录顺序则不做任何事 */
    public void replaceChunkInOrder(String docId, long oldId, long newId) {
        List<Long> order = new ArrayList<>(findChunkOrder(docId));
        if (order.isEmpty()) {
            return;
        }
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i) == oldId) {
                order.set(i, newId);
                saveChunkOrder(docId, order);
                return;
            }
        }
    }

    public void removeChunkFromOrder(String docId, long milvusId) {
        List<Long> order = new ArrayList<>(findChunkOrder(docId));
        if (order.removeIf(id -> id == milvusId)) {
            saveChunkOrder(docId, order);
        }
    }

    /** 追加尚未记录的新切片主键（保持已有顺序不变） */
    public void appendChunksToOrder(String docId, List<Long> newIds) {
        List<Long> order = new ArrayList<>(findChunkOrder(docId));
        boolean changed = false;
        for (Long id : newIds) {
            if (id != null && !order.contains(id)) {
                order.add(id);
                changed = true;
            }
        }
        if (changed || findChunkOrder(docId).isEmpty() && !order.isEmpty()) {
            saveChunkOrder(docId, order);
        }
    }

    public boolean exists(String docId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM documents WHERE doc_id = ?",
                Integer.class, docId
        );
        return count != null && count > 0;
    }
}
