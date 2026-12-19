package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.client.MilvusClientWrapper;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.SourceRegistry;
import com.ragsprout.agent.service.agent.ToolContext;
import io.milvus.v2.service.vector.response.QueryResp;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 按 chunk_order 分页读取指定文档的切片。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReadDocumentTool implements ToolHandler {

    static final int DEFAULT_LIMIT = 8;
    static final int MAX_LIMIT = 20;
    private static final Pattern SAFE_DOC_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final ToolRegistry toolRegistry;
    private final DocumentRepository documentRepository;
    private final MilvusClientWrapper milvusClient;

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

        JsonObject docId = new JsonObject();
        docId.addProperty("type", "string");
        docId.addProperty("description", "文档 ID");
        properties.add("docId", docId);

        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("description", "起始切片序号（从 0 开始），默认 0");
        offset.add("minimum", new com.google.gson.JsonPrimitive(0));
        properties.add("offset", offset);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("description", "读取切片数量，默认 8，最大 20");
        limit.add("minimum", new com.google.gson.JsonPrimitive(1));
        limit.add("maximum", new com.google.gson.JsonPrimitive(MAX_LIMIT));
        properties.add("limit", limit);

        parameters.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("docId");
        parameters.add("required", required);

        return new ToolDefinition(
                "read_document",
                "按原始顺序分页读取一篇知识库文档的切片内容（默认 8 片、最多 20 片）。"
                        + "适合已经知道文档 ID、需要通读全文或浏览指定区段时使用。",
                parameters
        );
    }

    @Override
    public String execute(JsonObject arguments) {
        return execute(arguments, null);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        if (arguments == null || !arguments.has("docId") || arguments.get("docId").isJsonNull()) {
            return SearchKnowledgeTool.error("缺少 docId 参数");
        }
        if (!arguments.get("docId").isJsonPrimitive()) {
            return SearchKnowledgeTool.error("docId 参数格式无效");
        }
        String docId;
        try {
            docId = arguments.get("docId").getAsString().trim();
        } catch (Exception e) {
            return SearchKnowledgeTool.error("docId 参数格式无效");
        }
        if (!SAFE_DOC_ID.matcher(docId).matches()) {
            return SearchKnowledgeTool.error("无效的文档 ID");
        }
        int offset = 0;
        int limit = DEFAULT_LIMIT;
        if (arguments.has("offset") && !arguments.get("offset").isJsonNull()) {
            try {
                offset = arguments.get("offset").getAsInt();
            } catch (Exception ignored) {
                offset = 0;
            }
        }
        if (arguments.has("limit") && !arguments.get("limit").isJsonNull()) {
            try {
                limit = arguments.get("limit").getAsInt();
            } catch (Exception ignored) {
                limit = DEFAULT_LIMIT;
            }
        }
        offset = Math.max(0, offset);
        limit = Math.max(1, Math.min(limit, MAX_LIMIT));

        try {
            Map<String, Object> doc = documentRepository.findById(docId);
            if (doc == null) {
                return SearchKnowledgeTool.error("文档不存在：" + docId);
            }
            List<Long> order = resolveOrderedIds(docId);
            int total = order.size();
            String docName = doc.get("name") == null ? "" : String.valueOf(doc.get("name"));
            SourceRegistry registry = context != null ? context.getSourceRegistry() : null;
            JsonObject response = new JsonObject();
            response.addProperty("docId", docId);
            response.addProperty("docName", docName);
            response.addProperty("totalChunks", total);
            response.addProperty("offset", offset);
            response.addProperty("limit", limit);
            JsonArray chunks = new JsonArray();
            if (offset < total) {
                List<Long> pageIds = new ArrayList<>(
                        order.subList(offset, Math.min(total, offset + limit)));
                Map<Long, Map<String, Object>> entities = new LinkedHashMap<>();
                for (QueryResp.QueryResult result : queryByIdsOrThrow(pageIds)) {
                    Map<String, Object> entity = result.getEntity();
                    if (entity == null) {
                        continue;
                    }
                    Long id = parseLong(entity.get("id"));
                    if (id != null) {
                        entities.put(id, entity);
                    }
                }
                for (int i = 0; i < pageIds.size(); i++) {
                    Long id = pageIds.get(i);
                    Map<String, Object> entity = entities.get(id);
                    if (entity == null) {
                        continue;
                    }
                    String content = entity.get("chunk_text") == null
                            ? "" : String.valueOf(entity.get("chunk_text"));
                    JsonObject chunk = new JsonObject();
                    chunk.addProperty("chunkId", String.valueOf(id));
                    chunk.addProperty("index", offset + i);
                    chunk.addProperty("content", content);
                    if (registry != null) {
                        chunk.addProperty("refIndex", registry.register(docId, docName,
                                "/knowledge/" + docId + "/chunks", String.valueOf(id), content, 0.0));
                    }
                    chunks.add(chunk);
                }
            }
            response.add("chunks", chunks);
            return response.toString();
        } catch (Exception e) {
            log.warn("read_document failed for {}: {}", docId, e.getMessage());
            return SearchKnowledgeTool.error("读取文档失败：" + e.getMessage());
        }
    }

    private List<Long> resolveOrderedIds(String docId) {
        List<Long> order = new ArrayList<>(documentRepository.findChunkOrder(docId));
        if (!order.isEmpty()) {
            return order;
        }
        // 旧文档没有 chunk_order：按主键升序兜底
        List<Long> fallback = new ArrayList<>();
        for (QueryResp.QueryResult result : milvusClient.queryByDocId(docId)) {
            if (result.getEntity() == null) {
                continue;
            }
            Long id = parseLong(result.getEntity().get("id"));
            if (id != null) {
                fallback.add(id);
            }
        }
        fallback.sort(Long::compareTo);
        return fallback;
    }

    private List<QueryResp.QueryResult> queryByIdsOrThrow(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<QueryResp.QueryResult> results = milvusClient.queryByIds(ids);
        return results == null ? List.of() : results;
    }

    static Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
