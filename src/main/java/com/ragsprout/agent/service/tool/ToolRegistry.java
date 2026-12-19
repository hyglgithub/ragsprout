package com.ragsprout.agent.service.tool;

import com.google.gson.JsonArray;
import com.ragsprout.agent.model.ToolDefinition;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Component
public class ToolRegistry {

    private final Map<String, ToolHandler> handlers = new LinkedHashMap<>();

    public void register(ToolHandler handler) {
        handlers.put(handler.getDefinition().getName(), handler);
        log.info("Registered tool: {}", handler.getDefinition().getName());
    }

    public ToolHandler getHandler(String name) {
        return handlers.get(name);
    }

    /** 旧链路可用工具（不包含仅 agent 使用的新工具） */
    public Collection<ToolHandler> getAllHandlers() {
        return handlers.values().stream()
                .filter(handler -> !handler.agentOnly())
                .collect(Collectors.toList());
    }

    /** 旧链路工具定义（固定两轮 FunctionCallService 使用） */
    public JsonArray getToolDefinitions() {
        JsonArray tools = new JsonArray();
        for (ToolHandler handler : getAllHandlers()) {
            tools.add(handler.getDefinition().toJson());
        }
        return tools;
    }

    /**
     * 当前 agent 请求可用的工具定义：排除旧链路专用工具；
     * webEnabled=false 时严格排除所有需要联网的工具（web_search / fetch_url）。
     */
    public List<ToolHandler> getAgentHandlers(boolean webEnabled) {
        return handlers.values().stream()
                .filter(handler -> !handler.legacyOnly())
                .filter(handler -> webEnabled || !handler.requiresWebSearch())
                .collect(Collectors.toList());
    }

    public JsonArray getToolDefinitionsForAgent(boolean webEnabled) {
        JsonArray tools = new JsonArray();
        for (ToolHandler handler : getAgentHandlers(webEnabled)) {
            tools.add(handler.getDefinition().toJson());
        }
        return tools;
    }
}
