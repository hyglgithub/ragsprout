package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.agent.ToolContext;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 列出知识库文档摘要：支持按标题模糊搜索与文件夹过滤。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ListDocumentsTool implements ToolHandler {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;

    private final ToolRegistry toolRegistry;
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
        query.addProperty("description", "可选，按文档标题关键词模糊搜索");
        properties.add("query", query);

        JsonObject folderId = new JsonObject();
        folderId.addProperty("type", "string");
        folderId.addProperty("description", "可选，限定在指定文件夹内；不传则列出全部文档");
        properties.add("folderId", folderId);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("description", "返回数量，默认 20，最大 50");
        limit.add("minimum", new com.google.gson.JsonPrimitive(1));
        limit.add("maximum", new com.google.gson.JsonPrimitive(MAX_LIMIT));
        properties.add("limit", limit);

        parameters.add("properties", properties);

        return new ToolDefinition(
                "list_documents",
                "列出知识库中的文档摘要（文档 ID、名称、类型、切片数、上传时间、文件夹），"
                        + "可按标题关键词或文件夹筛选。适合不确定要查哪篇文档时先浏览文档列表。",
                parameters
        );
    }

    @Override
    public String execute(JsonObject arguments) {
        return execute(arguments, null);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        JsonObject args = arguments != null ? arguments : new JsonObject();
        String query;
        String folderId;
        try {
            query = stringArg(args, "query");
            folderId = stringArg(args, "folderId");
        } catch (Exception e) {
            return SearchKnowledgeTool.error("参数格式无效");
        }
        int limit = DEFAULT_LIMIT;
        try {
            if (args.has("limit") && !args.get("limit").isJsonNull()) {
                limit = args.get("limit").getAsInt();
            }
        } catch (Exception ignored) {
            limit = DEFAULT_LIMIT;
        }
        limit = Math.max(1, Math.min(limit, MAX_LIMIT));

        try {
            List<Map<String, Object>> rows;
            if (query != null) {
                rows = documentRepository.searchByName(escapeLike(query));
            } else if (folderId != null) {
                rows = documentRepository.listByFolderOrdered(folderId);
            } else {
                rows = documentRepository.findAll();
            }
            JsonArray documents = new JsonArray();
            int count = 0;
            int matchedTotal = 0;
            for (Map<String, Object> row : rows) {
                if (folderId != null && !folderId.equals(stringValue(row.get("folder_id")))) {
                    continue;
                }
                matchedTotal++;
                if (count >= limit) {
                    continue;
                }
                JsonObject doc = new JsonObject();
                String docId = stringValue(row.get("doc_id"));
                String name = stringValue(row.get("name"));
                doc.addProperty("id", docId);
                doc.addProperty("name", name);
                doc.addProperty("kind", fileKind(name, stringValue(row.get("file_path"))));
                doc.addProperty("chunkCount", toInt(row.get("chunk_count")));
                doc.addProperty("uploadTime", stringValue(row.get("upload_time")));
                if (row.get("folder_id") != null) {
                    doc.addProperty("folderId", stringValue(row.get("folder_id")));
                } else {
                    doc.add("folderId", com.google.gson.JsonNull.INSTANCE);
                }
                doc.addProperty("processStatus", resolveStatus(row));
                documents.add(doc);
                count++;
            }
            JsonObject response = new JsonObject();
            response.addProperty("total", matchedTotal);
            response.add("documents", documents);
            return response.toString();
        } catch (Exception e) {
            log.warn("list_documents failed: {}", e.getMessage());
            return SearchKnowledgeTool.error("列出文档失败：" + e.getMessage());
        }
    }

    static String escapeLike(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String stringArg(JsonObject args, String name) {
        if (!args.has(name) || args.get(name).isJsonNull()) {
            return null;
        }
        if (!args.get(name).isJsonPrimitive()) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        String value = args.get(name).getAsString().trim();
        return value.isEmpty() ? null : value;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int toInt(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static String resolveStatus(Map<String, Object> row) {
        Object raw = row.get("process_status");
        if (raw != null && !String.valueOf(raw).isBlank()) {
            return String.valueOf(raw);
        }
        return toInt(row.get("chunk_count")) > 0 ? "indexed" : "unindexed";
    }

    private static String fileKind(String name, String filePath) {
        String source = name != null && !name.isBlank() ? name : filePath;
        if (source == null) {
            return "";
        }
        int dot = source.lastIndexOf('.');
        if (dot < 0 || dot == source.length() - 1) {
            return "";
        }
        return source.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    static List<String> namesOf(List<Map<String, Object>> rows) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            names.add(stringValue(row.get("name")));
        }
        return names;
    }
}
