package com.ragsprout.agent.integration;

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

class SiliconFlowClientTranscribeTest {

    private HttpServer server;
    private SiliconFlowClient client;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastContentType = new AtomicReference<>();
    private final AtomicReference<byte[]> lastBody = new AtomicReference<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final Deque<Integer> statusPlan = new ArrayDeque<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/audio/transcriptions", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastBody.set(exchange.getRequestBody().readAllBytes());
            attempts.incrementAndGet();
            Integer planned = statusPlan.poll();
            int status = planned == null ? 200 : planned;
            byte[] body = (status == 200
                    ? "{\"text\":\"你好世界\"}"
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
        client = new SiliconFlowClient(config);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void transcribeSendsMultipartRequestAndReturnsText() {
        byte[] audio = new byte[]{1, 2, 3, 4};

        String text = client.transcribe(audio, "recording.wav", null);

        assertEquals("你好世界", text);
        assertEquals("/audio/transcriptions", lastPath.get());
        assertNotNull(lastContentType.get());
        assertTrue(lastContentType.get().startsWith("multipart/form-data"));
        String body = new String(lastBody.get(), StandardCharsets.ISO_8859_1);
        assertTrue(body.contains("FunAudioLLM/SenseVoiceSmall"));
        assertTrue(body.contains("recording.wav"));
    }

    @Test
    void transcribeRetriesTransientFailure() {
        statusPlan.add(500);

        String text = client.transcribe(new byte[]{1, 2}, "recording.wav", null);

        assertEquals("你好世界", text);
        assertEquals(2, attempts.get());
    }

    @Test
    void transcribeFailsFastOnUnauthorized() {
        statusPlan.add(401);

        assertThrows(RagException.class,
                () -> client.transcribe(new byte[]{1, 2}, "recording.wav", null));

        assertEquals(1, attempts.get());
    }
}
