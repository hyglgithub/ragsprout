package com.ragsprout.agent.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.domain.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {

    private static ToolHandler tool(String name, boolean web) {
        return new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition(name, "desc", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public boolean requiresWebSearch() {
                return web;
            }
        };
    }

    @Test
    void getAgentHandlersGatesWebToolsByRequestFlag() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool("search_knowledge", false));
        registry.register(tool("getOrderStatus", false));
        registry.register(tool("web_search", true));
        registry.register(tool("fetch_url", true));

        List<String> noWeb = registry.getAgentHandlers(false).stream()
                .map(h -> h.getDefinition().getName()).toList();
        assertTrue(noWeb.contains("search_knowledge"));
        assertTrue(noWeb.contains("getOrderStatus"));
        assertFalse(noWeb.contains("web_search"));
        assertFalse(noWeb.contains("fetch_url"));

        List<String> withWeb = registry.getAgentHandlers(true).stream()
                .map(h -> h.getDefinition().getName()).toList();
        assertTrue(withWeb.contains("web_search"));
        assertTrue(withWeb.contains("fetch_url"));
        assertEquals(4, withWeb.size());

        assertNotNull(registry.getHandler("getOrderStatus"));
        assertNull(registry.getHandler("missing"));
    }

    @Test
    void autoDiscoversBeansThroughListConstructor() {
        ToolHandler a = tool("search_knowledge", false);
        ToolHandler b = tool("web_search", true);
        ToolRegistry registry = new ToolRegistry(List.of(a, b));

        assertSame(a, registry.getHandler("search_knowledge"));
        assertSame(b, registry.getHandler("web_search"));
        assertEquals(1, registry.getAgentHandlers(false).size());
        assertEquals(2, registry.getAgentHandlers(true).size());
    }

    @Test
    void rejectsToolWithoutName() {
        ToolHandler nameless = new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("", "desc", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }
        };
        ToolRegistry registry = new ToolRegistry();
        assertThrows(IllegalArgumentException.class, () -> registry.register(nameless));
    }
}
