package com.ragsprout.agent.service.rewrite;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.RewriteProperties;
import com.ragsprout.agent.domain.ChatMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QueryRewriterTest {

    private SiliconFlowClient client;
    private RewriteProperties config;
    private QueryRewriter rewriter;

    @BeforeEach
    void setUp() {
        client = mock(SiliconFlowClient.class);
        config = new RewriteProperties();
        config.setEnabled(true);
        config.setModel("small-model");
        rewriter = new QueryRewriter(client, config);
    }

    @Test
    void skipsLlmForStandaloneQueryWithoutHistory() {
        String result = rewriter.rewrite(List.of(), "智慧城市数据治理白皮书的目标是什么？");

        assertEquals("智慧城市数据治理白皮书的目标是什么？", result);
        verifyNoInteractions(client);
    }

    @Test
    void rewritesTrimmedResult() {
        when(client.chat(isNull(), anyString(), eq("small-model")))
                .thenReturn("  改写后的问题  ");

        String result = rewriter.rewrite(List.of(), "它是什么");

        assertEquals("改写后的问题", result);
    }

    @Test
    void fallsBackToOriginalOnFailure() {
        when(client.chat(isNull(), anyString(), eq("small-model")))
                .thenThrow(new RuntimeException("boom"));

        assertEquals("原问题", rewriter.rewrite(List.of(), "原问题"));
    }

    @Test
    void boundsLongHistoryInPrompt() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        when(client.chat(isNull(), promptCaptor.capture(), eq("small-model")))
                .thenReturn("改写结果");
        List<ChatMessage> history = List.of(
                new ChatMessage("user", "旧问题"),
                new ChatMessage("assistant", "长".repeat(5000)),
                new ChatMessage("user", "最近问题"));

        rewriter.rewrite(history, "它是什么");

        String prompt = promptCaptor.getValue();
        assertTrue(prompt.length() < 2500, "rewrite prompt should bound history length: " + prompt.length());
        assertTrue(prompt.contains("最近问题"));
        assertTrue(prompt.contains("它是什么"));
    }
}
