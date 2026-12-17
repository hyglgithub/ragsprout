package com.ragsprout.agent.controller;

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

        com.ragsprout.agent.exception.RagException ex = assertThrows(
                com.ragsprout.agent.exception.RagException.class,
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
}
