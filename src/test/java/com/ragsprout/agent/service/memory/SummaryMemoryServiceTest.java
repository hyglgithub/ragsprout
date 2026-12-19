package com.ragsprout.agent.service.memory;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.MemoryProperties;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.repository.SessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SummaryMemoryServiceTest {

    private MemoryProperties config;
    private SiliconFlowClient client;
    private SessionRepository sessionRepository;
    private SummaryMemoryService service;

    @BeforeEach
    void setUp() {
        config = new MemoryProperties();
        config.setMaxRounds(1);
        config.setTokenThreshold(100000);
        config.setSessionTimeoutMinutes(30);
        config.setSummaryModel("summary-model");

        client = mock(SiliconFlowClient.class);
        sessionRepository = mock(SessionRepository.class);
    }

    private Map<String, Object> row(String role, String content) {
        Map<String, Object> row = new HashMap<>();
        row.put("role", role);
        row.put("content", content);
        return row;
    }

    @Test
    void hydratesRecentMessagesAndSummaryFromRepositoryOnCacheMiss() {
        when(sessionRepository.findSummary("s1")).thenReturn("历史摘要");
        when(sessionRepository.findMessagesBySessionId("s1")).thenReturn(List.of(
                row("user", "q1"),
                row("assistant", "a1"),
                row("user", "q2"),
                row("assistant", "a2")
        ));
        service = new SummaryMemoryService(config, client, sessionRepository);

        // maxRounds=1 -> keep the most recent 2 messages from SQLite
        List<ChatMessage> messages = service.getMessages("s1");

        assertEquals(2, messages.size());
        assertEquals("q2", messages.get(0).getContent());
        assertEquals("user", messages.get(0).getRole());
        assertEquals("a2", messages.get(1).getContent());
        assertEquals("assistant", messages.get(1).getRole());
        assertEquals("历史摘要", service.getSummary("s1"));

        // Second read is served from the in-memory cache, no extra DB query
        service.getMessages("s1");
        verify(sessionRepository, times(1)).findMessagesBySessionId("s1");
    }

    @Test
    void hydratesCorrectRolesAndOrder() {
        when(sessionRepository.findMessagesBySessionId("s2")).thenReturn(List.of(
                row("user", "q1"),
                row("assistant", "a1"),
                row("user", "q2"),
                row("assistant", "a2")
        ));
        config.setMaxRounds(2);
        service = new SummaryMemoryService(config, client, sessionRepository);

        List<ChatMessage> messages = service.getMessages("s2");

        assertEquals(4, messages.size());
        assertEquals("user", messages.get(0).getRole());
        assertEquals("q1", messages.get(0).getContent());
        assertEquals("assistant", messages.get(1).getRole());
        assertEquals("a1", messages.get(1).getContent());
        assertEquals("user", messages.get(2).getRole());
        assertEquals("q2", messages.get(2).getContent());
        assertEquals("assistant", messages.get(3).getRole());
        assertEquals("a2", messages.get(3).getContent());
    }

    @Test
    void persistsSummaryToRepositoryWhenCompressing() {
        when(sessionRepository.findSummary("s1")).thenReturn(null);
        when(sessionRepository.findMessagesBySessionId("s1")).thenReturn(List.of());
        when(client.chat(anyString(), anyString(), eq("summary-model"))).thenReturn("压缩后的摘要");
        config.setTokenThreshold(1);
        service = new SummaryMemoryService(config, client, sessionRepository);

        service.addMessage("s1", "user", "第一轮问题");
        service.addMessage("s1", "assistant", "第一轮回答");
        service.addMessage("s1", "user", "第二轮问题");

        verify(sessionRepository, org.mockito.Mockito.timeout(2000))
                .updateSummary("s1", "压缩后的摘要");
    }

    @Test
    void addMessageDoesNotBlockOnSummaryCompression() throws Exception {
        when(sessionRepository.findSummary("s1")).thenReturn(null);
        when(sessionRepository.findMessagesBySessionId("s1")).thenReturn(List.of());
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(client.chat(anyString(), anyString(), eq("summary-model"))).thenAnswer(inv -> {
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return "压缩后的摘要";
        });
        config.setTokenThreshold(1);
        service = new SummaryMemoryService(config, client, sessionRepository);

        long start = System.nanoTime();
        service.addMessage("s1", "user", "第一轮问题");
        service.addMessage("s1", "assistant", "第一轮回答");
        service.addMessage("s1", "user", "第二轮问题");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMs < 1000, "addMessage should not wait for summary LLM, took " + elapsedMs + "ms");

        release.countDown();
        verify(sessionRepository, org.mockito.Mockito.timeout(2000))
                .updateSummary("s1", "压缩后的摘要");
    }

    @Test
    void clearSessionForcesReloadFromRepository() {
        when(sessionRepository.findSummary("s1")).thenReturn("摘要");
        when(sessionRepository.findMessagesBySessionId("s1")).thenReturn(new ArrayList<>(List.of(
                row("user", "recent-q"),
                row("assistant", "recent-a")
        )));
        service = new SummaryMemoryService(config, client, sessionRepository);

        service.clearSession("s1"); // simulate idle expiry
        List<ChatMessage> messages = service.getMessages("s1");

        assertEquals(2, messages.size());
        assertEquals("recent-q", messages.get(0).getContent());
        verify(sessionRepository, times(1)).findMessagesBySessionId("s1");
    }

    @Test
    void removeLastTurnDropsLastUserAndAssistantButKeepsEarlier() {
        when(sessionRepository.findSummary("s1")).thenReturn(null);
        when(sessionRepository.findMessagesBySessionId("s1")).thenReturn(List.of());
        service = new SummaryMemoryService(config, client, sessionRepository);

        service.addMessage("s1", "user", "q1");
        service.addMessage("s1", "assistant", "a1");
        service.addMessage("s1", "user", "q2");
        service.addMessage("s1", "assistant", "a2");

        service.removeLastTurn("s1");

        List<ChatMessage> messages = service.getMessages("s1");
        assertEquals(2, messages.size());
        assertEquals("q1", messages.get(0).getContent());
        assertEquals("a1", messages.get(1).getContent());
    }
}