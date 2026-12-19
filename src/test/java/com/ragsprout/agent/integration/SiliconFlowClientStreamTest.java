package com.ragsprout.agent.integration;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SiliconFlowClientStreamTest {

    private static final String DEFAULT_STREAM_BODY =
            "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
            + "data: [DONE]\n\n";

    private HttpServer server;
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>();
    private final AtomicReference<String> streamBody = new AtomicReference<>(DEFAULT_STREAM_BODY);
    private final java.util.Deque<Integer> statusPlan = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
    private SiliconFlowClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            attempts.incrementAndGet();
            Integer planned = statusPlan.poll();
            if (planned != null && planned != 200) {
                byte[] err = ("{\"message\":\"error-" + planned + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(planned, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            byte[] body = streamBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SiliconFlowProperties config = new SiliconFlowProperties();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setChatModel("test-model");
        config.setRetryBaseDelayMs(1);
        client = new SiliconFlowClient(config);
    }

    private void planStatuses(int... statuses) {
        for (int status : statuses) {
            statusPlan.add(status);
        }
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private CollectingCallback collect() {
        return new CollectingCallback();
    }

    private JsonObject lastRequest() {
        return JsonParser.parseString(lastRequestBody.get()).getAsJsonObject();
    }

    @Test
    void thinkingRequestUsesLargerTokenBudget() {
        CollectingCallback callback = collect();

        client.streamChat("system", "question", true, callback);

        assertNull(callback.error);
        assertTrue(callback.completed);
        assertEquals("hi", callback.content.toString());
        JsonObject body = lastRequest();
        assertEquals(8192, body.get("max_tokens").getAsInt());
        assertTrue(body.get("enable_thinking").getAsBoolean());
    }

    @Test
    void nonThinkingRequestUsesDefaultTokenBudget() {
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNull(callback.error);
        assertTrue(callback.completed);
        JsonObject body = lastRequest();
        assertEquals(2048, body.get("max_tokens").getAsInt());
        assertFalse(body.get("enable_thinking").getAsBoolean());
    }

    @Test
    void streamChatRequestsUsageStats() {
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        JsonObject body = lastRequest();
        assertTrue(body.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    void streamChatReportsUsageFromFinalChunk() {
        streamBody.set("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":232}}\n\n"
                + "data: [DONE]\n\n");
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertTrue(callback.completed);
        assertEquals("hi", callback.content.toString());
        assertEquals(9, callback.promptTokens);
        assertEquals(232, callback.completionTokens);
    }

    @Test
    void streamChatWithMessagesRequestsUsageAndReportsIt() {
        streamBody.set("data: {\"choices\":[{\"delta\":{\"content\":\"final\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":34}}\n\n"
                + "data: [DONE]\n\n");
        CollectingCallback callback = collect();

        client.streamChatWithMessages("system", java.util.List.of(new JsonObject()), "test-model", callback);

        JsonObject body = lastRequest();
        assertTrue(body.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
        assertTrue(callback.completed);
        assertEquals("final", callback.content.toString());
        assertEquals(12, callback.promptTokens);
        assertEquals(34, callback.completionTokens);
    }

    @Test
    void streamChatRetriesRateLimitBeforeAnyOutput() {
        planStatuses(429, 200);
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNull(callback.error);
        assertTrue(callback.completed);
        assertEquals("hi", callback.content.toString());
        assertEquals(2, attempts.get());
    }

    @Test
    void streamChatRetriesServerErrorBeforeAnyOutput() {
        planStatuses(503, 200);
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNull(callback.error);
        assertTrue(callback.completed);
        assertEquals(2, attempts.get());
    }

    @Test
    void streamChatDoesNotRetryUnauthorized() {
        planStatuses(401, 200);
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNotNull(callback.error);
        assertEquals(1, attempts.get());
    }

    @Test
    void streamChatDoesNotRetryAfterTokensEmitted() {
        // 200 but the stream ends without [DONE] after one token: retrying would duplicate content
        streamBody.set("data: {\"choices\":[{\"delta\":{\"content\":\"part\"}}]}\n\n");
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNotNull(callback.error);
        assertEquals("part", callback.content.toString());
        assertEquals(1, attempts.get());
    }

    @Test
    void streamChatWithMessagesRetriesBeforeOutput() {
        planStatuses(502, 200);
        CollectingCallback callback = collect();

        client.streamChatWithMessages("system", java.util.List.of(new JsonObject()), "test-model", callback);

        assertNull(callback.error);
        assertTrue(callback.completed);
        assertEquals("hi", callback.content.toString());
        assertEquals(2, attempts.get());
    }

    @Test
    void streamChatGivesUpAfterRetriesExhausted() {
        planStatuses(500, 500, 500, 500);
        CollectingCallback callback = collect();

        client.streamChat("system", "question", false, callback);

        assertNotNull(callback.error);
        assertFalse(callback.completed);
        assertEquals(4, attempts.get());
    }

    private static class CollectingCallback implements SiliconFlowClient.StreamCallback {
        final StringBuilder content = new StringBuilder();
        boolean completed;
        Exception error;
        int promptTokens;
        int completionTokens;

        @Override
        public void onToken(String token) {
            content.append(token);
        }

        @Override
        public void onComplete(String fullContent, int promptTokens, int completionTokens) {
            this.completed = true;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
        }

        @Override
        public void onError(Exception e, String partialContent) {
            this.error = e;
        }
    }
}
