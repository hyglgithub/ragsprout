package com.ragsprout.agent.controller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.RagConfig;
import com.ragsprout.agent.service.rag.RagPipeline;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StreamControllerTest {

    private RagPipeline ragPipeline;
    private RagConfig ragConfig;
    private StreamController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        ragPipeline = mock(RagPipeline.class);
        ragConfig = new RagConfig();
        ragConfig.setStreamTimeoutMs(300000L);
        controller = new StreamController(ragPipeline, ragConfig);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void errorEventIsValidJsonWithEscapedMessage() throws Exception {
        doAnswer(inv -> {
            RagPipeline.StreamCallback cb = inv.getArgument(4);
            cb.onError(new RuntimeException("bad \"quote\"\nline2"));
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String dataLine = Arrays.stream(body.split("\n"))
                .filter(line -> line.startsWith("data:") && line.contains("message"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no error data line in: " + body));
        JsonObject parsed = JsonParser.parseString(dataLine.substring("data:".length()).trim())
                .getAsJsonObject();
        assertEquals("bad \"quote\"\nline2", parsed.get("message").getAsString());
    }

    @Test
    void docIdsAreForwardedToPipeline() throws Exception {
        doAnswer(inv -> {
            RagPipeline.StreamCallback cb = inv.getArgument(5);
            cb.onComplete(new com.ragsprout.agent.model.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                anyList(), any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"sessionId\":\"s1\",\"docIds\":[\"d1\",\"d2\"]}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        verify(ragPipeline).executeStreaming(eq("q"), eq("s1"), eq(false), eq(false),
                eq(java.util.List.of("d1", "d2")), any(RagPipeline.StreamCallback.class));
    }

    @Test
    void emitterTimeoutUsesConfiguredValue() {
        StreamController.StreamRequest request = new StreamController.StreamRequest();
        request.setQuestion("q");

        SseEmitter emitter = controller.stream(request);

        Object timeout = ReflectionTestUtils.getField(emitter, "timeout");
        assertEquals(300000L, ((Number) timeout).longValue());
    }
}
