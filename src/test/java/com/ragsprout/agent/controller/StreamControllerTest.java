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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
            RagPipeline.StreamCallback cb = inv.getArgument(7);
            cb.onError(new RuntimeException("bad \"quote\"\nline2"));
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));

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
            RagPipeline.StreamCallback cb = inv.getArgument(7);
            cb.onComplete(new com.ragsprout.agent.model.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"sessionId\":\"s1\",\"docIds\":[\"d1\",\"d2\"]}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        verify(ragPipeline).executeStreaming(eq("q"), eq("s1"), eq(false), eq(false),
                eq(java.util.List.of("d1", "d2")), eq(false), isNull(),
                any(RagPipeline.StreamCallback.class));
    }

    @Test
    void replaceLastTurnAndAttachmentsAreForwardedToPipeline() throws Exception {
        doAnswer(inv -> {
            RagPipeline.StreamCallback cb = inv.getArgument(7);
            cb.onComplete(new com.ragsprout.agent.model.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"sessionId\":\"s1\",\"replaceLastTurn\":true,"
                                + "\"attachments\":[{\"id\":\"a1\",\"serverId\":\"d1\",\"name\":\"notes.md\","
                                + "\"size\":12,\"isImage\":false,\"mimeType\":\"text/markdown\"}]}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        org.mockito.ArgumentCaptor<List> attachmentsCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(ragPipeline).executeStreaming(eq("q"), eq("s1"), eq(false), eq(false),
                isNull(), eq(true), attachmentsCaptor.capture(),
                any(RagPipeline.StreamCallback.class));
        List<Map<String, Object>> attachments = attachmentsCaptor.getValue();
        assertEquals(1, attachments.size());
        assertEquals("a1", attachments.get(0).get("id"));
        assertEquals("notes.md", attachments.get(0).get("name"));
    }

    @Test
    void rawUpstreamRateLimitIsMappedToFriendlyMessage() {
        String mapped = StreamController.toClientErrorMessage(
                new RuntimeException("HTTP 429: {\"code\":50609,\"message\":\"rate limited\"}"));

        assertEquals("服务繁忙（请求被限流），请稍后重试", mapped);
    }

    @Test
    void upstreamServerErrorsAreMappedToFriendlyMessage() {
        assertEquals("上游模型服务暂时不可用，请稍后重试",
                StreamController.toClientErrorMessage(new RuntimeException("HTTP 502: bad gateway")));
        assertEquals("服务鉴权失败，请检查模型 API 配置",
                StreamController.toClientErrorMessage(new RuntimeException("HTTP 401: unauthorized")));
        assertEquals("连接中断，请重试",
                StreamController.toClientErrorMessage(
                        new RuntimeException("SSE stream ended without [DONE]")));
    }

    @Test
    void ragExceptionWithUpstreamCodeMapsToFriendlyMessage() {
        assertEquals("服务繁忙（请求被限流），请稍后重试",
                StreamController.toClientErrorMessage(new com.ragsprout.agent.exception.RagException.GenerationException(
                        "Chat API failed: HTTP 429 - too many requests")));
    }

    @Test
    void unknownErrorMessagePassesThrough() {
        assertEquals("boom", StreamController.toClientErrorMessage(new RuntimeException("boom")));
        assertEquals("NullPointerException",
                StreamController.toClientErrorMessage(new NullPointerException()));
    }

    @Test
    void errorEventUsesMappedMessageForUpstreamFailure() throws Exception {
        doAnswer(inv -> {
            RagPipeline.StreamCallback cb = inv.getArgument(7);
            cb.onError(new RuntimeException("HTTP 429: {\"message\":\"busy\"}"));
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("服务繁忙"), "expected friendly error message in: " + body);
    }

    @Test
    void tokenAndThinkingEventsPreserveLeadingSpacesViaJsonPayload() throws Exception {
        doAnswer(inv -> {
            RagPipeline.StreamCallback cb = inv.getArgument(7);
            cb.onThinking(" step one");
            cb.onToken(" Quantum");
            cb.onToken(" Protocol");
            cb.onComplete(new com.ragsprout.agent.model.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"thinking\":\" step one\""), "thinking payload: " + body);
        assertTrue(body.contains("\"token\":\" Quantum\""), "token payload: " + body);
        assertTrue(body.contains("\"token\":\" Protocol\""), "token payload: " + body);
    }

    @Test
    void blankQuestionReturns400WithoutCallingPipeline() throws Exception {
        MockMvc withAdvice = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.ragsprout.agent.exception.GlobalExceptionHandler())
                .build();

        withAdvice.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.errorCode").value("INVALID_QUESTION"));

        verify(ragPipeline, never()).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagPipeline.StreamCallback.class));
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
