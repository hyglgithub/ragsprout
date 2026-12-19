package com.ragsprout.agent.core.tool;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.ragsprout.agent.core.PiAgentSupport;
import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.tool.ToolHandler;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.ContentPart;
import dev.pi.ai.TextContent;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Adapts a domain {@link ToolHandler} bean to the native Pi {@link PiTool}
 * contract: JSON-Schema parameter conversion, cancellation / web gating,
 * result truncation and structured {@code details} ({@code raw},
 * {@code durationMs}, {@code error}). {@code details} is consumed by the agent
 * runtime for step enrichment / search events and is never sent to the model.
 */
@Slf4j
public class PiToolAdapter implements PiTool {

    private static final Gson GSON = new Gson();

    private final ToolHandler handler;
    private final ToolContext context;
    private final RagService.StreamCallback listener;
    private final int maxResultChars;

    public PiToolAdapter(ToolHandler handler, ToolContext context,
                         RagService.StreamCallback listener, int maxResultChars) {
        this.handler = handler;
        this.context = context;
        this.listener = listener;
        this.maxResultChars = maxResultChars;
    }

    @Override
    public String name() {
        return handler.getDefinition().getName();
    }

    @Override
    public String description() {
        String description = handler.getDefinition().getDescription();
        return description == null ? "" : description;
    }

    @Override
    public boolean requiresWebSearch() {
        return handler.requiresWebSearch();
    }

    @Override
    public boolean readOnly() {
        return handler.readOnly();
    }

    @Override
    public String category() {
        String category = handler.category();
        return category == null || category.isBlank() ? "general" : category;
    }

    @Override
    public Map<String, Object> parameters() {
        JsonObject parameters = handler.getDefinition().getParameters();
        if (parameters == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = GSON.fromJson(parameters,
                    new TypeToken<Map<String, Object>>() { }.getType());
            return map != null ? map : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @Override
    public AgentToolResult execute(String toolCallId, Map<String, Object> args,
                                   AbortSignal toolSignal) {
        long start = System.nanoTime();
        String toolName = name();
        if ((toolSignal != null && toolSignal.isAborted()) || listener.isCancelled()) {
            return errorResult("已取消", elapsedMs(start));
        }
        if (handler.requiresWebSearch() && !context.isWebSearchEnabled()) {
            return errorResult("联网搜索未开启", elapsedMs(start));
        }
        if (args == null) {
            return errorResult("工具参数不是有效 JSON", elapsedMs(start));
        }
        JsonObject argsJson;
        try {
            argsJson = GSON.toJsonTree(args).getAsJsonObject();
        } catch (Exception e) {
            return errorResult("工具参数不是有效 JSON", elapsedMs(start));
        }
        try {
            String raw = handler.execute(argsJson, context);
            if (raw == null) {
                raw = "";
            }
            long duration = elapsedMs(start);
            String content = PiAgentSupport.truncateToolResult(raw, maxResultChars);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("raw", raw);
            details.put("durationMs", duration);
            details.put("tool", toolName);
            details.put("category", category());
            return new AgentToolResult(List.of(new TextContent(content)), details, null, null, false);
        } catch (Throwable e) {
            log.warn("Tool execution failed: {} - {}", toolName, e.getMessage());
            return errorResult("工具执行失败: " + e.getMessage(), elapsedMs(start));
        }
    }

    private AgentToolResult errorResult(String message, long durationMs) {
        JsonObject error = new JsonObject();
        error.addProperty("error", message);
        String content = PiAgentSupport.truncateToolResult(error.toString(), maxResultChars);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("durationMs", durationMs);
        details.put("error", message);
        details.put("tool", name());
        return new AgentToolResult(List.of(new TextContent(content)), details, null, null, false);
    }

    static String contentText(List<ContentPart> content) {
        if (content == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentPart part : content) {
            if (part instanceof TextContent text) {
                sb.append(text.text());
            }
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0, Math.round((System.nanoTime() - startNanos) / 1_000_000.0));
    }
}
