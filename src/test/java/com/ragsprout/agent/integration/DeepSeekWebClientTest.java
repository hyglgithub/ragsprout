package com.ragsprout.agent.integration;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.AgentProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekWebClientTest {

    private HttpServer server;
    private AgentProperties config;

    @BeforeEach
    void setUp() throws Exception {
        config = new AgentProperties();
        config.getWebSearch().setTimeoutMs(3000);
        config.getWebSearch().setRetryBaseDelayMs(1);
        config.getWebSearch().setMaxRetries(3);
        config.getWebSearch().getDeepseek().setApiKey("test-deepseek-key");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        config.getWebSearch().getDeepseek().setBaseUrl(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    void searchSendsExpectedRequestBodyAndMapsResults() {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        AtomicReference<String> receivedPath = new AtomicReference<>();
        server.createContext("/v1/tools/search", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedPath.set(exchange.getRequestURI().getPath());
            respond(exchange, 200, """
                    {"results":[{
                      "rerank_score":2.4,
                      "title":"DeepSeek V4",
                      "url":"https://example.com/v4",
                      "snippet":"short snippet",
                      "summary":"long summary for model",
                      "content":"",
                      "site_name":"Example",
                      "site_icon":"https://example.com/icon.png",
                      "date":"2026-06-01T00:00:00+00:00",
                      "authority":3
                    }]}
                    """);
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        List<DeepSeekWebClient.SearchItem> results = client.search("DeepSeek V4", 5, "今天有什么新闻");

        assertEquals(1, results.size());
        DeepSeekWebClient.SearchItem item = results.get(0);
        assertEquals("DeepSeek V4", item.getTitle());
        assertEquals("https://example.com/v4", item.getUrl());
        assertEquals("short snippet", item.getSnippet());
        assertEquals("long summary for model", item.getSummary());
        assertEquals("Example", item.getSiteName());
        assertEquals("https://example.com/icon.png", item.getSiteIcon());
        assertEquals("2026-06-01T00:00:00+00:00", item.getDate());
        assertEquals(2.4, item.getRerankScore());
        assertEquals(3, item.getAuthority());
        assertEquals("Bearer test-deepseek-key", receivedAuth.get());
        assertEquals("/v1/tools/search", receivedPath.get());
        JsonObject body = JsonParser.parseString(receivedBody.get()).getAsJsonObject();
        assertEquals("DeepSeek V4", body.get("query").getAsString());
        assertEquals(5, body.get("count").getAsInt());
        assertEquals("今天有什么新闻", body.get("ori_question").getAsString());
        assertFalse(body.get("need_content").getAsBoolean());
    }

    @Test
    void emptyResultsReturnEmptyList() {
        server.createContext("/v1/tools/search", exchange -> respond(exchange, 200, "{\"results\":[]}"));
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);
        assertTrue(client.search("nothing", 5, null).isEmpty());
    }

    @Test
    void retriesOn5xxBeforeSucceeding() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/tools/search", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                respond(exchange, 500, "{\"error\":{\"message\":\"boom\"}}");
            } else {
                respond(exchange, 200, "{\"results\":[{\"title\":\"ok\",\"url\":\"https://a.com\"}]}");
            }
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        List<DeepSeekWebClient.SearchItem> results = client.search("q", 5, null);

        assertEquals(2, attempts.get());
        assertEquals("ok", results.get(0).getTitle());
    }

    @Test
    void retriesOn429BeforeSucceeding() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/tools/search", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                respond(exchange, 429, "{\"error\":{\"message\":\"too many requests\"}}");
            } else {
                respond(exchange, 200, "{\"results\":[{\"title\":\"ok\",\"url\":\"https://a.com\"}]}");
            }
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        List<DeepSeekWebClient.SearchItem> results = client.search("q", 5, null);

        assertEquals(2, attempts.get());
        assertEquals("ok", results.get(0).getTitle());
    }

    @Test
    void retriesOn408BeforeSucceeding() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/tools/search", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                respond(exchange, 408, "{\"error\":{\"message\":\"request timeout\"}}");
            } else {
                respond(exchange, 200, "{\"results\":[{\"title\":\"ok\",\"url\":\"https://a.com\"}]}");
            }
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        List<DeepSeekWebClient.SearchItem> results = client.search("q", 5, null);

        assertEquals(2, attempts.get());
        assertEquals("ok", results.get(0).getTitle());
    }

    @Test
    void retriesExhaustedReturnsFriendlyMessage() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/tools/search", exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 503, "{\"error\":{\"message\":\"unavailable\"}}");
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        DeepSeekWebClient.WebClientException error = assertThrows(
                DeepSeekWebClient.WebClientException.class, () -> client.search("q", 5, null));
        assertEquals(4, attempts.get());
        assertTrue(error.getMessage().contains("暂时不可用"));
    }

    @Test
    void quotaExceededIsMappedAndNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/tools/search", exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 402, "{\"error\":{\"message\":\"Insufficient Balance\"}}");
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        DeepSeekWebClient.WebClientException error = assertThrows(
                DeepSeekWebClient.WebClientException.class, () -> client.search("q", 5, null));
        assertEquals(1, attempts.get());
        assertEquals("联网搜索额度不足", error.getMessage());
        assertFalse(error.isRetryable());
    }

    @Test
    void missingApiKeyFailsBeforeAnyHttpCall() {
        config.getWebSearch().getDeepseek().setApiKey("  ");
        DeepSeekWebClient client = new DeepSeekWebClient(config);
        assertFalse(client.isConfigured());
        DeepSeekWebClient.WebClientException error = assertThrows(
                DeepSeekWebClient.WebClientException.class, () -> client.search("q", 5, null));
        assertEquals("联网搜索未配置", error.getMessage());
    }

    @Test
    void fetchSendsUrlAndMapsTitleAndContent() {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        server.createContext("/v1/tools/fetch", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"title\":\"Example article\",\"content\":\"# Example\\n\\nBody\"}");
        });
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        DeepSeekWebClient.FetchResult result = client.fetch("https://example.com/article");

        assertEquals("Example article", result.getTitle());
        assertEquals("# Example\n\nBody", result.getContent());
        JsonObject body = JsonParser.parseString(receivedBody.get()).getAsJsonObject();
        assertEquals("https://example.com/article", body.get("url").getAsString());
    }

    @Test
    void fetchSecurityRejectionIsMapped() {
        server.createContext("/v1/tools/fetch", exchange -> respond(exchange, 403,
                "{\"error\":{\"message\":\"rejected by security policy\"}}"));
        server.start();
        DeepSeekWebClient client = new DeepSeekWebClient(config);

        DeepSeekWebClient.WebClientException error = assertThrows(
                DeepSeekWebClient.WebClientException.class,
                () -> client.fetch("https://blocked.example.com"));
        assertEquals("网页抓取被安全策略拒绝", error.getMessage());
        assertFalse(error.isRetryable());
    }
}
