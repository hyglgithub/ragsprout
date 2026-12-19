package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.domain.AgentStep;

import com.ragsprout.agent.common.exception.RagException;

import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchHit;
import com.ragsprout.agent.service.rag.RagService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
@Tag(name = "RAG Streaming", description = "SSE streaming RAG endpoints")
public class StreamController {

    private static final int MAX_QUESTION_LENGTH = 2000;

    private final RagService ragPipeline;
    private final RagProperties ragConfig;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "sse-stream");
        thread.setDaemon(true);
        return thread;
    });

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Stream a RAG query via SSE",
            description = "Submit a question and receive token-by-token streaming response via Server-Sent Events.")
    public SseEmitter stream(@RequestBody StreamRequest request) {
        if (request.getQuestion() == null || request.getQuestion().isBlank()) {
            throw new RagException(
                    "INVALID_QUESTION", "问题不能为空");
        }
        if (request.getQuestion().length() > MAX_QUESTION_LENGTH) {
            throw new RagException(
                    "INVALID_QUESTION", "问题过长（最多 " + MAX_QUESTION_LENGTH + " 个字符）");
        }
        SseEmitter emitter = new SseEmitter(ragConfig.getStreamTimeoutMs());

        AtomicBoolean cancelled = new AtomicBoolean(false);
        // 先注册取消回调，再提交执行任务，避免极短请求在回调注册前结束/超时导致竞态
        emitter.onTimeout(() -> {
            cancelled.set(true);
            log.warn("SSE timeout for request: {}", request.getQuestion());
            emitter.complete();
        });
        emitter.onError(e -> {
            cancelled.set(true);
            log.warn("SSE error", e);
        });
        emitter.onCompletion(() -> cancelled.set(true));

        executor.execute(() -> {
            try {
                RagService.StreamCallback pipelineCallback = new RagService.StreamCallback() {
                            @Override
                            public void onToken(String token) {
                                if (cancelled.get()) {
                                    return;
                                }
                                try {
                                    // 以 JSON 对象下发：SSE 规范会吞掉 data 行冒号后的首个空格，
                                    // 纯文本 token 的首空格（英文分词）会丢失
                                    emitter.send(SseEmitter.event()
                                            .name("token")
                                            .data(Map.of("token", token)));
                                } catch (IOException | IllegalStateException e) {
                                    cancelled.set(true);
                                    log.warn("SSE send failed", e);
                                }
                            }

                            @Override
                            public void onThinking(String thinking) {
                                if (cancelled.get()) {
                                    return;
                                }
                                try {
                                    emitter.send(SseEmitter.event()
                                            .name("thinking")
                                            .data(Map.of("thinking", thinking)));
                                } catch (IOException | IllegalStateException e) {
                                    cancelled.set(true);
                                    log.warn("SSE send thinking failed", e);
                                }
                            }

                            @Override
                            public void onSearch(String query, List<SearchHit> hits) {
                                if (cancelled.get()) {
                                    return;
                                }
                                try {
                                    Map<String, Object> payload = new LinkedHashMap<>();
                                    payload.put("query", query);
                                    payload.put("results", hits);
                                    emitter.send(SseEmitter.event()
                                            .name("search")
                                            .data(payload));
                                } catch (IOException | IllegalStateException e) {
                                    cancelled.set(true);
                                    log.warn("SSE send search results failed", e);
                                }
                            }

                            @Override
                            public void onStep(AgentStep step) {
                                if (cancelled.get()) {
                                    return;
                                }
                                try {
                                    emitter.send(SseEmitter.event()
                                            .name("step")
                                            .data(step));
                                } catch (IOException | IllegalStateException e) {
                                    cancelled.set(true);
                                    log.warn("SSE send step failed", e);
                                }
                            }

                            @Override
                            public boolean isCancelled() {
                                return cancelled.get();
                            }

                            @Override
                            public void onComplete(RagResponse response) {
                                try {
                                    emitter.send(SseEmitter.event()
                                            .name("done")
                                            .data(response));
                                    emitter.complete();
                                } catch (IOException | IllegalStateException e) {
                                    if (e instanceof IOException) {
                                        emitter.completeWithError(e);
                                    } else {
                                        log.debug("SSE complete after done failed: {}", e.getMessage());
                                    }
                                }
                            }

                            @Override
                            public void onError(Exception e) {
                                log.warn("Stream pipeline error for '{}': {}", request.getQuestion(), e.getMessage());
                                Map<String, Object> payload = new LinkedHashMap<>();
                                payload.put("message", toClientErrorMessage(e));
                                try {
                                    emitter.send(SseEmitter.event()
                                            .name("error")
                                            .data(payload));
                                } catch (IOException | IllegalStateException ex) {
                                    log.debug("SSE send error event failed: {}", ex.getMessage());
                                }
                                try {
                                    emitter.complete();
                                } catch (Exception ex) {
                                    log.debug("SSE complete after error failed: {}", ex.getMessage());
                                }
                            }
                        };
                ragPipeline.executeStreaming(
                        request.getQuestion(),
                        request.getSessionId(),
                        Boolean.TRUE.equals(request.getThinking()),
                        Boolean.TRUE.equals(request.getSearch()),
                        request.getDocIds(),
                        Boolean.TRUE.equals(request.getReplaceLastTurn()),
                        request.getAttachments(),
                        pipelineCallback);
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    /**
     * 把流式链路中的上游错误转成面向用户的中文提示，避免把 raw HTTP 响应体直接展示在对话里；
     * 未知错误保留原始信息，便于排查。
     */
    static String toClientErrorMessage(Exception e) {
        if (e == null) {
            return "请求处理失败，请稍后重试";
        }
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("http 429") || lower.contains("too many requests") || lower.contains("rate limit")) {
            return "服务繁忙（请求被限流），请稍后重试";
        }
        if (lower.contains("http 401") || lower.contains("http 403") || lower.contains("unauthorized")) {
            return "服务鉴权失败，请检查模型 API 配置";
        }
        if (lower.contains("http 5")) {
            return "上游模型服务暂时不可用，请稍后重试";
        }
        if (lower.contains("without [done]") || lower.contains("timeout") || lower.contains("timed out")
                || lower.contains("connection reset") || lower.contains("connect timed out")) {
            return "连接中断，请重试";
        }
        return message;
    }

    @Data
    public static class StreamRequest {
        @Parameter(description = "The question to ask", required = true, example = "退货政策是什么？")
        private String question;
        @Parameter(description = "Session ID for multi-turn conversation", example = "session-abc123")
        private String sessionId;
        @Parameter(description = "Enable Qwen3 thinking mode; reasoning is streamed as thinking events")
        private Boolean thinking;
        @Parameter(description = "Enable document search; hits are streamed as search events")
        private Boolean search;
        @Parameter(description = "Attached document ids; retrieval is scoped to these documents first")
        private List<String> docIds;
        @Parameter(description = "Replace the most recent persisted turn instead of appending (regenerate / edit latest question)")
        private Boolean replaceLastTurn;
        @Parameter(description = "Attachment metadata persisted with the user message (restored after refresh)")
        private List<Map<String, Object>> attachments;
    }
}
