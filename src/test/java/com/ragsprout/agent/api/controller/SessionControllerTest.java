package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SessionControllerTest {

    @Test
    void deleteSessionRemovesPersistenceAndInMemoryMemory() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionMemoryService memoryService = mock(SessionMemoryService.class);
        SessionController controller = new SessionController(repository, memoryService);

        controller.deleteSession("s1");

        verify(repository).deleteSession("s1");
        verify(memoryService).clearSession("s1");
        assertEquals("ok", controller.deleteSession("s1").getBody().get("status"));
    }

    private static SessionController.RenameRequest rename(String title) {
        SessionController.RenameRequest request = new SessionController.RenameRequest();
        request.setTitle(title);
        return request;
    }

    @Test
    void renameNonexistentSessionReturnsSessionNotFound() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionMemoryService memoryService = mock(SessionMemoryService.class);
        SessionController controller = new SessionController(repository, memoryService);
        when(repository.sessionExists("missing")).thenReturn(false);

        com.ragsprout.agent.common.exception.RagException ex = assertThrows(
                com.ragsprout.agent.common.exception.RagException.class,
                () -> controller.renameSession("missing", rename("新标题")));

        assertEquals("SESSION_NOT_FOUND", ex.getErrorCode());
        verify(repository, never()).updateTitle(anyString(), anyString());
    }

    @Test
    void renameRejectsOverlongTitleWith400() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionMemoryService memoryService = mock(SessionMemoryService.class);
        SessionController controller = new SessionController(repository, memoryService);
        when(repository.sessionExists("s1")).thenReturn(true);

        var response = controller.renameSession("s1", rename("标".repeat(201)));

        assertEquals(400, response.getStatusCode().value());
        verify(repository, never()).updateTitle(anyString(), anyString());
    }

    @Test
    void renameExistingSessionTrimsAndUpdatesTitle() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionMemoryService memoryService = mock(SessionMemoryService.class);
        SessionController controller = new SessionController(repository, memoryService);
        when(repository.sessionExists("s1")).thenReturn(true);

        var response = controller.renameSession("s1", rename("  新标题  "));

        assertEquals(200, response.getStatusCode().value());
        verify(repository).updateTitle("s1", "新标题");
    }

    @Test
    void sessionMessagesExposePersistedAgentSteps() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionMemoryService memoryService = mock(SessionMemoryService.class);
        SessionController controller = new SessionController(repository, memoryService);
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("role", "assistant");
        row.put("content", "回答");
        row.put("created_at", "2026-12-19 00:00:00");
        row.put("interrupted", 1);
        row.put("agent_steps", "[{\"stepIndex\":0,\"toolCallId\":\"c1\",\"tool\":\"search_knowledge\","
                + "\"argsSummary\":\"退货\",\"status\":\"success\",\"results\":[{\"title\":\"网页\","
                + "\"url\":\"https://example.com\"}]}]");
        when(repository.findMessagesBySessionId("s1")).thenReturn(java.util.List.of(row));

        var response = controller.getSessionMessages("s1");

        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> messages =
                (java.util.List<java.util.Map<String, Object>>) response.getBody().get("messages");
        assertEquals(1, messages.size());
        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> steps =
                (java.util.List<java.util.Map<String, Object>>) messages.get(0).get("agentSteps");
        assertEquals(1, steps.size());
        assertEquals("search_knowledge", steps.get(0).get("tool"));
        assertEquals("success", steps.get(0).get("status"));
        assertEquals(Boolean.TRUE, messages.get(0).get("interrupted"));
        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> results =
                (java.util.List<java.util.Map<String, Object>>) steps.get(0).get("results");
        assertEquals("https://example.com", results.get(0).get("url"));
    }

}
