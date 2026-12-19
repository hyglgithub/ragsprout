package com.ragsprout.agent.core.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.domain.ToolDefinition;
import com.ragsprout.agent.core.SourceRegistry;
import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.tool.ToolHandler;
import com.ragsprout.agent.tool.ToolRegistry;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.TextContent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PiToolCatalogTest {

    private static ToolHandler handler(String name, String result, boolean web, String category,
                                       boolean readOnly) {
        return new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition(name, "desc-" + name,
                        new com.google.gson.JsonParser().parse("{\"type\":\"object\"}").getAsJsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return result;
            }

            @Override
            public boolean requiresWebSearch() {
                return web;
            }

            @Override
            public String category() {
                return category;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }
        };
    }

    private static RagService.StreamCallback noopListener() {
        return new RagService.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(com.ragsprout.agent.domain.RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
            }
        };
    }

    @Test
    void buildsNativePiToolsWithMetadataAndStructuredDetails() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(handler("search_knowledge", "{\"results\":[]}", false, "knowledge", true));
        registry.register(handler("web_search", "{\"results\":[]}", true, "web", true));
        registry.register(handler("getOrderStatus", "{\"status\":\"ok\"}", false, "business", false));
        PiToolCatalog catalog = new PiToolCatalog(registry);
        ToolContext context = new ToolContext("q", List.of(), false, new SourceRegistry());

        List<PiTool> tools = catalog.buildRequestTools(context, noopListener(), 2000);

        assertEquals(3, tools.size());
        assertEquals(1, PiToolCatalog.webToolNames(tools).size(), "only web_search is a web tool");
        assertTrue(PiToolCatalog.webToolNames(tools).contains("web_search"));
        PiTool web = tools.stream().filter(t -> "web_search".equals(t.name())).findFirst().orElseThrow();
        PiTool order = tools.stream().filter(t -> "getOrderStatus".equals(t.name())).findFirst().orElseThrow();
        PiTool knowledge = tools.stream().filter(t -> "search_knowledge".equals(t.name())).findFirst().orElseThrow();
        assertTrue(web.requiresWebSearch());
        assertEquals("web", web.category());
        assertEquals("business", order.category());
        assertFalse(order.readOnly(), "adapter must expose handler readOnly metadata");
        assertEquals("knowledge", knowledge.category());

        // forged web call when search=false must be rejected without invoking the handler
        var blocked = web.execute("c1", Map.of("query", "x"), new AbortSignal());
        assertInstanceOf(Map.class, blocked.details());
        assertTrue(((Map<?, ?>) blocked.details()).get("error").toString().contains("联网搜索未开启"));
        assertTrue(((TextContent) blocked.content().get(0)).text().contains("联网搜索未开启"));

        var ok = order.execute("c2", Map.of("orderId", "1"), new AbortSignal());
        Map<?, ?> details = (Map<?, ?>) ok.details();
        assertEquals("{\"status\":\"ok\"}", details.get("raw"));
        assertEquals("getOrderStatus", details.get("tool"));
        assertNotNull(details.get("durationMs"));
    }

    @Test
    void truncatesToolResultAtMaxChars() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(handler("getOrderStatus", "x".repeat(500), false, "business", true));
        PiToolCatalog catalog = new PiToolCatalog(registry);
        ToolContext context = new ToolContext("q", List.of(), false, new SourceRegistry());
        PiTool tool = catalog.buildRequestTools(context, noopListener(), 50).get(0);
        var result = tool.execute("c1", Map.of(), new AbortSignal());
        assertTrue(((TextContent) result.content().get(0)).text().length() <= 50);
        assertEquals("x".repeat(500), ((Map<?, ?>) result.details()).get("raw"));
    }

}
