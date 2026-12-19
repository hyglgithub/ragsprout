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
            "doc_id, name, source, upload_time, chunk_count, file_hash, file_path, folder_id, sort_order, "
                    + "import_url, import_time, process_status, process_stage, process_progress, process_error, "
                    + "process_started_at, process_finished_at, file_size";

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

    public Map<String, Object> findByImportUrl(String importUrl) {
        List<Map<String, Object>> results = jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM documents WHERE import_url = ? LIMIT 1",
                importUrl
        );
        return results.isEmpty() ? null : results.get(0);
    }

    public void updateImportInfo(String docId, String importUrl, String importTime) {
        jdbc.update("UPDATE documents SET import_url = ?, import_time = ? WHERE doc_id = ?",
                importUrl, importTime, docId);
    }

    // ---------- async processing state ----------

    public void updateFileSize(String docId, long fileSize) {
        jdbc.update("UPDATE documents SET file_size = ? WHERE doc_id = ?", fileSize, docId);
    }

    public void setProcessState(String docId, String status, String stage, Integer progress, String error) {
        jdbc.update("UPDATE documents SET process_status = ?, process_stage = ?, process_progress = ?, "
                + "process_error = ? WHERE doc_id = ?", status, stage, progress, error, docId);
    }

    /** 仅当文档仍在 processing 状态时更新阶段/进度，避免覆盖超时任务已写入的失败状态 */
    public int updateProcessProgress(String docId, String stage, int progress) {
        return jdbc.update("UPDATE documents SET process_stage = ?, process_progress = ? "
                + "WHERE doc_id = ? AND process_status = 'processing'", stage, progress, docId);
    }

    public void markProcessStarted(String docId, String startedAt) {
        jdbc.update("UPDATE documents SET process_started_at = ?, process_finished_at = NULL WHERE doc_id = ?",
                startedAt, docId);
    }

    public void markProcessFinished(String docId, String finishedAt) {
        jdbc.update("UPDATE documents SET process_finished_at = ? WHERE doc_id = ?", finishedAt, docId);
    }

    /** 仅当仍处于 processing 时标记为 indexed（原子条件更新，防止超时回收后的迟到结果覆盖状态） */
    public int markIndexedIfProcessing(String docId) {
        return jdbc.update("UPDATE documents SET process_status = 'indexed', process_stage = 'done', "
                + "process_progress = 100, process_error = NULL WHERE doc_id = ? AND process_status = 'processing'",
                docId);
    }

    public List<Map<String, Object>> listProcessingDocuments() {
        return jdbc.queryForList(
                "SELECT doc_id, process_started_at, process_progress FROM documents WHERE process_status = 'processing'");
    }

    public String findProcessStatus(String docId) {
        List<String> rows = jdbc.query("SELECT process_status FROM documents WHERE doc_id = ? LIMIT 1",
                (rs, rowNum) -> rs.getString(1), docId);
        return rows.isEmpty() ? null : rows.get(0);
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

    /** 某个文件夹下的文档 ID（按显示顺序） */
    public List<String> findDocIdsByFolder(String folderId) {
        return jdbc.queryForList(
                "SELECT doc_id FROM documents WHERE folder_id = ? ORDER BY sort_order ASC, upload_time DESC",
                String.class, folderId
        );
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
