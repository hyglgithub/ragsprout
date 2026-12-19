package com.ragsprout.agent.tool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 领域工具注册表。
 *
 * <p>Spring 运行时自动收集容器中所有 {@link ToolHandler} Bean（新增工具只需实现接口并标注
 * {@code @Component}，无需手工注册）；{@link #register(ToolHandler)} 保留给测试或编程式扩展。</p>
 */
@Slf4j
@Component
public class ToolRegistry {

    private final Map<String, ToolHandler> handlers = new LinkedHashMap<>();

    /** 测试 / 编程式注册使用。 */
    public ToolRegistry() {
    }

    /** Spring 自动装配所有 ToolHandler Bean。 */
    @Autowired
    public ToolRegistry(List<ToolHandler> discoveredHandlers) {
        if (discoveredHandlers != null) {
            for (ToolHandler handler : discoveredHandlers) {
                register(handler);
            }
        }
    }

    public void register(ToolHandler handler) {
        if (handler == null || handler.getDefinition() == null
                || handler.getDefinition().getName() == null
                || handler.getDefinition().getName().isBlank()) {
            throw new IllegalArgumentException("ToolHandler 必须提供非空的工具名称");
        }
        handlers.put(handler.getDefinition().getName(), handler);
        log.info("Registered tool: {}", handler.getDefinition().getName());
    }

    public ToolHandler getHandler(String name) {
        return handlers.get(name);
    }

    /**
     * 当前请求可用的工具处理器：webEnabled=false 时排除需要联网的工具（web_search / fetch_url）。
     * Pi 核心在请求级再按 search 隐藏/拦截联网工具，不依赖任何全局可变状态。
     */
    public List<ToolHandler> getAgentHandlers(boolean webEnabled) {
        List<ToolHandler> result = new ArrayList<>();
        for (ToolHandler handler : handlers.values()) {
            if (webEnabled || !handler.requiresWebSearch()) {
                result.add(handler);
            }
        }
        return result;
    }
}
