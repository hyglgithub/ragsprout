package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.model.ToolDefinition;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryAgentFilterTest {

    private static ToolHandler tool(String name, boolean agentOnly, boolean legacyOnly, boolean web) {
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
            public boolean agentOnly() {
                return agentOnly;
            }

            @Override
            public boolean legacyOnly() {
                return legacyOnly;
            }

            @Override
            public boolean requiresWebSearch() {
                return web;
            }
        };
    }

    private static boolean contains(JsonArray defs, String name) {
        for (int i = 0; i < defs.size(); i++) {
            if (name.equals(defs.get(i).getAsJsonObject()
                    .getAsJsonObject("function").get("name").getAsString())) {
                return true;
            }
        }
        return false;
    }

    @Test
    void agentDefinitionsExcludeLegacyAndGateWebTools() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool("search_knowledge", true, false, false));
        registry.register(tool("getOrderStatus", false, false, false));
        registry.register(tool("searchKnowledgeBase", false, true, false));
        registry.register(tool("web_search", true, false, true));
        registry.register(tool("fetch_url", true, false, true));

        JsonArray noWeb = registry.getToolDefinitionsForAgent(false);
        assertTrue(contains(noWeb, "search_knowledge"));
        assertTrue(contains(noWeb, "getOrderStatus"));
        assertFalse(contains(noWeb, "web_search"));
        assertFalse(contains(noWeb, "fetch_url"));
        assertFalse(contains(noWeb, "searchKnowledgeBase"));

        JsonArray withWeb = registry.getToolDefinitionsForAgent(true);
        assertTrue(contains(withWeb, "web_search"));
        assertTrue(contains(withWeb, "fetch_url"));
        assertFalse(contains(withWeb, "searchKnowledgeBase"));
    }

    @Test
    void legacyDefinitionsExcludeAgentOnlyTools() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool("search_knowledge", true, false, false));
        registry.register(tool("web_search", true, false, true));
        registry.register(tool("getOrderStatus", false, false, false));
        registry.register(tool("searchKnowledgeBase", false, true, false));

        JsonArray legacy = registry.getToolDefinitions();
        assertTrue(contains(legacy, "getOrderStatus"));
        assertTrue(contains(legacy, "searchKnowledgeBase"));
        assertFalse(contains(legacy, "search_knowledge"));
        assertFalse(contains(legacy, "web_search"));
        assertEquals(2, registry.getAllHandlers().size());
    }
}
