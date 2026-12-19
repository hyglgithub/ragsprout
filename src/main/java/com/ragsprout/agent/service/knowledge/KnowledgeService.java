package com.ragsprout.agent.service.knowledge;

import com.ragsprout.agent.common.util.TextUtil;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.FolderRepository;
import com.ragsprout.agent.service.document.FileStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 知识库目录树：一级文件夹 + 文档、排序、重命名、移动与复制。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeService {

    public static final int SORT_STEP = 1000;
    private static final int MAX_FOLDER_NAME = 100;
    private static final int MAX_DOC_NAME = 255;

    private final FolderRepository folderRepository;
    private final DocumentRepository documentRepository;
    private final MilvusVectorClient milvusClient;
    private final FileStorageService fileStorageService;

    // ---------- 目录树 ----------

    public Map<String, Object> tree() {
        List<Map<String, Object>> folders = new ArrayList<>();
        for (Map<String, Object> folder : folderRepository.findAll()) {
            String folderId = (String) folder.get("folder_id");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", folderId);
            item.put("name", folder.get("name"));
            item.put("sortOrder", toInt(folder.get("sort_order")));
            item.put("documents", documentRepository.listByFolderOrdered(folderId).stream()
                    .map(this::toDocInfo).collect(Collectors.toList()));
            folders.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("folders", folders);
        result.put("rootDocuments", documentRepository.listByFolderOrdered(null).stream()
                .map(this::toDocInfo).collect(Collectors.toList()));
        return result;
    }

    public List<Map<String, Object>> listFolders() {
        List<Map<String, Object>> folders = new ArrayList<>();
        for (Map<String, Object> folder : folderRepository.findAll()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", folder.get("folder_id"));
            item.put("name", folder.get("name"));
            item.put("sortOrder", toInt(folder.get("sort_order")));
            folders.add(item);
        }
        return folders;
    }

    public Map<String, Object> toDocInfo(Map<String, Object> row) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", row.get("doc_id"));
        doc.put("name", row.get("name"));
        doc.put("source", row.get("source") != null ? row.get("source") : "");
        doc.put("uploadTime", row.get("upload_time"));
        doc.put("chunkCount", toInt(row.get("chunk_count")));
        doc.put("folderId", row.get("folder_id"));
        doc.put("sortOrder", toInt(row.get("sort_order")));
        if (row.get("import_url") != null) {
            doc.put("importUrl", row.get("import_url"));
        }
        if (row.get("import_time") != null) {
            doc.put("importedAt", row.get("import_time"));
        }
        Object rawStatus = row.get("process_status");
        String status;
        if (rawStatus != null && !String.valueOf(rawStatus).isBlank()) {
            status = String.valueOf(rawStatus);
        } else {
            status = toInt(row.get("chunk_count")) > 0 ? "indexed" : "unindexed";
        }
        doc.put("status", status);
        if (row.get("process_stage") != null) {
            doc.put("stage", row.get("process_stage"));
        }
        if (row.get("process_progress") != null) {
            doc.put("progress", toInt(row.get("process_progress")));
        }
        if (row.get("process_error") != null && !String.valueOf(row.get("process_error")).isBlank()) {
            doc.put("error", row.get("process_error"));
        }
        if (row.get("file_size") != null) {
            doc.put("fileSize", row.get("file_size") instanceof Number n ? n.longValue() : row.get("file_size"));
        }
        return doc;
    }

    /** 新文档 / 新文件夹放到同级最前 */
    public int nextTopSortOrder(String folderId) {
        Integer min = documentRepository.minSortOrder(folderId);
        return min == null ? 0 : min - SORT_STEP;
    }

    // ---------- 文件夹 ----------

    public void requireFolder(String folderId) {
        if (!folderRepository.exists(folderId)) {
            throw new RagException("FOLDER_NOT_FOUND", "文件夹不存在：" + folderId);
        }
    }

    public Map<String, Object> requireDocument(String docId) {
        Map<String, Object> row = documentRepository.findById(docId);
        if (row == null) {
            throw new RagException("DOCUMENT_NOT_FOUND", "文档不存在：" + docId);
        }
        return row;
    }

    @Transactional
    public Map<String, Object> createFolder(String rawName) {
        String name = validateName(rawName, MAX_FOLDER_NAME, "文件夹名称");
        Integer min = folderRepository.minSortOrder();
        int sortOrder = min == null ? 0 : min - SORT_STEP;
        String folderId = UUID.randomUUID().toString();
        folderRepository.insert(folderId, name, sortOrder);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", folderId);
        result.put("name", name);
        result.put("sortOrder", sortOrder);
        return result;
    }

    @Transactional
    public Map<String, Object> updateFolder(String folderId, String rawName, Integer position) {
        requireFolder(folderId);
        if (rawName != null) {
            folderRepository.updateName(folderId, validateName(rawName, MAX_FOLDER_NAME, "文件夹名称"));
        }
        if (position != null) {
            List<String> ids = folderRepository.findAll().stream()
                    .map(row -> (String) row.get("folder_id"))
                    .collect(Collectors.toCollection(ArrayList::new));
            ids.remove(folderId);
            int pos = clamp(position, 0, ids.size());
            ids.add(pos, folderId);
            for (int i = 0; i < ids.size(); i++) {
                folderRepository.updateSortOrder(ids.get(i), (i + 1) * SORT_STEP);
            }
        }
        Map<String, Object> row = folderRepository.findById(folderId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.get("folder_id"));
        result.put("name", row.get("name"));
        result.put("sortOrder", toInt(row.get("sort_order")));
        return result;
    }

    @Transactional
    public Map<String, Object> deleteFolder(String folderId) {
        requireFolder(folderId);
        List<Map<String, Object>> docs = documentRepository.listByFolderOrdered(folderId);
        int deletedDocuments = 0;
        List<String> failedDocuments = new ArrayList<>();
        for (Map<String, Object> doc : docs) {
            String docId = (String) doc.get("doc_id");
            boolean milvusDeleted = deleteChunksQuietly(docId);
            try {
                String filePath = documentRepository.findFilePath(docId);
                if (filePath != null && !filePath.isEmpty()) {
                    fileStorageService.delete(filePath);
                }
            } catch (Exception e) {
                log.warn("Failed to delete stored file of document {}: {}", docId, e.getMessage());
            }
            documentRepository.delete(docId);
            deletedDocuments++;
            if (!milvusDeleted) {
                failedDocuments.add(docId);
            }
        }
        folderRepository.delete(folderId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", failedDocuments.isEmpty() ? "ok" : "partial");
        result.put("deletedDocuments", deletedDocuments);
        result.put("failedDocuments", failedDocuments);
        return result;
    }

    // ---------- 文档 ----------

    /** 批量移动文档到指定文件夹末尾（保持传入顺序） */
    @Transactional
    public Map<String, Object> batchMoveDocuments(List<String> docIds, String folderId) {
        if (folderId != null) {
            requireFolder(folderId);
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(docIds == null ? List.of() : docIds));
        List<String> ordered = documentRepository.listByFolderOrdered(folderId).stream()
                .map(row -> (String) row.get("doc_id"))
                .collect(Collectors.toCollection(ArrayList::new));
        ordered.removeAll(unique);
        for (String docId : unique) {
            requireDocument(docId);
            ordered.add(docId);
        }
        for (int i = 0; i < ordered.size(); i++) {
            documentRepository.updateFolderAndSortOrder(ordered.get(i), folderId, (i + 1) * SORT_STEP);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("moved", unique.size());
        result.put("folderId", folderId);
        result.put("ids", unique);
        return result;
    }

    /** 批量删除文档：文件、Milvus 切片、chunk_order 与 SQLite 记录一并清理 */
    public Map<String, Object> batchDeleteDocuments(List<String> docIds) {
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(docIds == null ? List.of() : docIds));
        int deleted = 0;
        List<String> failed = new ArrayList<>();
        for (String docId : unique) {
            if (!documentRepository.exists(docId)) {
                failed.add(docId);
                continue;
            }
            try {
                if (!deleteChunksQuietly(docId)) {
                    failed.add(docId);
                }
                String filePath = documentRepository.findFilePath(docId);
                if (filePath != null && !filePath.isEmpty()) {
                    fileStorageService.delete(filePath);
                }
                documentRepository.delete(docId);
                deleted++;
            } catch (Exception e) {
                log.warn("Failed to delete document {}: {}", docId, e.getMessage());
                failed.add(docId);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", deleted);
        result.put("failedDocuments", failed);
        result.put("status", failed.isEmpty() ? "ok" : (deleted > 0 ? "partial" : "failed"));
        return result;
    }

    @Transactional
    public Map<String, Object> renameDocument(String docId, String rawName) {
        requireDocument(docId);
        String name = validateName(rawName, MAX_DOC_NAME, "文件名");
        documentRepository.updateName(docId, name);
        return toDocInfo(documentRepository.findById(docId));
    }

    @Transactional
    public Map<String, Object> moveDocument(String docId, String folderId, int position) {
        requireDocument(docId);
        if (folderId != null) {
            requireFolder(folderId);
        }
        List<String> ids = documentRepository.listByFolderOrdered(folderId).stream()
                .map(row -> (String) row.get("doc_id"))
                .collect(Collectors.toCollection(ArrayList::new));
        ids.remove(docId);
        ids.add(clamp(position, 0, ids.size()), docId);
        for (int i = 0; i < ids.size(); i++) {
            documentRepository.updateFolderAndSortOrder(ids.get(i), folderId, (i + 1) * SORT_STEP);
        }
        return toDocInfo(documentRepository.findById(docId));
    }

    @Transactional
    public Map<String, Object> copyDocument(String docId, String folderId, Integer position) {
        Map<String, Object> doc = requireDocument(docId);
        if (folderId != null) {
            requireFolder(folderId);
        }
        String filePath = (String) doc.get("file_path");
        if (filePath == null || filePath.isEmpty()) {
            throw new RagException("FILE_NOT_FOUND", "原文档缺少原始文件，无法复制");
        }
        byte[] content;
        try {
            content = fileStorageService.readBytes(filePath);
        } catch (RagException e) {
            throw new RagException("FILE_NOT_FOUND", "原文档文件不存在或无法读取，无法复制");
        }

        String newDocId = UUID.randomUUID().toString();
        String copyName = buildCopyName((String) doc.get("name"), folderId);
        String newFilePath = fileStorageService.store(newDocId, copyName, content);

        // 副本只复制文件与记录，不解析、不切块、不向量化
        documentRepository.save(
                newDocId, copyName,
                doc.get("source") == null ? "" : (String) doc.get("source"),
                0, "", newFilePath, folderId, 0
        );

        List<String> ids = documentRepository.listByFolderOrdered(folderId).stream()
                .map(row -> (String) row.get("doc_id"))
                .collect(Collectors.toCollection(ArrayList::new));
        ids.remove(newDocId);
        int pos = position == null ? 0 : clamp(position, 0, ids.size());
        ids.add(pos, newDocId);
        for (int i = 0; i < ids.size(); i++) {
            documentRepository.updateFolderAndSortOrder(ids.get(i), folderId, (i + 1) * SORT_STEP);
        }
        return toDocInfo(documentRepository.findById(newDocId));
    }

    String buildCopyName(String original, String folderId) {
        String base = original == null || original.isBlank() ? "未命名文档" : original;
        String ext = "";
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            ext = base.substring(dot);
            base = base.substring(0, dot);
        }
        Set<String> existing = documentRepository.listByFolderOrdered(folderId).stream()
                .map(row -> (String) row.get("name"))
                .collect(Collectors.toSet());
        String candidate = copyCandidate(base, " (副本)", ext);
        int index = 2;
        while (existing.contains(candidate)) {
            candidate = copyCandidate(base, " (副本" + index + ")", ext);
            index++;
        }
        return candidate;
    }

    /** 副本名也需满足 Milvus source 的 250 字节上限：按 UTF-8 字节裁剪原文件名主体 */
    private static String copyCandidate(String base, String suffix, String ext) {
        int extBytes = ext.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int suffixBytes = suffix.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int budget = Math.max(0, 250 - extBytes - suffixBytes);
        return TextUtil.truncateUtf8(base, budget) + suffix + ext;
    }

    private boolean deleteChunksQuietly(String docId) {
        try {
            milvusClient.deleteByDocId(docId);
            return true;
        } catch (Exception e) {
            log.error("Failed to delete Milvus chunks for document {}: {}", docId, e.getMessage());
            return false;
        }
    }

    private String validateName(String rawName, int maxLength, String label) {
        if (rawName == null || rawName.trim().isEmpty()) {
            throw new RagException("INVALID_NAME", label + "不能为空");
        }
        String name = rawName.trim();
        if (name.length() > maxLength) {
            throw new RagException("INVALID_NAME", label + "不能超过 " + maxLength + " 个字符");
        }
        // 名称会写入 Milvus source 字段（VarChar(256) 按 UTF-8 字节计），限制在 250 字节内
        if (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 250) {
            throw new RagException("INVALID_NAME", label + "过长（不能超过 250 字节）");
        }
        return name;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static int toInt(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }
}
