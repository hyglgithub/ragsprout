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

import java.net.URI;

/**
 * 网页抓取工具（DeepSeek Fetch API）。仅当请求 search=true 时注册并允许执行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FetchUrlTool implements ToolHandler {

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

        JsonObject url = new JsonObject();
        url.addProperty("type", "string");
        url.addProperty("description", "要抓取的 HTTP/HTTPS 网页地址");
        properties.add("url", url);

        parameters.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("url");
        parameters.add("required", required);

        return new ToolDefinition(
                "fetch_url",
                "抓取指定网页的正文内容（Markdown，自动截断）。适合读取用户给出的链接、"
                        + "或 web_search 结果中需要细读的页面。",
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
        if (arguments == null || !arguments.has("url") || arguments.get("url").isJsonNull()) {
            return SearchKnowledgeTool.error("缺少 url 参数");
        }
        if (!arguments.get("url").isJsonPrimitive()) {
            return SearchKnowledgeTool.error("url 参数格式无效");
        }
        String rawUrl;
        try {
            rawUrl = arguments.get("url").getAsString().trim();
        } catch (Exception e) {
            return SearchKnowledgeTool.error("url 参数格式无效");
        }
        if (rawUrl.isEmpty() || rawUrl.length() > 8192) {
            return SearchKnowledgeTool.error("无效的 URL");
        }
        try {
            URI uri = URI.create(rawUrl);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return SearchKnowledgeTool.error("仅支持 http/https 网页地址");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return SearchKnowledgeTool.error("URL 缺少主机名");
            }
            if (uri.getUserInfo() != null) {
                return SearchKnowledgeTool.error("URL 不能包含用户名或密码");
            }
        } catch (Exception e) {
            return SearchKnowledgeTool.error("无效的 URL");
        }

        try {
            DeepSeekWebClient.FetchResult result = webClient.fetch(rawUrl);
            String title = result != null && result.getTitle() != null ? result.getTitle() : "";
            String content = result != null && result.getContent() != null ? result.getContent() : "";
            int maxChars = Math.max(200, config.getWebSearch().getMaxContentChars());
            if (content.length() > maxChars) {
                content = content.substring(0, maxChars) + "…";
            }
            JsonObject response = new JsonObject();
            response.addProperty("url", rawUrl);
            response.addProperty("title", title);
            response.addProperty("content", content);
            return response.toString();
        } catch (DeepSeekWebClient.WebClientException e) {
            log.warn("fetch_url failed: {}", e.getMessage());
            return SearchKnowledgeTool.error(e.getMessage());
        } catch (Exception e) {
            log.warn("fetch_url failed: {}", e.getMessage());
            return SearchKnowledgeTool.error("网页抓取失败：" + e.getMessage());
        }
    }
}
