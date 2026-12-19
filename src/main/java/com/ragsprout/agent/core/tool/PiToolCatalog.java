package com.ragsprout.agent.core.tool;

import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.tool.ToolHandler;
import com.ragsprout.agent.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Assembles the Pi-native tool list for one request from the Spring-managed
 * {@link ToolHandler} beans in {@link ToolRegistry}, adapting each handler to
 * the native {@link PiTool} ({@code dev.pi.agent.AgentTool}) contract through
 * {@link PiToolAdapter}.
 *
 * <p>Web tools stay in the runtime tool list so forged calls can be rejected
 * with the legacy error, while the runtime strips them from the model-visible
 * request when {@code search=false}.</p>
 */
@Slf4j
@Component
public class PiToolCatalog {

    private final ToolRegistry toolRegistry;

    public PiToolCatalog(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    public List<PiTool> buildRequestTools(ToolContext context, RagService.StreamCallback listener,
                                          int maxResultChars) {
        List<PiTool> tools = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (ToolHandler handler : toolRegistry.getAgentHandlers(true)) {
            PiTool tool = new PiToolAdapter(handler, context, listener, maxResultChars);
            if (names.add(tool.name())) {
                tools.add(tool);
            } else {
                log.warn("Duplicate Pi tool name '{}' ignored", tool.name());
            }
        }
        return tools;
    }

    public static Set<String> webToolNames(List<PiTool> tools) {
        Set<String> names = new LinkedHashSet<>();
        for (PiTool tool : tools) {
            if (tool.requiresWebSearch()) {
                names.add(tool.name());
            }
        }
        return names;
    }
}
