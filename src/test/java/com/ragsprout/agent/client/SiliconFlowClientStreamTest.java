package com.ragsprout.agent.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.SiliconFlowConfig;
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
    private SiliconFlowClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = streamBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SiliconFlowConfig config = new SiliconFlowConfig();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setChatModel("test-model");
        client = new SiliconFlowClient(config);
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
