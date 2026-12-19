package com.ragsprout.agent.service.knowledge;

import com.ragsprout.agent.domain.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.retrieval.MilvusService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 知识库搜索：文件名（SQLite LIKE）+ 正文（Milvus BM25），标题命中优先。
 */
@Slf4j
@Service
public class KnowledgeSearchService {

    private static final int BM25_TOP_K = 20;
    private static final int DENSE_TOP_K = 50;
    private static final int SNIPPET_LENGTH = 80;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final long SEARCH_TIMEOUT_MS = 8000;

    private final DocumentRepository documentRepository;
    private final MilvusService milvusService;
    private final EmbeddingService embeddingService;

    @Autowired
    public KnowledgeSearchService(DocumentRepository documentRepository, MilvusService milvusService,
                                  EmbeddingService embeddingService) {
        this.documentRepository = documentRepository;
        this.milvusService = milvusService;
        this.embeddingService = embeddingService;
    }

    /** 兼容不依赖向量服务的单元测试 */
    public KnowledgeSearchService(DocumentRepository documentRepository, MilvusService milvusService) {
        this(documentRepository, milvusService, null);
    }

    /** Milvus 客户端在不可用时会长时间重试，这里用独立守护线程 + 超时保证搜索接口及时降级 */
    private final ExecutorService searchExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "knowledge-search");
        thread.setDaemon(true);
        return thread;
    });

    public Map<String, Object> search(String query, int limit) {
        String q = query == null ? "" : query.trim();
        List<Map<String, Object>> results = new ArrayList<>();
        Map<String, Object> response = new LinkedHashMap<>();
        if (q.isEmpty()) {
            response.put("results", results);
            response.put("total", 0);
            return response;
        }

        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();

        // 标题命中在前
        for (Map<String, Object> row : documentRepository.searchByName(escapeLike(q))) {
            String docId = (String) row.get("doc_id");
            merged.putIfAbsent(docId, toHit(row, (String) row.get("name"), "title", 1.0));
        }

        // 正文命中（BM25 + 向量近邻中确含关键词的片段；失败或超时时降级为仅标题）
        Future<List<SearchResult>> future = null;
        try {
            future = searchExecutor.submit(() -> contentCandidates(q));
            List<SearchResult> contentResults = future.get(SEARCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            Map<String, SearchResult> bestByDoc = new LinkedHashMap<>();
            for (SearchResult result : contentResults) {
                String docId = result.getMetadata() == null ? null : result.getMetadata().get("doc_id");
                if (docId == null) {
                    continue;
                }
                SearchResult current = bestByDoc.get(docId);
                if (current == null || result.getScore() > current.getScore()) {
                    bestByDoc.put(docId, result);
                }
            }
            List<Map.Entry<String, SearchResult>> entries = new ArrayList<>(bestByDoc.entrySet());
            entries.sort((a, b) -> Double.compare(b.getValue().getScore(), a.getValue().getScore()));
            for (Map.Entry<String, SearchResult> entry : entries) {
                if (merged.containsKey(entry.getKey())) {
                    continue;
                }
                Map<String, Object> row = documentRepository.findById(entry.getKey());
                if (row == null) {
                    continue;
                }
                String snippet = buildSnippet(entry.getValue().getContent(), q);
                merged.put(entry.getKey(), toHit(row, snippet, "content", entry.getValue().getScore()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (future != null) {
                future.cancel(true);
            }
            log.warn("Content search interrupted, returning title matches only");
        } catch (Exception e) {
            if (future != null) {
                future.cancel(true);
            }
            log.warn("Content search failed, returning title matches only: {}", e.getMessage());
        }

        List<Map<String, Object>> all = new ArrayList<>(merged.values());
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
        response.put("total", all.size());
        response.put("results", all.size() > safeLimit ? new ArrayList<>(all.subList(0, safeLimit)) : all);
        return response;
    }

    /**
     * 正文候选：BM25 关键词召回 + 向量近邻里过滤出“正文确实包含查询词”的片段。
     * Milvus 内置 BM25 对中文短词的切分有限，向量近邻过滤可保证中文子串搜索可用且可高亮。
     * 两路召回并行执行，任一路抖动/超时仍可由另一路给出结果。
     */
    private List<SearchResult> contentCandidates(String q) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SEARCH_TIMEOUT_MS - 800);
        Future<List<SearchResult>> bm25Future = searchExecutor.submit(
                () -> milvusService.bm25Search(q, BM25_TOP_K));
        Future<List<SearchResult>> denseFuture = null;
        if (embeddingService != null) {
            denseFuture = searchExecutor.submit(() -> {
                double[] vector = embeddingService.embed(q);
                List<SearchResult> dense = milvusService.search(vector, DENSE_TOP_K);
                List<SearchResult> matches = new ArrayList<>();
                if (dense != null) {
                    String needle = q.toLowerCase(Locale.ROOT);
                    for (SearchResult result : dense) {
                        if (result.getContent() != null
                                && result.getContent().toLowerCase(Locale.ROOT).contains(needle)) {
                            matches.add(result);
                        }
                    }
                }
                return matches;
            });
        }
        List<SearchResult> candidates = new ArrayList<>();
        try {
            long remaining = Math.max(200, deadline - System.nanoTime());
            List<SearchResult> bm25 = bm25Future.get(remaining, TimeUnit.NANOSECONDS);
            if (bm25 != null) {
                candidates.addAll(bm25);
            }
        } catch (Exception e) {
            bm25Future.cancel(true);
            log.warn("BM25 content search unavailable: {}", e.getMessage());
        }
        if (denseFuture != null) {
            try {
                long remaining = Math.max(200, deadline - System.nanoTime());
                List<SearchResult> dense = denseFuture.get(remaining, TimeUnit.NANOSECONDS);
                if (dense != null) {
                    candidates.addAll(dense);
                }
            } catch (Exception e) {
                denseFuture.cancel(true);
                log.warn("Semantic content search fallback unavailable: {}", e.getMessage());
            }
        }
        return candidates;
    }

    private Map<String, Object> toHit(Map<String, Object> row, String snippet, String matchedIn, double score) {
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("docId", row.get("doc_id"));
        hit.put("name", row.get("name"));
        hit.put("folderId", row.get("folder_id"));
        hit.put("snippet", snippet == null ? "" : snippet);
        hit.put("matchedIn", matchedIn);
        hit.put("score", score);
        return hit;
    }

    static String escapeLike(String query) {
        return query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    static String buildSnippet(String text, String query) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        int index = flat.toLowerCase(Locale.ROOT).indexOf(query.toLowerCase(Locale.ROOT));
        if (index < 0) {
            return flat.length() <= SNIPPET_LENGTH ? flat : flat.substring(0, SNIPPET_LENGTH) + "…";
        }
        int start = Math.max(0, index - 20);
        int end = Math.min(flat.length(), start + SNIPPET_LENGTH);
        StringBuilder sb = new StringBuilder();
        if (start > 0) {
            sb.append("…");
        }
        sb.append(flat, start, end);
        if (end < flat.length()) {
            sb.append("…");
        }
        return sb.toString();
    }
}
