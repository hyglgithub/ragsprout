package com.ragsprout.agent.api.controller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.service.rag.RagService;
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

    private RagService ragPipeline;
    private RagProperties ragConfig;
    private StreamController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        ragPipeline = mock(RagService.class);
        ragConfig = new RagProperties();
        ragConfig.setStreamTimeoutMs(300000L);
        controller = new StreamController(ragPipeline, ragConfig);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void errorEventIsValidJsonWithEscapedMessage() throws Exception {
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(7);
            cb.onError(new RuntimeException("bad \"quote\"\nline2"));
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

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
            RagService.StreamCallback cb = inv.getArgument(7);
            cb.onComplete(new com.ragsprout.agent.domain.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"sessionId\":\"s1\",\"docIds\":[\"d1\",\"d2\"]}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        verify(ragPipeline).executeStreaming(eq("q"), eq("s1"), eq(false), eq(false),
                eq(java.util.List.of("d1", "d2")), eq(false), isNull(),
                any(RagService.StreamCallback.class));
    }

    @Test
    void replaceLastTurnAndAttachmentsAreForwardedToPipeline() throws Exception {
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(7);
            cb.onComplete(new com.ragsprout.agent.domain.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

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
                any(RagService.StreamCallback.class));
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
                StreamController.toClientErrorMessage(new com.ragsprout.agent.common.exception.RagException.GenerationException(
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
            RagService.StreamCallback cb = inv.getArgument(7);
            cb.onError(new RuntimeException("HTTP 429: {\"message\":\"busy\"}"));
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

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
            RagService.StreamCallback cb = inv.getArgument(7);
            cb.onThinking(" step one");
            cb.onToken(" Quantum");
            cb.onToken(" Protocol");
            cb.onComplete(new com.ragsprout.agent.domain.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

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
    void stepEventsAreStreamedAsJson() throws Exception {
        doAnswer(inv -> {
            RagService.StreamCallback cb = inv.getArgument(7);
            com.ragsprout.agent.domain.AgentStep running = new com.ragsprout.agent.domain.AgentStep();
            running.setStepIndex(0);
            running.setToolCallId("call_1");
            running.setTool("search_knowledge");
            running.setArgsSummary("退货政策");
            running.setStatus("running");
            assertTrue(!cb.isCancelled());
            cb.onStep(running);
            com.ragsprout.agent.domain.AgentStep done = new com.ragsprout.agent.domain.AgentStep();
            done.setStepIndex(0);
            done.setToolCallId("call_1");
            done.setTool("search_knowledge");
            done.setArgsSummary("退货政策");
            done.setStatus("success");
            done.setSummary("命中 2 条切片");
            done.setHits(2);
            done.setDurationMs(15L);
            cb.onStep(done);
            cb.onComplete(new com.ragsprout.agent.domain.RagResponse());
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));

        MvcResult result = mockMvc.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("event:step"), "expected step events in: " + body);
        assertTrue(body.contains("search_knowledge"));
        assertTrue(body.contains("命中 2 条切片"));
        assertTrue(body.contains("\"status\":\"success\""));
    }

    @Test
    void blankQuestionReturns400WithoutCallingPipeline() throws Exception {
        MockMvc withAdvice = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.ragsprout.agent.api.handler.GlobalExceptionHandler())
                .build();

        withAdvice.perform(post("/api/rag/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.errorCode").value("INVALID_QUESTION"));

        verify(ragPipeline, never()).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));
    }

    @Test
    void emitterTimeoutUsesConfiguredValue() {
        StreamController.StreamRequest request = new StreamController.StreamRequest();
        request.setQuestion("q");

        SseEmitter emitter = controller.stream(request);

        Object timeout = ReflectionTestUtils.getField(emitter, "timeout");
        assertEquals(300000L, ((Number) timeout).longValue());
    }

    private SseEmitter startCapturedStream(java.util.concurrent.atomic.AtomicReference<RagService.StreamCallback> ref)
            throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            ref.set(inv.getArgument(7));
            started.countDown();
            return null;
        }).when(ragPipeline).executeStreaming(anyString(), any(), anyBoolean(), anyBoolean(),
                any(), anyBoolean(), any(), any(RagService.StreamCallback.class));
        StreamController.StreamRequest request = new StreamController.StreamRequest();
        request.setQuestion("q");
        SseEmitter emitter = controller.stream(request);
        assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS), "pipeline should be invoked");
        return emitter;
    }

    @Test
    void timeoutErrorCompletionAndSendFailureAllSetPerRequestCancellation() throws Exception {
        // timeout
        java.util.concurrent.atomic.AtomicReference<RagService.StreamCallback> timeoutRef = new java.util.concurrent.atomic.AtomicReference<>();
        SseEmitter timeoutEmitter = startCapturedStream(timeoutRef);
        Object timeoutCallback = ReflectionTestUtils.getField(timeoutEmitter, "timeoutCallback");
        ((Runnable) timeoutCallback).run();
        assertTrue(timeoutRef.get().isCancelled(), "timeout must cancel the request");

        // error
        java.util.concurrent.atomic.AtomicReference<RagService.StreamCallback> errorRef = new java.util.concurrent.atomic.AtomicReference<>();
        SseEmitter errorEmitter = startCapturedStream(errorRef);
        Object errorCallback = ReflectionTestUtils.getField(errorEmitter, "errorCallback");
        @SuppressWarnings("unchecked")
        java.util.function.Consumer<Throwable> errorConsumer =
                (java.util.function.Consumer<Throwable>) errorCallback;
        errorConsumer.accept(new RuntimeException("transport error"));
        assertTrue(errorRef.get().isCancelled(), "onError must cancel the request");

        // completion
        java.util.concurrent.atomic.AtomicReference<RagService.StreamCallback> completionRef = new java.util.concurrent.atomic.AtomicReference<>();
        SseEmitter completionEmitter = startCapturedStream(completionRef);
        Object completionCallback = ReflectionTestUtils.getField(completionEmitter, "completionCallback");
        ((Runnable) completionCallback).run();
        assertTrue(completionRef.get().isCancelled(), "onCompletion must cancel the request");

        // send failure (client disconnected)
        java.util.concurrent.atomic.AtomicReference<RagService.StreamCallback> sendRef = new java.util.concurrent.atomic.AtomicReference<>();
        SseEmitter sendEmitter = startCapturedStream(sendRef);
        Class<?> handlerClass = Class.forName(
                "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter$Handler");
        Object failingHandler = java.lang.reflect.Proxy.newProxyInstance(
                handlerClass.getClassLoader(), new Class<?>[]{handlerClass}, (proxy, method, args) -> {
                    if ("send".equals(method.getName())) {
                        throw new java.io.IOException("client disconnected");
                    }
                    return null;
                });
        ReflectionTestUtils.setField(sendEmitter, "handler", failingHandler);
        sendRef.get().onToken("x");
        assertTrue(sendRef.get().isCancelled(), "SSE send failure must cancel the request");
    }

}
