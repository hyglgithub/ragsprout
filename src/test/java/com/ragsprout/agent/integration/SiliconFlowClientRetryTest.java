package com.ragsprout.agent.integration;

import com.google.gson.JsonObject;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SiliconFlowClientRetryTest {

    private static final String CHAT_OK = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
    private static final String EMBED_OK = "{\"data\":[{\"embedding\":[0.1,0.2]}]}";

    private HttpServer server;
    private SiliconFlowClient client;
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private final Map<String, Queue<Integer>> statusPlans = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            int attempt = attempts.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            Queue<Integer> plan = statusPlans.get(path);
            int status = (plan != null && !plan.isEmpty()) ? plan.poll() : 200;

            byte[] body;
            if (status == 200) {
                body = (path.contains("embeddings") ? EMBED_OK : CHAT_OK).getBytes(StandardCharsets.UTF_8);
            } else {
                body = ("{\"message\":\"error-" + status + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SiliconFlowProperties config = new SiliconFlowProperties();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setChatModel("test-model");
        config.setEmbeddingModel("test-embed");
        config.setRetryBaseDelayMs(1);
        client = new SiliconFlowClient(config);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void plan(String path, int... statuses) {
        Deque<Integer> queue = new ArrayDeque<>();
        for (int status : statuses) {
            queue.add(status);
        }
        statusPlans.put(path, queue);
    }

    private int attempts(String path) {
        AtomicInteger count = attempts.get(path);
        return count == null ? 0 : count.get();
    }

    @Test
    void chatWithModelRetriesTransientServerError() {
        plan("/chat/completions", 500, 200);

        String result = client.chat("system", "hi", "small-model");

        assertEquals("hello", result);
        assertEquals(2, attempts("/chat/completions"));
    }

    @Test
    void chatWithModelRetriesTooManyRequests() {
        plan("/chat/completions", 429, 200);

        String result = client.chat("system", "hi", "small-model");

        assertEquals("hello", result);
        assertEquals(2, attempts("/chat/completions"));
    }

    @Test
    void chatDoesNotRetryUnauthorized() {
        plan("/chat/completions", 401, 200);

        assertThrows(RagException.class, () -> client.chat("system", "hi"));

        assertEquals(1, attempts("/chat/completions"));
    }

    @Test
    void chatWithModelDoesNotRetryBadRequest() {
        plan("/chat/completions", 400, 200);

        assertThrows(RagException.class, () -> client.chat("system", "hi", "small-model"));

        assertEquals(1, attempts("/chat/completions"));
    }

    @Test
    void chatWithMessagesRetriesTransientServerError() {
        plan("/chat/completions", 503, 200);

        String result = client.chatWithMessages("system", java.util.List.of(new JsonObject()), "small-model");

        assertEquals("hello", result);
        assertEquals(2, attempts("/chat/completions"));
    }

    @Test
    void chatWithToolsRetriesTransientServerError() {
        plan("/chat/completions", 502, 200);

        JsonObject result = client.chatWithTools("system", "hi", new com.google.gson.JsonArray(), "small-model");

        assertNotNull(result.getAsJsonArray("choices"));
        assertEquals(2, attempts("/chat/completions"));
    }

    @Test
    void embedDoesNotRetryBadRequest() {
        plan("/embeddings", 400, 200);

        assertThrows(RagException.class, () -> client.embed(java.util.List.of("text")));

        assertEquals(1, attempts("/embeddings"));
    }
}
