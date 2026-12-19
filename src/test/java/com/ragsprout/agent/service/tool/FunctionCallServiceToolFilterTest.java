package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.ToolConfig;
import com.ragsprout.agent.model.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FunctionCallServiceToolFilterTest {

    @Test
    void legacyExecuteToolRejectsAgentOnlyTools() {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger calls = new AtomicInteger();
        registry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("search_knowledge", "agent only", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                calls.incrementAndGet();
                return "{}";
            }

            @Override
            public boolean agentOnly() {
                return true;
            }
        });
        FunctionCallService service = new FunctionCallService(
                mock(SiliconFlowClient.class), registry, new ToolConfig());
        Object result = ReflectionTestUtils.invokeMethod(
                service, "executeTool", "search_knowledge", "{}");
        assertTrue(String.valueOf(result).contains("工具不可用"));
        assertEquals(0, calls.get());
    }
}
