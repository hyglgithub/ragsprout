package com.ragsprout.agent.service.tool;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.client.DeepSeekWebClient;
import com.ragsprout.agent.config.AgentConfig;
import com.ragsprout.agent.service.agent.SourceRegistry;
import com.ragsprout.agent.service.agent.ToolContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FetchUrlToolTest {

    @Mock
    private DeepSeekWebClient webClient;

    private AgentConfig config;
    private FetchUrlTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        config = new AgentConfig();
        config.getWebSearch().setMaxContentChars(400);
        tool = new FetchUrlTool(new ToolRegistry(), webClient, config);
        when(webClient.isConfigured()).thenReturn(true);
    }

    private static ToolContext ctx(boolean web) {
        return new ToolContext("q", List.of(), web, new SourceRegistry());
    }

    private static JsonObject args(String url) {
        JsonObject args = new JsonObject();
        args.addProperty("url", url);
        return args;
    }

    @Test
    void requiresWebSearchFlag() {
        assertTrue(tool.requiresWebSearch());
    }

    @Test
    void blockedWhenWebDisabled() {
        String result = tool.execute(args("https://example.com"), ctx(false));
        assertTrue(JsonParser.parseString(result).getAsJsonObject().get("error").getAsString().contains("未开启"));
        verifyNoInteractions(webClient);
    }

    @Test
    void rejectsInvalidOrUnsafeUrls() {
        for (String url : List.of("file:///C:/secret.txt", "ftp://example.com/a",
                "http://user:pass@example.com/a", "not a url", "http:///nohost")) {
            JsonObject error = JsonParser.parseString(tool.execute(args(url), ctx(true))).getAsJsonObject();
            assertTrue(error.has("error"), "expected error for " + url);
        }
        verify(webClient, never()).fetch(anyString());
    }

    @Test
    void fetchesAndTruncatesContent() {
        DeepSeekWebClient.FetchResult fetch = new DeepSeekWebClient.FetchResult();
        fetch.setTitle("标题");
        fetch.setContent("x".repeat(900));
        when(webClient.fetch("https://example.com/a")).thenReturn(fetch);

        JsonObject json = JsonParser.parseString(tool.execute(args("https://example.com/a"), ctx(true)))
                .getAsJsonObject();
        assertEquals("标题", json.get("title").getAsString());
        assertEquals("https://example.com/a", json.get("url").getAsString());
        String content = json.get("content").getAsString();
        assertTrue(content.length() <= 401);
        assertTrue(content.startsWith("xxx"));
    }

    @Test
    void clientErrorIsMappedToStructuredError() {
        when(webClient.fetch(anyString()))
                .thenThrow(new DeepSeekWebClient.WebClientException("网页抓取被安全策略拒绝", false));
        JsonObject json = JsonParser.parseString(tool.execute(args("https://example.com"), ctx(true)))
                .getAsJsonObject();
        assertEquals("网页抓取被安全策略拒绝", json.get("error").getAsString());
    }

    @Test
    void missingUrlReturnsError() {
        assertTrue(JsonParser.parseString(tool.execute(new JsonObject(), ctx(true)))
                .getAsJsonObject().has("error"));
    }

    @Test
    void invalidUrlTypeReturnsStructuredError() {
        JsonObject bad = new JsonObject();
        bad.add("url", new com.google.gson.JsonArray());
        JsonObject json = JsonParser.parseString(tool.execute(bad, ctx(true))).getAsJsonObject();
        assertEquals("url 参数格式无效", json.get("error").getAsString());
        verify(webClient, never()).fetch(anyString());
    }

}
