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

/**
 * 读取某个切片前后的相邻切片（按 chunk_order），用于扩展上下文。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GetChunkContextTool implements ToolHandler {

    static final int DEFAULT_RADIUS = 1;
    static final int MAX_RADIUS = 3;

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

        JsonObject chunkId = new JsonObject();
        chunkId.addProperty("type", "string");
        chunkId.addProperty("description", "切片 ID（来自 search_knowledge 结果的 chunkId）");
        properties.add("chunkId", chunkId);

        JsonObject before = new JsonObject();
        before.addProperty("type", "integer");
        before.addProperty("description", "向前读取的相邻切片数，默认 1，最大 3");
        before.add("minimum", new com.google.gson.JsonPrimitive(0));
        before.add("maximum", new com.google.gson.JsonPrimitive(MAX_RADIUS));
        properties.add("before", before);

        JsonObject after = new JsonObject();
        after.addProperty("type", "integer");
        after.addProperty("description", "向后读取的相邻切片数，默认 1，最大 3");
        after.add("minimum", new com.google.gson.JsonPrimitive(0));
        after.add("maximum", new com.google.gson.JsonPrimitive(MAX_RADIUS));
        properties.add("after", after);

        parameters.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("chunkId");
        parameters.add("required", required);

        return new ToolDefinition(
                "get_chunk_context",
                "读取某个知识库切片前后的相邻切片，用于命中片段信息不足时补充上下文。",
                parameters
        );
    }

    @Override
    public String execute(JsonObject arguments) {
        return execute(arguments, null);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        if (arguments == null || !arguments.has("chunkId") || arguments.get("chunkId").isJsonNull()) {
            return SearchKnowledgeTool.error("缺少 chunkId 参数");
        }
        if (!arguments.get("chunkId").isJsonPrimitive()) {
            return SearchKnowledgeTool.error("chunkId 参数格式无效");
        }
        String rawChunkId;
        try {
            rawChunkId = arguments.get("chunkId").getAsString();
        } catch (Exception e) {
            return SearchKnowledgeTool.error("chunkId 参数格式无效");
        }
        Long chunkId = ReadDocumentTool.parseLong(rawChunkId);
        if (chunkId == null) {
            return SearchKnowledgeTool.error("无效的切片 ID");
        }
        int before = DEFAULT_RADIUS;
        int after = DEFAULT_RADIUS;
        if (arguments.has("before") && !arguments.get("before").isJsonNull()) {
            try {
                before = arguments.get("before").getAsInt();
            } catch (Exception ignored) {
                before = DEFAULT_RADIUS;
            }
        }
        if (arguments.has("after") && !arguments.get("after").isJsonNull()) {
            try {
                after = arguments.get("after").getAsInt();
            } catch (Exception ignored) {
                after = DEFAULT_RADIUS;
            }
        }
        before = Math.max(0, Math.min(before, MAX_RADIUS));
        after = Math.max(0, Math.min(after, MAX_RADIUS));

        try {
            Map<String, Object> current;
            try {
                current = milvusClient.queryByPrimaryKey(chunkId);
            } catch (Exception e) {
                return SearchKnowledgeTool.error("切片不存在：" + chunkId);
            }
            if (current == null) {
                return SearchKnowledgeTool.error("切片不存在：" + chunkId);
            }
            String docId = current.get("doc_id") == null ? "" : String.valueOf(current.get("doc_id"));
            List<Long> order = resolveOrder(docId, chunkId);
            int idx = order.indexOf(chunkId);
            if (idx < 0) {
                order = new ArrayList<>();
                order.add(chunkId);
                idx = 0;
            }
            int start = Math.max(0, idx - before);
            int end = Math.min(order.size() - 1, idx + after);
            List<Long> rangeIds = new ArrayList<>(order.subList(start, end + 1));

            Map<Long, String> texts = new LinkedHashMap<>();
            Map<Long, String> currentMissing = new LinkedHashMap<>();
            currentMissing.put(chunkId, current.get("chunk_text") == null
                    ? "" : String.valueOf(current.get("chunk_text")));
            try {
                List<QueryResp.QueryResult> results = milvusClient.queryByIds(rangeIds);
                if (results != null) {
                    for (QueryResp.QueryResult result : results) {
                        Map<String, Object> entity = result.getEntity();
                        if (entity == null) {
                            continue;
                        }
                        Long id = ReadDocumentTool.parseLong(entity.get("id"));
                        if (id != null) {
                            texts.put(id, entity.get("chunk_text") == null
                                    ? "" : String.valueOf(entity.get("chunk_text")));
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("queryByIds failed for chunk context: {}", e.getMessage());
                return SearchKnowledgeTool.error("读取切片上下文失败：" + e.getMessage());
            }
            texts.putIfAbsent(chunkId, currentMissing.get(chunkId));

            SourceRegistry registry = context != null ? context.getSourceRegistry() : null;
            // 与 SearchKnowledgeTool / ReadDocumentTool 一致：优先使用 SQLite 最新文档名（重命名只更新 SQLite）
            String docName = "";
            if (docId != null && !docId.isBlank()) {
                String resolved = documentRepository.findNameByDocId(docId);
                if (resolved != null && !resolved.isBlank()) {
                    docName = resolved;
                }
            }
            if (docName.isBlank() && current.get("source") != null) {
                docName = String.valueOf(current.get("source"));
            }
            JsonArray chunks = new JsonArray();
            for (int i = 0; i < rangeIds.size(); i++) {
                Long id = rangeIds.get(i);
                String content = texts.getOrDefault(id, "");
                JsonObject chunk = new JsonObject();
                chunk.addProperty("chunkId", String.valueOf(id));
                chunk.addProperty("position", start + i);
                chunk.addProperty("isCurrent", id.equals(chunkId));
                chunk.addProperty("content", content);
                if (registry != null) {
                    chunk.addProperty("refIndex", registry.register(docId, docName,
                            "/knowledge/" + docId + "/chunks", String.valueOf(id), content, 0.0));
                }
                chunks.add(chunk);
            }
            JsonObject response = new JsonObject();
            response.addProperty("chunkId", String.valueOf(chunkId));
            response.addProperty("docId", docId);
            if (docName != null && !docName.isBlank()) {
                response.addProperty("docName", docName);
            }
            response.add("chunks", chunks);
            return response.toString();
        } catch (Exception e) {
            log.warn("get_chunk_context failed for {}: {}", chunkId, e.getMessage());
            return SearchKnowledgeTool.error("读取切片上下文失败：" + e.getMessage());
        }
    }

    private List<Long> resolveOrder(String docId, long chunkId) {
        List<Long> order = new ArrayList<>();
        if (docId != null && !docId.isBlank()) {
            order.addAll(documentRepository.findChunkOrder(docId));
        }
        if (!order.isEmpty()) {
            return order;
        }
        if (docId != null && !docId.isBlank()) {
            try {
                List<Long> ids = new ArrayList<>();
                for (QueryResp.QueryResult result : milvusClient.queryByDocId(docId)) {
                    if (result.getEntity() == null) {
                        continue;
                    }
                    Long id = ReadDocumentTool.parseLong(result.getEntity().get("id"));
                    if (id != null) {
                        ids.add(id);
                    }
                }
                if (!ids.isEmpty()) {
                    ids.sort(Long::compareTo);
                    return ids;
                }
            } catch (Exception e) {
                log.warn("queryByDocId failed for chunk context: {}", e.getMessage());
            }
        }
        return new ArrayList<>(List.of(chunkId));
    }
}
