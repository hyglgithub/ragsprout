package com.ragsprout.agent.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.domain.ToolDefinition;
import com.ragsprout.agent.core.ToolContext;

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

    /** 工具分组标签（knowledge / business / web / system / general），写入步骤元数据并供 UI 分组。 */
    default String category() {
        return "general";
    }

    /** 只读工具可安全并行执行；有副作用的扩展工具应覆写为 false。 */
    default boolean readOnly() {
        return true;
    }

}
