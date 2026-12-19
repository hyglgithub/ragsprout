package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.common.exception.RagException;

import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.service.rag.RagService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
@Tag(name = "RAG", description = "RAG query and health endpoints")
public class RagController {

    private static final int MAX_QUESTION_LENGTH = 2000;

    private final RagService ragPipeline;

    @PostMapping("/query")
    @Operation(summary = "Execute a RAG query",
            description = "Submit a question and get an answer with citations. Supports multi-turn conversation via sessionId.")
    public ResponseEntity<RagResponse> query(@RequestBody QueryRequest request) {
        if (request.getQuestion() == null || request.getQuestion().isBlank()) {
            throw new RagException(
                    "INVALID_QUESTION", "问题不能为空");
        }
        if (request.getQuestion().length() > MAX_QUESTION_LENGTH) {
            throw new RagException(
                    "INVALID_QUESTION", "问题过长（最多 " + MAX_QUESTION_LENGTH + " 个字符）");
        }
        RagResponse response = ragPipeline.execute(
                request.getQuestion(), request.getSessionId(),
                Boolean.TRUE.equals(request.getThinking()),
                Boolean.TRUE.equals(request.getSearch()),
                request.getDocIds(),
                Boolean.TRUE.equals(request.getReplaceLastTurn()),
                request.getAttachments());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/health")
    @Operation(summary = "Health check",
            description = "Returns service health status. Use /actuator/health for detailed dependency checks.")
    public ResponseEntity<HealthResponse> health() {
        HealthResponse response = new HealthResponse();
        response.setStatus("OK");
        response.setService("ragsprout");
        return ResponseEntity.ok(response);
    }

    @Data
    public static class QueryRequest {
        @Parameter(description = "The question to ask", required = true, example = "退货政策是什么？")
        private String question;
        @Parameter(description = "Session ID for multi-turn conversation", example = "session-abc123")
        private String sessionId;
        @Parameter(description = "Enable thinking mode (same semantics as /api/rag/stream)")
        private Boolean thinking;
        @Parameter(description = "Enable web search/fetch tools (same semantics as /api/rag/stream)")
        private Boolean search;
        @Parameter(description = "Attached document ids scoping knowledge retrieval")
        private java.util.List<String> docIds;
        @Parameter(description = "Replace the most recent persisted turn")
        private Boolean replaceLastTurn;
        @Parameter(description = "Attachment metadata persisted with the user message")
        private java.util.List<java.util.Map<String, Object>> attachments;
    }

    @Data
    public static class HealthResponse {
        private String status;
        private String service;
    }
}
