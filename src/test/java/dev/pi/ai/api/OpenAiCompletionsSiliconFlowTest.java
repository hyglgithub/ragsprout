package dev.pi.ai.api;

import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.Models;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.http.SseHttp;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompletionsSiliconFlowTest {

    private final OpenAiCompletions adapter = new OpenAiCompletions(new SseHttp());

    private static Model model(String provider, String baseUrl) {
        return Model.builder("Qwen/Qwen3-32B", "Qwen3", Models.API_OPENAI, provider, baseUrl)
                .reasoning(true).maxTokens(2048).build();
    }

    private static Context context() {
        return new Context("sys", List.of(), List.of());
    }

    @Test
    void siliconflowSendsEnableThinkingTrueWhenReasoningActive() {
        Map<String, Object> params = adapter.buildParams(
                model("siliconflow", "https://api.siliconflow.cn/v1"), context(),
                new StreamOptions().reasoning(StreamOptions.ThinkingLevel.MEDIUM).temperature(0.1));
        assertEquals(Boolean.TRUE, params.get("enable_thinking"));
        assertEquals("Qwen/Qwen3-32B", params.get("model"));
        assertEquals(2048L, ((Number) params.get("max_tokens")).longValue());
        assertEquals(0.1, params.get("temperature"));
    }

    @Test
    void siliconflowSendsEnableThinkingFalseWhenReasoningOffOrUnset() {
        Map<String, Object> off = adapter.buildParams(
                model("siliconflow", "https://api.siliconflow.cn/v1"), context(),
                new StreamOptions().reasoning(StreamOptions.ThinkingLevel.OFF));
        assertEquals(Boolean.FALSE, off.get("enable_thinking"));
        assertFalse(off.containsKey("reasoning_effort"));

        Map<String, Object> unset = adapter.buildParams(
                model("custom-provider", "https://api.siliconflow.cn/v1"), context(),
                new StreamOptions());
        assertEquals(Boolean.FALSE, unset.get("enable_thinking"));
    }

    @Test
    void nonSiliconFlowModelDoesNotReceiveEnableThinking() {
        Map<String, Object> params = adapter.buildParams(
                model("openai", "https://api.openai.com/v1"), context(),
                new StreamOptions().reasoning(StreamOptions.ThinkingLevel.HIGH));
        assertFalse(params.containsKey("enable_thinking"));
        assertEquals("high", params.get("reasoning_effort"));
    }
}
