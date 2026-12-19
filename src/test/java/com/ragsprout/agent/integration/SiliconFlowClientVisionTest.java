package com.ragsprout.agent.integration;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SiliconFlowClientVisionTest {

    private HttpServer server;
    private SiliconFlowClient client;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final Deque<Integer> statusPlan = new ArrayDeque<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            attempts.incrementAndGet();
            Integer planned = statusPlan.poll();
            int status = planned == null ? 200 : planned;
            byte[] body = (status == 200
                    ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"标题：测试图片\\n描述：一张测试截图\"}}]}"
                    : "{\"message\":\"error-" + status + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        SiliconFlowProperties config = new SiliconFlowProperties();
        config.setApiKey("test-key");
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setRetryBaseDelayMs(1);
        config.setVisionModel("Qwen/Qwen3-VL-8B-Instruct");
        config.setVisionMaxTokens(777);
        client = new SiliconFlowClient(config);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void visionSendsImageAndTextContentAndReturnsMessage() {
        String content = client.vision("system prompt", "user prompt",
                "data:image/png;base64,AAAA", null);

        assertEquals("标题：测试图片\n描述：一张测试截图", content);
        assertEquals("/chat/completions", lastPath.get());
        JsonObject request = JsonParser.parseString(lastBody.get()).getAsJsonObject();
        assertEquals("Qwen/Qwen3-VL-8B-Instruct", request.get("model").getAsString());
        assertEquals(777, request.get("max_tokens").getAsInt());
        var messages = request.getAsJsonArray("messages");
        assertEquals(2, messages.size());
        assertEquals("system", messages.get(0).getAsJsonObject().get("role").getAsString());
        JsonObject user = messages.get(1).getAsJsonObject();
        assertEquals("user", user.get("role").getAsString());
        var parts = user.getAsJsonArray("content");
        JsonObject image = parts.get(0).getAsJsonObject();
        assertEquals("image_url", image.get("type").getAsString());
        assertEquals("data:image/png;base64,AAAA",
                image.getAsJsonObject("image_url").get("url").getAsString());
        JsonObject text = parts.get(1).getAsJsonObject();
        assertEquals("text", text.get("type").getAsString());
        assertEquals("user prompt", text.get("text").getAsString());
    }

    @Test
    void visionRetriesTransientFailure() {
        statusPlan.add(500);

        String content = client.vision(null, "prompt", "data:image/png;base64,AAAA", null);

        assertTrue(content.startsWith("标题："));
        assertEquals(2, attempts.get());
    }

    @Test
    void visionFailsFastOnUnauthorized() {
        statusPlan.add(401);

        assertThrows(RagException.class,
                () -> client.vision(null, "prompt", "data:image/png;base64,AAAA", null));

        assertEquals(1, attempts.get());
    }
}
