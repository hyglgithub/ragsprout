package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.model.SearchResult;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.generation.LlmService;
import com.ragsprout.agent.service.generation.PromptService;
import com.ragsprout.agent.service.intent.IntentClassifier;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import com.ragsprout.agent.service.rewrite.QueryRewriter;
import com.ragsprout.agent.service.tool.FunctionCallService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagPipelineTest {

    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private HybridSearchService hybridSearchService;
    @Mock
    private LlmService llmService;
    @Mock
    private SessionMemoryService sessionMemoryService;
    @Mock
    private QueryRewriter queryRewriter;
    @Mock
    private FunctionCallService functionCallService;
    @Mock
    private SiliconFlowClient siliconFlowClient;
    @Mock
    private PromptService promptService;
    @Mock
    private IntentClassifier intentClassifier;
    @Mock
    private SessionRepository sessionRepository;
    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private com.ragsprout.agent.service.agent.AgentService agentService;
    @Mock
    private com.ragsprout.agent.config.AgentConfig agentConfig;


    private RagPipeline ragPipeline;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        ragPipeline = new RagPipeline(
                embeddingService, hybridSearchService, llmService,
                sessionMemoryService, queryRewriter, functionCallService,
                siliconFlowClient, promptService, intentClassifier, sessionRepository,
                documentRepository, agentService, agentConfig);

        // Default: classify as knowledge intent
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_KNOWLEDGE, 0.95));
    }

    @Test
    void testPipelineCreation() {
        assertNotNull(ragPipeline);
    }

    @Test
    void testExecutePipeline() {
        double[] mockVector = new double[]{0.1, 0.2, 0.3};
        when(embeddingService.embed(anyString())).thenReturn(mockVector);

        SearchResult searchResult = new SearchResult();
        searchResult.setChunkId("chunk-1");
        searchResult.setContent("Test content");
        searchResult.setScore(0.95);
        searchResult.setMetadata(Map.of("source", "test.pdf"));
        when(hybridSearchService.hybridSearch(any(), anyString()))
                .thenReturn(List.of(searchResult));

        when(queryRewriter.rewrite(any(), anyString())).thenReturn("Test question");
        when(promptService.getSystemPrompt()).thenReturn("System prompt");
        when(promptService.buildUserPrompt(any(), anyString())).thenReturn("User prompt");
        when(functionCallService.chatWithTools(anyString(), anyString()))
                .thenReturn("Test answer [1]");

        RagResponse result = ragPipeline.execute("Test question");

        assertNotNull(result);
        assertEquals("Test answer [1]", result.getAnswer());
    }

    @Test
    void testExecuteWithSessionId() {
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("Test question");
        when(functionCallService.chatWithTools(anyString(), anyString()))
                .thenReturn("Direct answer");

        RagResponse result = ragPipeline.execute("Test question", "session-1");

        assertNotNull(result);
        assertEquals("session-1", result.getSessionId());
    }

    @Test
    void testToolIntentSkipsRewriteAndEmbedding() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_TOOL, 0.95));
        when(promptService.getSystemPrompt()).thenReturn("System prompt");
        when(functionCallService.chatWithTools(anyString(), anyString()))
                .thenReturn("Order status result");

        RagResponse result = ragPipeline.execute("查一下我的年假", "session-1");

        assertNotNull(result);
        assertEquals("Order status result", result.getAnswer());
        verify(queryRewriter, never()).rewrite(any(), anyString());
        verify(embeddingService, never()).embed(anyString());
    }

    @Test
    void testChitchatIntentUsesReply() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_CHITCHAT, 0.95, "你好！今天有什么可以帮您的？"));

        RagResponse result = ragPipeline.execute("今天心情不好", "session-1");

        assertNotNull(result);
        assertEquals("你好！今天有什么可以帮您的？", result.getAnswer());
        verify(siliconFlowClient, never()).chat(anyString(), anyString());
        verify(queryRewriter, never()).rewrite(any(), anyString());
        verify(embeddingService, never()).embed(anyString());
    }

    @Test
    void testChitchatIntentNullReplyUsesHardcoded() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_CHITCHAT, 0.99));

        RagResponse result = ragPipeline.execute("你好", "session-1");

        assertNotNull(result);
        assertEquals("您好！请问有什么可以帮您的？", result.getAnswer());
        verify(siliconFlowClient, never()).chat(anyString(), anyString());
    }

    @Test
    void testClarificationIntentUsesReply() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_CLARIFICATION, 0.90, "您想了解哪方面的信息呢？产品、订单还是售后？"));

        RagResponse result = ragPipeline.execute("有什么推荐的", "session-1");

        assertNotNull(result);
        assertEquals("您想了解哪方面的信息呢？产品、订单还是售后？", result.getAnswer());
        verify(siliconFlowClient, never()).chat(anyString(), anyString());
        verify(functionCallService, never()).chatWithTools(anyString(), anyString());
    }

    @Test
    void testClarificationIntentIsSavedToSessionMemory() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_CLARIFICATION, 0.90, "您想了解哪方面的信息呢？"));

        ragPipeline.execute("有什么推荐的", "session-1");

        verify(sessionMemoryService).addMessage("session-1", "user", "有什么推荐的");
        verify(sessionMemoryService).addMessage("session-1", "assistant", "您想了解哪方面的信息呢？");
    }

    @Test
    void testStreamingClarificationIsSavedToSessionMemory() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_CLARIFICATION, 0.90, "您想了解哪方面的信息呢？"));
        StringBuilder tokens = new StringBuilder();
        RagPipeline.StreamCallback callback = new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
                tokens.append(token);
            }

            @Override
            public void onComplete(RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
                fail("unexpected error: " + e.getMessage());
            }
        };

        ragPipeline.executeStreaming("有什么推荐的", "session-1", callback);

        assertEquals("您想了解哪方面的信息呢？", tokens.toString());
        verify(sessionMemoryService).addMessage("session-1", "user", "有什么推荐的");
        verify(sessionMemoryService).addMessage("session-1", "assistant", "您想了解哪方面的信息呢？");
    }

    @Test
    void testCitationSourceUsesRenamedDocumentName() {
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");

        SearchResult hit = new SearchResult();
        hit.setChunkId("101");
        hit.setContent("退货政策内容");
        hit.setScore(0.9);
        hit.setMetadata(Map.of(
                "doc_id", "doc-1",
                "source", "旧文件名.md",
                "source_url", "/knowledge/doc-1/chunks"));
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of(hit));
        when(documentRepository.findNameByDocId("doc-1")).thenReturn("新文件名.md");
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(promptService.buildUserPrompt(anyList(), anyString())).thenReturn("prompt");
        when(promptService.groupChunksByDocument(anyList())).thenAnswer(inv -> {
            List<com.ragsprout.agent.model.Chunk> chunks = inv.getArgument(0);
            return chunks.isEmpty() ? List.of() : List.of(chunks);
        });
        when(functionCallService.chatWithTools(anyString(), anyString())).thenReturn("答案见资料[1]");

        RagResponse result = ragPipeline.execute("退货政策是什么？", "session-1");

        assertNotNull(result.getCitations());
        assertEquals(1, result.getCitations().size());
        assertEquals("新文件名.md", result.getCitations().get(0).getSource());
    }

    @Test
    void testStreamingFailurePersistsQuestionAndPartialAnswer() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onError(new RuntimeException("upstream broken"), "部分回答");
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        java.util.concurrent.atomic.AtomicReference<Exception> error = new java.util.concurrent.atomic.AtomicReference<>();
        ragPipeline.executeStreaming("我的问题", "session-1", new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
                error.set(e);
            }
        });

        assertNotNull(error.get());
        verify(sessionMemoryService).addMessage("session-1", "user", "我的问题");
        verify(sessionMemoryService).addMessage("session-1", "assistant", "部分回答");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("我的问题"),
                any(), any(), any(), any(), any());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("部分回答"),
                any(), any(), any(), any());
    }

    @Test
    void testStreamingFailureWithoutPartialPersistsQuestionOnly() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onError(new RuntimeException("upstream broken"), "");
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        ragPipeline.executeStreaming("我的问题", "session-1", new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
            }
        });

        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("我的问题"),
                any(), any(), any(), any(), any());
        verify(sessionRepository, never()).saveMessage(eq("session-1"), eq("assistant"), anyString(),
                any(), any(), any(), any());
    }

    @Test
    void testStreamingWithAttachedDocsFiltersRetrievalAndSkipsIntent() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString(), anyString())).thenReturn(List.of());
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onComplete("附件答案", 1, 2);
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        ragPipeline.executeStreaming("总结附件", "session-1", false, false,
                List.of("11111111-2222-3333-4444-555555555555", "doc-2"),
                new RagPipeline.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(RagResponse response) {
                    }

                    @Override
                    public void onError(Exception e) {
                        fail("unexpected error: " + e.getMessage());
                    }
                });

        verify(intentClassifier, never()).classify(any(), anyString());
        verify(hybridSearchService).hybridSearch(any(),
                eq("q"),
                eq("doc_id in [\"11111111-2222-3333-4444-555555555555\", \"doc-2\"]"));
    }

    @Test
    void testStreamingWithAttachedDocsFallsBackToGlobalSearchWhenFilteredEmpty() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});

        SearchResult hit = new SearchResult();
        hit.setChunkId("101");
        hit.setContent("全局内容");
        hit.setScore(0.9);
        hit.setMetadata(Map.of("doc_id", "doc-global", "source", "global.md",
                "source_url", "/knowledge/doc-global/chunks"));
        when(hybridSearchService.hybridSearch(any(), anyString(), anyString())).thenReturn(List.of());
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of(hit));
        when(documentRepository.findNameByDocId("doc-global")).thenReturn("global.md");
        when(promptService.buildUserPrompt(anyList(), anyString())).thenReturn("prompt");
        when(promptService.groupChunksByDocument(anyList())).thenAnswer(inv -> {
            List<com.ragsprout.agent.model.Chunk> chunks = inv.getArgument(0);
            return chunks.isEmpty() ? List.of() : List.of(chunks);
        });
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onComplete("全局答案[1]", 1, 2);
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        ragPipeline.executeStreaming("总结附件", "session-1", false, false,
                List.of("doc-empty"),
                new RagPipeline.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(RagResponse response) {
                        assertNotNull(response.getCitations());
                        assertEquals(1, response.getCitations().size());
                    }

                    @Override
                    public void onError(Exception e) {
                        fail("unexpected error: " + e.getMessage());
                    }
                });

        verify(hybridSearchService).hybridSearch(any(), eq("q"), eq("doc_id in [\"doc-empty\"]"));
        verify(hybridSearchService).hybridSearch(any(), eq("q"));
    }

    @Test
    void testStreamingWithOnlyInvalidDocIdsSkipsFilter() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onComplete("答案", 1, 2);
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        ragPipeline.executeStreaming("问题", "session-1", false, false,
                List.of("../evil\" or doc_id != \"x"),
                new RagPipeline.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(RagResponse response) {
                    }

                    @Override
                    public void onError(Exception e) {
                        fail("unexpected error: " + e.getMessage());
                    }
                });

        verify(hybridSearchService, never()).hybridSearch(any(), anyString(), anyString());
        verify(hybridSearchService).hybridSearch(any(), eq("q"));
    }

    @Test
    void testStreamingReplaceLastTurnDeletesPreviousPersistedTurnAndSavesAttachments() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onComplete("答案", 1, 1);
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        List<Map<String, Object>> attachments = List.of(Map.of(
                "id", "f1", "serverId", "doc-1", "name", "notes.md"));

        ragPipeline.executeStreaming("问题", "session-1", false, false, null, true, attachments,
                new RagPipeline.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onComplete(RagResponse response) {
                    }

                    @Override
                    public void onError(Exception e) {
                        fail("unexpected error: " + e.getMessage());
                    }
                });

        org.mockito.InOrder order = inOrder(sessionMemoryService, sessionRepository);
        order.verify(sessionMemoryService).removeLastTurn("session-1");
        order.verify(sessionRepository).deleteLastTurn("session-1");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("问题"),
                isNull(), isNull(), isNull(), isNull(), eq(attachments));
    }

    @Test
    void testSystemPromptBoundsLongHistory() {
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of(
                new com.ragsprout.agent.model.ChatMessage("user", "很早的问题"),
                new com.ragsprout.agent.model.ChatMessage("assistant", "长".repeat(10_000)),
                new com.ragsprout.agent.model.ChatMessage("user", "最近问题")));
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        when(promptService.getSystemPrompt()).thenReturn("sys");
        org.mockito.ArgumentCaptor<String> systemPromptCaptor =
                org.mockito.ArgumentCaptor.forClass(String.class);
        when(functionCallService.chatWithTools(systemPromptCaptor.capture(), anyString()))
                .thenReturn("答案");

        ragPipeline.execute("现在的问题", "session-1");

        String systemPrompt = systemPromptCaptor.getValue();
        assertTrue(systemPrompt.length() < 4000,
                "system prompt should bound history length: " + systemPrompt.length());
        assertTrue(systemPrompt.contains("最近问题"));
        assertFalse(systemPrompt.contains("长".repeat(900)),
                "long assistant message should be truncated before entering the prompt");
    }

    @Test
    void testStreamingCompletionReportsTokenUsage() {
        when(promptService.getSystemPrompt()).thenReturn("sys");
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of());
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("q");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(3);
            cb.onToken("答案");
            cb.onComplete("答案", 120, 45);
            return null;
        }).when(siliconFlowClient).streamChat(anyString(), anyString(), anyBoolean(),
                any(SiliconFlowClient.StreamCallback.class));

        java.util.concurrent.atomic.AtomicReference<RagResponse> completed =
                new java.util.concurrent.atomic.AtomicReference<>();
        ragPipeline.executeStreaming("我的问题", "session-1", new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
                completed.set(response);
            }

            @Override
            public void onError(Exception e) {
            }
        });

        assertNotNull(completed.get());
        assertNotNull(completed.get().getUsage());
        assertEquals(120, completed.get().getUsage().getPromptTokens());
        assertEquals(45, completed.get().getUsage().getCompletionTokens());
        assertEquals(165, completed.get().getUsage().getTotalTokens());
    }

    @Test
    void testStreamingToolCompletionReportsTokenUsage() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_TOOL, 0.95));
        when(promptService.getSystemPrompt()).thenReturn("sys");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(2);
            cb.onToken("工具结果");
            cb.onComplete("工具结果", 50, 20);
            return null;
        }).when(functionCallService).chatWithToolsStreaming(anyString(), anyString(),
                any(SiliconFlowClient.StreamCallback.class));

        java.util.concurrent.atomic.AtomicReference<RagResponse> completed =
                new java.util.concurrent.atomic.AtomicReference<>();
        ragPipeline.executeStreaming("查一下订单", "session-1", new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
                completed.set(response);
            }

            @Override
            public void onError(Exception e) {
            }
        });

        assertNotNull(completed.get());
        assertNotNull(completed.get().getUsage());
        assertEquals(50, completed.get().getUsage().getPromptTokens());
        assertEquals(20, completed.get().getUsage().getCompletionTokens());
    }

    @Test
    void testStreamingToolFailurePersistsQuestionAndPartialAnswer() {
        when(intentClassifier.classify(any(), anyString()))
                .thenReturn(new IntentClassifier.IntentResult(IntentClassifier.INTENT_TOOL, 0.95));
        when(promptService.getSystemPrompt()).thenReturn("sys");
        doAnswer(inv -> {
            SiliconFlowClient.StreamCallback cb = inv.getArgument(2);
            cb.onError(new RuntimeException("boom"), "部分工具结果");
            return null;
        }).when(functionCallService).chatWithToolsStreaming(anyString(), anyString(),
                any(SiliconFlowClient.StreamCallback.class));

        ragPipeline.executeStreaming("查一下订单", "session-1", new RagPipeline.StreamCallback() {
            @Override
            public void onToken(String token) {
            }

            @Override
            public void onComplete(RagResponse response) {
            }

            @Override
            public void onError(Exception e) {
            }
        });

        verify(sessionMemoryService).addMessage("session-1", "user", "查一下订单");
        verify(sessionMemoryService).addMessage("session-1", "assistant", "部分工具结果");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("查一下订单"),
                any(), any(), any(), any(), any());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("部分工具结果"),
                any(), any(), any(), any());
    }

    @Test
    void testPersistedMessageCountIncludesExistingMessages() {
        when(embeddingService.embed(anyString())).thenReturn(new double[]{0.1});
        when(hybridSearchService.hybridSearch(any(), anyString())).thenReturn(List.of());
        when(queryRewriter.rewrite(any(), anyString())).thenReturn("Test question");
        when(functionCallService.chatWithTools(anyString(), anyString())).thenReturn("Direct answer");
        when(sessionRepository.countMessages("session-1")).thenReturn(4);

        ragPipeline.execute("Test question", "session-1");

        verify(sessionRepository).updateSessionOnMessage("session-1", "Test question", 6);
    }

    @Test
    void agentEnabledDispatchesSyncAndStreamingToAgentService() {
        when(agentConfig.isEnabled()).thenReturn(true);
        RagResponse agentResponse = new RagResponse();
        agentResponse.setAnswer("agent answer");
        agentResponse.setIntent("agent");
        when(agentService.execute("q", "s1", false, false, null, false, null))
                .thenReturn(agentResponse);

        RagResponse result = ragPipeline.execute("q", "s1");
        assertSame(agentResponse, result);
        verify(agentService).execute("q", "s1", false, false, null, false, null);
        verifyNoInteractions(embeddingService, hybridSearchService, intentClassifier, functionCallService);

        RagPipeline.StreamCallback callback = mock(RagPipeline.StreamCallback.class);
        ragPipeline.executeStreaming("q2", "s1", true, true, List.of("d1"), true, List.of(),
                callback);
        verify(agentService).executeStreaming(eq("q2"), eq("s1"), eq(true), eq(true),
                eq(List.of("d1")), eq(true), anyList(), eq(callback));
        verifyNoInteractions(embeddingService, intentClassifier);
    }

}
