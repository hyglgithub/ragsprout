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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebSearchToolTest {

    @Mock
    private DeepSeekWebClient webClient;

    private AgentConfig config;
    private WebSearchTool tool;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        config = new AgentConfig();
        config.setToolResultMaxChars(2000);
        tool = new WebSearchTool(new ToolRegistry(), webClient, config);
        when(webClient.isConfigured()).thenReturn(true);
    }

    private static ToolContext ctx(boolean web, String question) {
        return new ToolContext(question, List.of(), web, new SourceRegistry());
    }

    private static DeepSeekWebClient.SearchItem item(String title, String url, String summary) {
        DeepSeekWebClient.SearchItem item = new DeepSeekWebClient.SearchItem();
        item.setTitle(title);
        item.setUrl(url);
        item.setSnippet("snippet-" + title);
        item.setSummary(summary);
        item.setSiteName("站点");
        item.setSiteIcon("https://example.com/icon.png");
        item.setDate("2026-12-18T00:00:00Z");
        item.setRerankScore(2.1);
        return item;
    }

    @Test
    void requiresWebSearchFlag() {
        assertTrue(tool.requiresWebSearch());
        assertTrue(tool.agentOnly());
    }

    @Test
    void blockedWhenWebSearchDisabledInContext() {
        String result = tool.execute(JsonParser.parseString("{\"query\":\"新闻\"}").getAsJsonObject(), ctx(false, "q"));
        assertTrue(JsonParser.parseString(result).getAsJsonObject().get("error").getAsString().contains("未开启"));
        String resultWithoutContext = tool.execute(JsonParser.parseString("{\"query\":\"新闻\"}").getAsJsonObject());
        assertTrue(JsonParser.parseString(resultWithoutContext).getAsJsonObject().has("error"));
        verifyNoInteractions(webClient);
    }

    @Test
    void missingConfigReturnsStructuredError() {
        when(webClient.isConfigured()).thenReturn(false);
        String result = tool.execute(JsonParser.parseString("{\"query\":\"新闻\"}").getAsJsonObject(), ctx(true, "q"));
        assertEquals("联网搜索未配置", JsonParser.parseString(result).getAsJsonObject().get("error").getAsString());
        verify(webClient, never()).search(anyString(), anyInt(), any());
    }

    @Test
    void callsClientWithDefaultAndClampedCountAndPassesOriginalQuestion() {
        when(webClient.search(eq("AI 新闻"), eq(5), eq("今天 AI 有什么新闻")))
                .thenReturn(List.of(item("新闻1", "https://example.com/1", "摘要1")));
        String result = tool.execute(
                JsonParser.parseString("{\"query\":\"AI 新闻\"}").getAsJsonObject(),
                ctx(true, "今天 AI 有什么新闻"));
        JsonObject json = JsonParser.parseString(result).getAsJsonObject();
        assertEquals("AI 新闻", json.get("query").getAsString());
        JsonObject first = json.getAsJsonArray("results").get(0).getAsJsonObject();
        assertEquals("新闻1", first.get("title").getAsString());
        assertEquals("https://example.com/1", first.get("url").getAsString());
        assertEquals("摘要1", first.get("summary").getAsString());
        assertEquals("snippet-新闻1", first.get("snippet").getAsString());
        assertEquals("站点", first.get("site_name").getAsString());
        assertEquals("https://example.com/icon.png", first.get("site_icon").getAsString());
        assertEquals(2.1, first.get("rerank_score").getAsDouble());

        when(webClient.search(eq("AI 新闻"), eq(10), any())).thenReturn(List.of());
        tool.execute(JsonParser.parseString("{\"query\":\"AI 新闻\",\"count\":99}").getAsJsonObject(), ctx(true, "q"));
        verify(webClient).search(eq("AI 新闻"), eq(10), any());
    }

    @Test
    void emptyResultsReturnEmptyArray() {
        when(webClient.search(anyString(), anyInt(), any())).thenReturn(List.of());
        String result = tool.execute(JsonParser.parseString("{\"query\":\"zzz\"}").getAsJsonObject(), ctx(true, "q"));
        JsonObject json = JsonParser.parseString(result).getAsJsonObject();
        assertEquals(0, json.getAsJsonArray("results").size());
        assertFalse(json.has("error"));
    }

    @Test
    void trimsSummariesToStayWithinToolResultLimit() {
        config.setToolResultMaxChars(700);
        String longSummary = "长".repeat(800);
        when(webClient.search(anyString(), anyInt(), any())).thenReturn(List.of(
                item("a", "https://example.com/a", longSummary),
                item("b", "https://example.com/b", longSummary),
                item("c", "https://example.com/c", longSummary)));
        String result = tool.execute(JsonParser.parseString("{\"query\":\"q\"}").getAsJsonObject(), ctx(true, "q"));
        assertTrue(result.length() <= 700, "result length " + result.length());
        JsonObject json = JsonParser.parseString(result).getAsJsonObject();
        assertEquals(3, json.getAsJsonArray("results").size());
    }

    @Test
    void clientExceptionIsMappedToError() {
        when(webClient.search(anyString(), anyInt(), any()))
                .thenThrow(new DeepSeekWebClient.WebClientException("联网搜索额度不足", false));
        String result = tool.execute(JsonParser.parseString("{\"query\":\"q\"}").getAsJsonObject(), ctx(true, "q"));
        assertEquals("联网搜索额度不足", JsonParser.parseString(result).getAsJsonObject().get("error").getAsString());
    }

    @Test
    void missingOrBlankQueryReturnsError() {
        assertTrue(JsonParser.parseString(tool.execute(new JsonObject(), ctx(true, "q")))
                .getAsJsonObject().has("error"));
        assertTrue(JsonParser.parseString(tool.execute(
                        JsonParser.parseString("{\"query\":\"  \"}").getAsJsonObject(), ctx(true, "q")))
                .getAsJsonObject().has("error"));
    }

    @Test
    void invalidQueryTypeReturnsStructuredError() {
        String result = tool.execute(
                JsonParser.parseString("{\"query\":{\"q\":1}}").getAsJsonObject(), ctx(true, "q"));
        assertEquals("query 参数格式无效", JsonParser.parseString(result).getAsJsonObject().get("error").getAsString());
        verify(webClient, never()).search(anyString(), anyInt(), any());
    }

}
