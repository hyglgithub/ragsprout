package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.common.exception.RagException;

import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/rag/sessions")
@RequiredArgsConstructor
@Tag(name = "Sessions", description = "Session history management")
public class SessionController {

    private final SessionRepository sessionRepository;
    private final SessionMemoryService sessionMemoryService;

    @GetMapping
    @Operation(summary = "List all sessions")
    public ResponseEntity<Map<String, Object>> listSessions() {
        List<Map<String, Object>> rows = sessionRepository.findAllSessions();

        List<Map<String, Object>> sessions = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("sessionId", row.get("session_id"));
            session.put("title", row.get("title"));
            session.put("lastMessage", row.get("last_message") != null ? row.get("last_message") : "");
            session.put("lastTime", row.get("last_active_at"));
            session.put("createdAt", row.get("created_at"));
            session.put("messageCount", row.get("message_count"));
            Object pinned = row.get("pinned");
            session.put("pinned", pinned instanceof Number number ? number.intValue() != 0 : Boolean.TRUE.equals(pinned));
            session.put("pinnedAt", row.get("pinned_at"));
            sessions.add(session);
        }

        return ResponseEntity.ok(Map.of("sessions", sessions));
    }

    @GetMapping("/{sessionId}/messages")
    @Operation(summary = "Get messages for a session")
    public ResponseEntity<Map<String, Object>> getSessionMessages(@PathVariable String sessionId) {
        List<Map<String, Object>> rows = sessionRepository.findMessagesBySessionId(sessionId);

        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", row.get("role"));
            msg.put("content", row.get("content"));
            msg.put("timestamp", row.get("created_at"));

            com.google.gson.Gson gson = new com.google.gson.Gson();
            String citationsJson = (String) row.get("citations");
            if (citationsJson != null && !citationsJson.isEmpty()) {
                msg.put("citations", gson.fromJson(citationsJson, List.class));
            }
            Object thinking = row.get("thinking");
            if (thinking != null && !String.valueOf(thinking).isEmpty()) {
                msg.put("thinking", thinking);
            }
            Object thinkingSeconds = row.get("thinking_seconds");
            if (thinkingSeconds instanceof Number number) {
                msg.put("thinkingSeconds", number.intValue());
            }
            Object thinkingDurationMs = row.get("thinking_duration_ms");
            if (thinkingDurationMs instanceof Number number) {
                msg.put("thinkingDurationMs", number.longValue());
            }
            String searchResultsJson = (String) row.get("search_results");
            if (searchResultsJson != null && !searchResultsJson.isEmpty()) {
                msg.put("searchResults", gson.fromJson(searchResultsJson, List.class));
            }
            String attachmentsJson = (String) row.get("attachments");
            if (attachmentsJson != null && !attachmentsJson.isEmpty()) {
                msg.put("attachments", gson.fromJson(attachmentsJson, List.class));
            }
            String agentStepsJson = (String) row.get("agent_steps");
            if (agentStepsJson != null && !agentStepsJson.isEmpty()) {
                msg.put("agentSteps", gson.fromJson(agentStepsJson, List.class));
            }
            Object interrupted = row.get("interrupted");
            if (interrupted instanceof Number number ? number.intValue() != 0
                    : Boolean.TRUE.equals(interrupted)) {
                msg.put("interrupted", true);
            }
            messages.add(msg);
        }

        return ResponseEntity.ok(Map.of("messages", messages));
    }

    @GetMapping("/search")
    @Operation(summary = "Search sessions by message content")
    public ResponseEntity<Map<String, Object>> searchSessions(@RequestParam("q") String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return ResponseEntity.ok(Map.of("sessions", List.of()));
        }

        List<Map<String, Object>> rows = sessionRepository.searchByKeyword(keyword.trim());

        List<Map<String, Object>> sessions = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("sessionId", row.get("session_id"));
            session.put("title", row.get("title"));
            session.put("createdAt", row.get("created_at"));
            session.put("matchedPreview", row.get("matched_preview") != null ? row.get("matched_preview") : "");
            sessions.add(session);
        }

        return ResponseEntity.ok(Map.of("sessions", sessions));
    }

    private static final int MAX_TITLE_LENGTH = 200;

    @PutMapping("/{sessionId}")
    @Operation(summary = "Rename a session")
    public ResponseEntity<Map<String, String>> renameSession(
            @PathVariable String sessionId,
            @RequestBody RenameRequest request) {
        if (!sessionRepository.sessionExists(sessionId)) {
            throw new RagException(
                    "SESSION_NOT_FOUND", "会话不存在：" + sessionId);
        }
        if (request.getTitle() == null || request.getTitle().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "title is required"));
        }
        String title = request.getTitle().trim();
        if (title.length() > MAX_TITLE_LENGTH) {
            return ResponseEntity.badRequest().body(Map.of("error", "title too long"));
        }
        sessionRepository.updateTitle(sessionId, title);
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    @PostMapping("/batch-pin")
    @Operation(summary = "Pin or unpin sessions")
    public ResponseEntity<Map<String, Object>> pinSessions(@RequestBody PinRequest request) {
        if (request.getSessionIds() == null || request.getSessionIds().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "sessionIds is required"));
        }
        boolean pinned = Boolean.TRUE.equals(request.getPinned());
        List<String> updated = sessionRepository.setPinned(request.getSessionIds(), pinned);
        List<Map<String, Object>> sessions = new ArrayList<>();
        for (String id : updated) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sessionId", id);
            item.put("pinned", pinned);
            sessions.add(item);
        }
        return ResponseEntity.ok(Map.of("sessions", sessions, "pinned", pinned));
    }

    @DeleteMapping("/{sessionId}")
    @Operation(summary = "Delete a session")
    public ResponseEntity<Map<String, String>> deleteSession(@PathVariable String sessionId) {
        sessionRepository.deleteSession(sessionId);
        sessionMemoryService.clearSession(sessionId);
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    @lombok.Data
    public static class RenameRequest {
        private String title;
    }

    @lombok.Data
    public static class PinRequest {
        private List<String> sessionIds;
        private Boolean pinned;
    }
}
