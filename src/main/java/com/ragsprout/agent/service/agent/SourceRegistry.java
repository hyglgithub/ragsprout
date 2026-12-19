package com.ragsprout.agent.service.agent;

import com.ragsprout.agent.model.Chunk;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单次 agent 请求的全局知识库来源注册表：
 * 所有步骤中 search_knowledge 命中的切片按文档/切片去重累积，文档按首次出现顺序编号 [1]、[2]…。
 * 线程安全（同轮多个工具可能并行执行）。
 */
public class SourceRegistry {

    private final Map<String, DocumentEntry> documents = new LinkedHashMap<>();
    private final Set<String> seenChunks = new LinkedHashSet<>();

    /**
     * 登记一个命中切片，返回该切片所属文档的引用编号（从 1 开始）。
     */
    public synchronized int register(String docId, String docName, String sourceUrl,
                                     String chunkId, String content, double score) {
        String docKey = firstNonBlank(docId, sourceUrl, docName, chunkId);
        DocumentEntry doc = documents.get(docKey);
        if (doc == null) {
            doc = new DocumentEntry(docKey, docId, docName, sourceUrl);
            documents.put(docKey, doc);
        } else {
            if (docName != null && !docName.isBlank()
                    && (doc.name == null || doc.name.isBlank()
                    || "未知文档".equals(doc.name) || "unknown".equals(doc.name))) {
                doc.name = docName;
            }
            if ((doc.sourceUrl == null || doc.sourceUrl.isBlank())
                    && sourceUrl != null && !sourceUrl.isBlank()) {
                doc.sourceUrl = sourceUrl;
            }
        }
        if (chunkId == null || chunkId.isBlank() || seenChunks.add(docKey + "|" + chunkId)) {
            doc.chunks.add(new ChunkEntry(
                    chunkId == null ? "" : chunkId,
                    content == null ? "" : content,
                    score,
                    docId,
                    docName,
                    sourceUrl));
        }
        return indexOf(docKey);
    }

    private int indexOf(String docKey) {
        int index = 1;
        for (String key : documents.keySet()) {
            if (key.equals(docKey)) {
                return index;
            }
            index++;
        }
        return index;
    }

    public synchronized List<Chunk> toChunks() {
        List<Chunk> chunks = new ArrayList<>();
        for (DocumentEntry doc : documents.values()) {
            String sourceUrl = normalizedSourceUrl(doc.docId, doc.sourceUrl);
            for (ChunkEntry entry : doc.chunks) {
                Map<String, String> metadata = new LinkedHashMap<>();
                metadata.put("doc_id", entry.docId == null ? "" : entry.docId);
                metadata.put("source", doc.name == null ? "" : doc.name);
                metadata.put("source_url", sourceUrl);
                chunks.add(new Chunk(
                        entry.chunkId,
                        entry.content,
                        doc.name == null || doc.name.isBlank() ? "unknown" : doc.name,
                        sourceUrl,
                        LocalDate.now().toString(),
                        metadata));
            }
        }
        return chunks;
    }

    /**
     * 统一文档来源 URL：旧文档可能缺少 source_url，回退到规范的知识库切片地址，
     * 使 PromptService/CitationService 以 sourceUrl 分组时与注册表的 docId 编号一一对应。
     */
    private static String normalizedSourceUrl(String docId, String sourceUrl) {
        if (sourceUrl != null && !sourceUrl.isBlank()) {
            return sourceUrl;
        }
        if (docId != null && !docId.isBlank()) {
            return "/knowledge/" + docId + "/chunks";
        }
        return "";
    }

    public synchronized int documentCount() {
        return documents.size();
    }

    public synchronized boolean isEmpty() {
        return documents.isEmpty();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "unknown";
    }

    private static final class DocumentEntry {
        private final String key;
        private final String docId;
        private String name;
        private String sourceUrl;
        private final List<ChunkEntry> chunks = new ArrayList<>();

        private DocumentEntry(String key, String docId, String name, String sourceUrl) {
            this.key = key;
            this.docId = docId;
            this.name = name;
            this.sourceUrl = sourceUrl;
        }
    }

    private static final class ChunkEntry {
        private final String chunkId;
        private final String content;
        private final double score;
        private final String docId;
        private final String docName;
        private final String sourceUrl;

        private ChunkEntry(String chunkId, String content, double score,
                           String docId, String docName, String sourceUrl) {
            this.chunkId = chunkId;
            this.content = content;
            this.score = score;
            this.docId = docId;
            this.docName = docName;
            this.sourceUrl = sourceUrl;
        }
    }
}
