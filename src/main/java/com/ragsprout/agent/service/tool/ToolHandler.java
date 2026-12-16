package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.model.ToolDefinition;

public interface ToolHandler {
    ToolDefinition getDefinition();
    String execute(JsonObject arguments);
}
