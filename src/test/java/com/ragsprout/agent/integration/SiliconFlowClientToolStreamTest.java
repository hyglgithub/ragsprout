package com.ragsprout.agent.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.domain.ToolCall;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SiliconFlowClientToolStreamTest {

    private HttpServer server;
    private SiliconFlowClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        SiliconFlowProperties config = new SiliconFlowProperties();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        config.setChatModel("test-chat-model");
        config.setStreamMaxTokens(2048);
        config.setThinkingMaxTokens(4096);
        config.setRetryBaseDelayMs(1);
        client = new SiliconFlowClient(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respondSse(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static JsonObject msg(String role, String content) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", role);
        msg.addProperty("content", content);
        return msg;
    }

    private static JsonArray tools() {
        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        JsonObject fn = new JsonObject();
        fn.addProperty("name", "search_knowledge");
        fn.addProperty("description", "d");
        fn.add("parameters", new JsonObject());
        tool.add("function", fn);
        JsonArray tools = new JsonArray();
        tools.add(tool);
        return tools;
    }

    @Test
    void accumulatesStreamedToolCallFragmentsReasoningAndUsage() {
        String sse = """
                data: {"choices":[{"delta":{"reasoning_content":"先想"}}]}

                data: {"choices":[{"delta":{"reasoning_content":"一下"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"search_knowledge","arguments":"{\\"qu"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ery\\":\\"退货\\"}"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"getOrderStatus","arguments":"{\\"orderId\\":\\"ORD-1\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":120,"completion_tokens":30}}

                data: [DONE]

                """;
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> receivedPath = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedPath.set(exchange.getRequestURI().getPath());
            respondSse(exchange, sse);
        });
        server.start();

        List<String> thinkingDeltas = new ArrayList<>();
        List<String> contentDeltas = new ArrayList<>();
        SiliconFlowClient.ToolStreamCallback callback = new SiliconFlowClient.ToolStreamCallback() {
            @Override
            public void onThinkingDelta(String thinking) {
                thinkingDeltas.add(thinking);
            }

            @Override
            public void onContentDelta(String token) {
                contentDeltas.add(token);
            }
        };

        SiliconFlowClient.ToolStreamResult result = client.streamChatWithTools(
                "sys", List.of(msg("user", "退货政策")), tools(), "test-model", true, callback);

        assertNull(result.getError());
        assertEquals("先想一下", result.getReasoning());
        assertEquals(List.of("先想", "一下"), thinkingDeltas);
        assertTrue(contentDeltas.isEmpty());
        assertEquals(2, result.getToolCalls().size());
        ToolCall first = result.getToolCalls().get(0);
        assertEquals("call_a", first.getId());
        assertEquals("search_knowledge", first.getFunctionName());
        assertEquals("{\"query\":\"退货\"}", first.getArguments());
        ToolCall second = result.getToolCalls().get(1);
        assertEquals("call_b", second.getId());
        assertEquals("getOrderStatus", second.getFunctionName());
        assertEquals("{\"orderId\":\"ORD-1\"}", second.getArguments());
        assertEquals(120, result.getPromptTokens());
        assertEquals(30, result.getCompletionTokens());

        assertEquals("/v1/chat/completions", receivedPath.get());
        JsonObject request = com.google.gson.JsonParser.parseString(requestBody.get()).getAsJsonObject();
        assertEquals("test-model", request.get("model").getAsString());
        assertTrue(request.get("stream").getAsBoolean());
        assertTrue(request.get("enable_thinking").getAsBoolean());
        assertEquals("auto", request.get("tool_choice").getAsString());
        assertTrue(request.get("tools").isJsonArray());
        assertTrue(request.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
        assertEquals(2, request.getAsJsonArray("messages").size());
        assertEquals("sys", request.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString());
        assertEquals("user", request.getAsJsonArray("messages").get(1).getAsJsonObject().get("role").getAsString());
    }

    @Test
    void accumulatesIdAndNameFragmentsAcrossChunks() {
        String sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_","type":"function","function":{"name":"search_"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"split","function":{"name":"knowledge","arguments":"{\\"q\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;
        server.createContext("/v1/chat/completions", exchange -> respondSse(exchange, sse));
        server.start();

        SiliconFlowClient.ToolStreamResult result = client.streamChatWithTools(
                "sys", List.of(msg("user", "q")), tools(), "m", false,
                new SiliconFlowClient.ToolStreamCallback() { });

        assertNull(result.getError());
        assertEquals(1, result.getToolCalls().size());
        ToolCall call = result.getToolCalls().get(0);
        assertEquals("call_split", call.getId());
        assertEquals("search_knowledge", call.getFunctionName());
        assertEquals("{\"q\":1}", call.getArguments());
    }

    @Test
    void streamsContentTokensAndCompletes() {
        String sse = """
                data: {"choices":[{"delta":{"content":"你"}}]}

                data: {"choices":[{"delta":{"content":"好"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":2}}

                data: [DONE]

                """;
        server.createContext("/v1/chat/completions", exchange -> respondSse(exchange, sse));
        server.start();

        List<String> tokens = new ArrayList<>();
        SiliconFlowClient.ToolStreamResult result = client.streamChatWithTools(
                "sys", List.of(msg("user", "hi")), null, "m", false,
                new SiliconFlowClient.ToolStreamCallback() {
                    @Override
                    public void onContentDelta(String token) {
                        tokens.add(token);
                    }
                });

        assertNull(result.getError());
        assertEquals(List.of("你", "好"), tokens);
        assertEquals("你好", result.getContent());
        assertTrue(result.getToolCalls().isEmpty());
        assertEquals(10, result.getPromptTokens());
        assertEquals(2, result.getCompletionTokens());
    }

    @Test
    void retriesTransientFailureBeforeAnyOutput() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                byte[] body = "{\"error\":\"busy\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            } else {
                respondSse(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n");
            }
        });
        server.start();

        SiliconFlowClient.ToolStreamResult result = client.streamChatWithTools(
                "sys", List.of(msg("user", "hi")), null, "m", false,
                new SiliconFlowClient.ToolStreamCallback() { });

        assertEquals(2, attempts.get());
        assertNull(result.getError());
        assertEquals("ok", result.getContent());
    }

    @Test
    void errorAfterOutputIsReturnedWithoutRetry() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            attempts.incrementAndGet();
            respondSse(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"部分\"}}]}\n\n");
        });
        server.start();

        List<String> tokens = new ArrayList<>();
        SiliconFlowClient.ToolStreamResult result = client.streamChatWithTools(
                "sys", List.of(msg("user", "hi")), null, "m", false,
                new SiliconFlowClient.ToolStreamCallback() {
                    @Override
                    public void onContentDelta(String token) {
                        tokens.add(token);
                    }
                });

        assertEquals(1, attempts.get());
        assertNotNull(result.getError());
        assertEquals(List.of("部分"), tokens);
        assertEquals("部分", result.getContent());
    }
}
