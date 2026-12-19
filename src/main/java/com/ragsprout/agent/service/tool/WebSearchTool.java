package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.client.DeepSeekWebClient;
import com.ragsprout.agent.config.AgentConfig;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.service.agent.ToolContext;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 联网搜索工具（DeepSeek Search API）。仅当请求 search=true 时注册并允许执行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebSearchTool implements ToolHandler {

    private final ToolRegistry toolRegistry;
    private final DeepSeekWebClient webClient;
    private final AgentConfig config;

    @PostConstruct
    public void init() {
        toolRegistry.register(this);
    }

    @Override
    public boolean agentOnly() {
        return true;
    }

    @Override
    public boolean requiresWebSearch() {
        return true;
    }

    @Override
    public ToolDefinition getDefinition() {
        JsonObject parameters = new JsonObject();
        parameters.addProperty("type", "object");
        JsonObject properties = new JsonObject();

        JsonObject query = new JsonObject();
        query.addProperty("type", "string");
        query.addProperty("description", "搜索查询词，支持 site:、lang:、after:、before: 与引号精确匹配等运算符");
        properties.add("query", query);

        int maxCount = Math.max(1, config.getWebSearch().getMaxCount());
        JsonObject count = new JsonObject();
        count.addProperty("type", "integer");
        count.addProperty("description", "返回结果条数，默认 " + config.getWebSearch().getDefaultCount()
                + "，最大 " + maxCount);
        count.add("minimum", new com.google.gson.JsonPrimitive(1));
        count.add("maximum", new com.google.gson.JsonPrimitive(maxCount));
        properties.add("count", count);

        parameters.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("query");
        parameters.add("required", required);

        return new ToolDefinition(
                "web_search",
                "在互联网上搜索最新信息，返回网页标题、链接与摘要。适合知识库中没有的最新/外部信息；"
                        + "需要阅读全文时再调用 fetch_url。",
                parameters
        );
    }

    @Override
    public String execute(JsonObject arguments) {
        return execute(arguments, null);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        if (context == null || !context.isWebSearchEnabled()) {
            return SearchKnowledgeTool.error("联网搜索未开启");
        }
        if (!webClient.isConfigured()) {
            return SearchKnowledgeTool.error("联网搜索未配置");
        }
        if (arguments == null || !arguments.has("query") || arguments.get("query").isJsonNull()) {
            return SearchKnowledgeTool.error("缺少 query 参数");
        }
        if (!arguments.get("query").isJsonPrimitive()) {
            return SearchKnowledgeTool.error("query 参数格式无效");
        }
        String query;
        try {
            query = arguments.get("query").getAsString().trim();
        } catch (Exception e) {
            return SearchKnowledgeTool.error("query 参数格式无效");
        }
        if (query.isEmpty()) {
            return SearchKnowledgeTool.error("query 不能为空");
        }
        if (query.length() > 10000) {
            query = query.substring(0, 10000);
        }
        int defaultCount = Math.max(1, config.getWebSearch().getDefaultCount());
        int maxCount = Math.max(defaultCount, config.getWebSearch().getMaxCount());
        int count = defaultCount;
        try {
            if (arguments.has("count") && !arguments.get("count").isJsonNull()) {
                count = arguments.get("count").getAsInt();
            }
        } catch (Exception ignored) {
            count = defaultCount;
        }
        count = Math.max(1, Math.min(count, maxCount));

        try {
            List<DeepSeekWebClient.SearchItem> items =
                    webClient.search(query, count, context.getOriginalQuestion());
            if (items == null) {
                items = List.of();
            }
            String result = buildResponse(query, items);
            if (result.length() > config.getToolResultMaxChars()) {
                for (int cap : new int[]{800, 600, 400, 250, 150, 100, 60, 40, 0}) {
                    result = buildResponse(query, items, cap);
                    if (result.length() <= config.getToolResultMaxChars()) {
                        break;
                    }
                }
            }
            return result;
        } catch (DeepSeekWebClient.WebClientException e) {
            log.warn("web_search failed: {}", e.getMessage());
            return SearchKnowledgeTool.error(e.getMessage());
        } catch (Exception e) {
            log.warn("web_search failed: {}", e.getMessage());
            return SearchKnowledgeTool.error("联网搜索失败：" + e.getMessage());
        }
    }

    private String buildResponse(String query, List<DeepSeekWebClient.SearchItem> items) {
        return buildResponse(query, items, -1);
    }

    private String buildResponse(String query, List<DeepSeekWebClient.SearchItem> items, int summaryCap) {
        JsonObject response = new JsonObject();
        response.addProperty("query", query);
        JsonArray array = new JsonArray();
        for (DeepSeekWebClient.SearchItem item : items) {
            JsonObject node = new JsonObject();
            node.addProperty("title", item.getTitle() == null ? "" : item.getTitle());
            node.addProperty("url", item.getUrl() == null ? "" : item.getUrl());
            if (item.getSiteName() != null) {
                node.addProperty("site_name", item.getSiteName());
            }
            if (item.getSiteIcon() != null) {
                node.addProperty("site_icon", item.getSiteIcon());
            }
            if (item.getDate() != null) {
                node.addProperty("date", item.getDate());
            }
            if (item.getSnippet() != null) {
                node.addProperty("snippet", item.getSnippet());
            }
            String summary = item.getSummary();
            if (summary != null && !summary.isEmpty()) {
                if (summaryCap >= 0 && summary.length() > summaryCap) {
                    summary = summaryCap == 0 ? "" : summary.substring(0, summaryCap) + "…";
                }
                if (!summary.isEmpty()) {
                    node.addProperty("summary", summary);
                }
            }
            if (item.getRerankScore() != null) {
                node.addProperty("rerank_score", item.getRerankScore());
            }
            array.add(node);
        }
        response.add("results", array);
        return response.toString();
    }
}
