package com.ragsprout.agent.controller;

import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
