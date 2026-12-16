package com.ragsprout.agent.service.knowledge;

import com.ragsprout.agent.model.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.retrieval.MilvusService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@RequiredArgsConstructor
public class KnowledgeSearchService {

    private static final int BM25_TOP_K = 20;
    private static final int SNIPPET_LENGTH = 80;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final long BM25_TIMEOUT_MS = 3000;

    private final DocumentRepository documentRepository;
    private final MilvusService milvusService;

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

        // 正文命中（失败或超时时降级为仅标题）
        Future<List<SearchResult>> future = null;
        try {
            future = searchExecutor.submit(() -> milvusService.bm25Search(q, BM25_TOP_K));
            List<SearchResult> contentResults = future.get(BM25_TIMEOUT_MS, TimeUnit.MILLISECONDS);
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
