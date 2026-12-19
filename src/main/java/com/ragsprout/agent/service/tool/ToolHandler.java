package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.service.agent.ToolContext;

public interface ToolHandler {
    ToolDefinition getDefinition();

    String execute(JsonObject arguments);

    /**
     * 带请求上下文的执行入口。默认忽略上下文，兼容只读的无上下文工具。
     */
    default String execute(JsonObject arguments, ToolContext context) {
        return execute(arguments);
    }

    /** 是否属于联网工具（web_search / fetch_url）；仅在请求 search=true 时注册与允许执行 */
    default boolean requiresWebSearch() {
        return false;
    }

    /** 旧链路专用工具（例如旧的嵌套 RAG 总结工具），不允许在 agent 定义中出现 */
    default boolean legacyOnly() {
        return false;
    }

    /** 新 agent 工具：不出现在旧 FunctionCallService 的工具定义/可用列表中 */
    default boolean agentOnly() {
        return false;
    }
}
