package com.ragsprout.agent.service.prompt;

import com.ragsprout.agent.domain.Chunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PromptServiceTest {

    private final PromptService promptService = new PromptService();

    @Test
    void testPromptBuilding() {
        Chunk chunk = new Chunk();
        chunk.setId("1");
        chunk.setContent("Test content");
        chunk.setSource("test.pdf");
        chunk.setUpdateTime("2026-05-14");

        String prompt = promptService.buildUserPrompt(List.of(chunk), "Test question");

        assertTrue(prompt.contains("Test content"));
        assertTrue(prompt.contains("Test question"));
        assertTrue(prompt.contains("[1]"));
    }

    @Test
    void systemPromptDefinesAssistantIdentity() {
        String systemPrompt = promptService.getSystemPrompt();
        assertNotNull(systemPrompt);
        assertFalse(systemPrompt.isBlank());
        assertTrue(systemPrompt.contains("知芽"));
    }
}
