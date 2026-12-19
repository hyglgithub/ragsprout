package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.ragsprout.agent.model.SearchResult;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.SourceRegistry;
import com.ragsprout.agent.service.agent.ToolContext;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Agent 知识库检索工具：返回原始命中切片（带引用编号 refIndex），不做嵌套 LLM 总结。
 * 支持按 docIds 作用域优先检索（无命中回退全局）以及 folderId 过滤。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchKnowledgeTool implements ToolHandler {

    static final int DEFAULT_TOP_K = 5;
    static final int MAX_TOP_K = 10;
    private static final Pattern SAFE_DOC_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_FILTER_DOCS = 200;

    private final ToolRegistry toolRegistry;
    private final EmbeddingService embeddingService;
    private final HybridSearchService hybridSearchService;
    private final DocumentRepository documentRepository;

    @PostConstruct
    public void init() {
        toolRegistry.register(this);
    }

    @Override
    public boolean agentOnly() {
        return true;
    }

    @Override
    public ToolDefinition getDefinition() {
        JsonObject parameters = new JsonObject();
        parameters.addProperty("type", "object");
        JsonObject properties = new JsonObject();

        JsonObject query = new JsonObject();
        query.addProperty("type", "string");
        query.addProperty("description", "检索查询词，描述要查找的信息");
        properties.add("query", query);

        JsonObject topK = new JsonObject();
        topK.addProperty("type", "integer");
        topK.addProperty("description", "返回切片数量，默认 5，最大 10");
        topK.add("minimum", new com.google.gson.JsonPrimitive(1));
        topK.add("maximum", new com.google.gson.JsonPrimitive(MAX_TOP_K));
        properties.add("topK", topK);

        JsonObject folderId = new JsonObject();
        folderId.addProperty("type", "string");
        folderId.addProperty("description", "可选，限定在指定知识库文件夹内检索");
        properties.add("folderId", folderId);

        JsonObject docIds = new JsonObject();
        docIds.addProperty("type", "array");
        docIds.addProperty("description", "可选，限定在这些文档 ID 内检索");
        JsonObject items = new JsonObject();
        items.addProperty("type", "string");
        docIds.add("items", items);
        properties.add("docIds", docIds);

        parameters.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("query");
        parameters.add("required", required);

        return new ToolDefinition(
                "search_knowledge",
                "在个人知识库中检索相关文档切片，返回带引用编号（refIndex）的原始片段。"
                        + "适合查询资料、制度、笔记、文档中的具体信息；可多次换关键词检索。",
                parameters
        );
    }

    @Override
    public String execute(JsonObject arguments) {
        return execute(arguments, null);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        if (arguments == null || !arguments.has("query") || arguments.get("query").isJsonNull()) {
            return error("缺少 query 参数");
        }
        if (!arguments.get("query").isJsonPrimitive()) {
            return error("query 参数格式无效");
        }
        String query;
        try {
            query = arguments.get("query").getAsString().trim();
        } catch (Exception e) {
            return error("query 参数格式无效");
        }
        if (query.isEmpty()) {
            return error("query 不能为空");
        }
        int topK = DEFAULT_TOP_K;
        try {
            if (arguments.has("topK") && !arguments.get("topK").isJsonNull()) {
                topK = arguments.get("topK").getAsInt();
            }
        } catch (Exception ignored) {
            topK = DEFAULT_TOP_K;
        }
        topK = Math.max(1, Math.min(topK, MAX_TOP_K));

        String folderId = null;
        if (arguments.has("folderId") && !arguments.get("folderId").isJsonNull()) {
            if (!arguments.get("folderId").isJsonPrimitive()) {
                return error("folderId 参数格式无效");
            }
            String raw;
            try {
                raw = arguments.get("folderId").getAsString().trim();
            } catch (Exception e) {
                return error("folderId 参数格式无效");
            }
            if (!raw.isEmpty()) {
                folderId = raw;
            }
        }

        List<String> explicitDocIds = parseDocIds(arguments.get("docIds"));
        List<String> requestDocIds = context != null ? context.getDocIds() : List.of();
        List<String> primaryDocIds = !explicitDocIds.isEmpty() ? explicitDocIds : sanitizeIds(requestDocIds);

        try {
            List<String> scopedDocIds = primaryDocIds;
            boolean folderScoped = false;
            if (folderId != null) {
                folderScoped = true;
                List<String> folderDocIds = sanitizeIds(documentRepository.findDocIdsByFolder(folderId));
                if (folderDocIds.isEmpty()) {
                    return emptyResult();
                }
                if (!scopedDocIds.isEmpty()) {
                    List<String> intersection = new ArrayList<>();
                    for (String id : scopedDocIds) {
                        if (folderDocIds.contains(id)) {
                            intersection.add(id);
                        }
                    }
                    scopedDocIds = intersection;
                    if (scopedDocIds.isEmpty()) {
                        return emptyResult();
                    }
                } else {
                    scopedDocIds = folderDocIds;
                }
            }

            String filterExpr = buildDocFilter(scopedDocIds);
            double[] queryVector = embeddingService.embed(query);
            List<SearchResult> results = filterExpr != null
                    ? hybridSearchService.hybridSearch(queryVector, query, filterExpr)
                    : hybridSearchService.hybridSearch(queryVector, query);
            if (results == null) {
                results = List.of();
            }
            // 附件/文档作用域无命中时回退全局检索（仅当一个非空作用域被使用时）
            if (results.isEmpty() && filterExpr != null && !folderScoped) {
                log.info("Scoped knowledge search returned no hits, falling back to global search");
                results = hybridSearchService.hybridSearch(queryVector, query);
                if (results == null) {
                    results = List.of();
                }
            }

            return toToolResult(results, topK, context != null ? context.getSourceRegistry() : null);
        } catch (Exception e) {
            log.warn("search_knowledge failed: {}", e.getMessage());
            return error("知识库检索失败：" + e.getMessage());
        }
    }

    private String toToolResult(List<SearchResult> results, int topK, SourceRegistry registry) {
        if (registry != null) {
            // 同一轮并行检索时，保证单个工具调用的多个切片注册到连续的引用编号区间，
            // 便于编排层按 refIndex 顺序下发 search 事件，与前端文档编号保持一致。
            synchronized (registry) {
                return buildToolResult(results, topK, registry);
            }
        }
        return buildToolResult(results, topK, null);
    }

    private String buildToolResult(List<SearchResult> results, int topK, SourceRegistry registry) {
        JsonArray array = new JsonArray();
        Set<String> seenChunks = new LinkedHashSet<>();
        Map<String, String> docNames = new LinkedHashMap<>();
        Map<String, Map<String, Object>> docs = new LinkedHashMap<>();
        Map<String, Integer> fallbackIndexes = new LinkedHashMap<>();
        int count = 0;
        for (SearchResult result : results) {
            if (count >= topK) {
                break;
            }
            if (result == null) {
                continue;
            }
            String chunkId = result.getChunkId() == null ? "" : result.getChunkId();
            if (!chunkId.isEmpty() && !seenChunks.add(chunkId)) {
                continue;
            }
            Map<String, String> metadata = result.getMetadata() != null
                    ? result.getMetadata() : Map.of();
            String docId = metadata.getOrDefault("doc_id", "");
            String docName = resolveDocName(docId, metadata.get("source"), docNames, docs);
            String sourceUrl = metadata.getOrDefault("source_url", "");
            String uploadTime = resolveUploadTime(docId, docs);

            int refIndex;
            if (registry != null) {
                refIndex = registry.register(docId, docName, sourceUrl, chunkId,
                        result.getContent(), result.getScore());
            } else {
                String key = !docId.isBlank() ? docId : (!sourceUrl.isBlank() ? sourceUrl : docName);
                refIndex = fallbackIndexes.computeIfAbsent(key, k -> fallbackIndexes.size() + 1);
            }

            JsonObject item = new JsonObject();
            item.addProperty("refIndex", refIndex);
            item.addProperty("docId", docId);
            item.addProperty("docName", docName);
            item.addProperty("chunkId", chunkId);
            item.addProperty("score", result.getScore());
            item.addProperty("content", result.getContent() == null ? "" : result.getContent());
            item.addProperty("sourceUrl", sourceUrl);
            if (uploadTime != null) {
                item.addProperty("uploadTime", uploadTime);
            }
            array.add(item);
            count++;
        }
        JsonObject response = new JsonObject();
        response.add("results", array);
        return response.toString();
    }

    private String resolveDocName(String docId, String fallbackSource,
                                  Map<String, String> docNames,
                                  Map<String, Map<String, Object>> docs) {
        if (docId != null && !docId.isBlank()) {
            String cached = docNames.get(docId);
            if (cached != null) {
                return cached;
            }
            Map<String, Object> doc = docs.computeIfAbsent(docId, documentRepository::findById);
            String name = doc != null && doc.get("name") != null
                    ? String.valueOf(doc.get("name")) : null;
            String resolved = name != null && !name.isBlank() ? name
                    : (fallbackSource != null && !fallbackSource.isBlank() ? fallbackSource : "未知文档");
            docNames.put(docId, resolved);
            return resolved;
        }
        return fallbackSource != null && !fallbackSource.isBlank() ? fallbackSource : "未知文档";
    }

    private String resolveUploadTime(String docId, Map<String, Map<String, Object>> docs) {
        if (docId == null || docId.isBlank()) {
            return null;
        }
        Map<String, Object> doc = docs.computeIfAbsent(docId, documentRepository::findById);
        if (doc != null && doc.get("upload_time") != null) {
            return String.valueOf(doc.get("upload_time"));
        }
        return null;
    }

    static List<String> parseDocIds(JsonElement element) {
        List<String> ids = new ArrayList<>();
        if (element == null || element.isJsonNull()) {
            return ids;
        }
        if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                if (item != null && item.isJsonPrimitive()) {
                    ids.add(item.getAsString());
                }
            }
        } else if (element.isJsonPrimitive()) {
            ids.add(element.getAsString());
        }
        return sanitizeIds(ids);
    }

    static List<String> sanitizeIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> safe = new ArrayList<>();
        for (String id : raw) {
            if (id == null) {
                continue;
            }
            String trimmed = id.trim();
            if (SAFE_DOC_ID.matcher(trimmed).matches() && !safe.contains(trimmed)) {
                safe.add(trimmed);
                if (safe.size() >= MAX_FILTER_DOCS) {
                    break;
                }
            }
        }
        return safe;
    }

    static String buildDocFilter(List<String> safeIds) {
        if (safeIds == null || safeIds.isEmpty()) {
            return null;
        }
        return "doc_id in [" + safeIds.stream()
                .filter(id -> SAFE_DOC_ID.matcher(id).matches())
                .map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(", ")) + "]";
    }

    private static String emptyResult() {
        JsonObject response = new JsonObject();
        response.add("results", new JsonArray());
        return response.toString();
    }

    static String error(String message) {
        JsonObject error = new JsonObject();
        error.addProperty("error", message);
        return error.toString();
    }
}
