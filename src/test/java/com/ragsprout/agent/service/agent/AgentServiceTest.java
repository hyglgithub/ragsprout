package com.ragsprout.agent.service.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.AgentConfig;
import com.ragsprout.agent.exception.RagException;
import com.ragsprout.agent.model.AgentStep;
import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.model.SearchHit;
import com.ragsprout.agent.model.ToolCall;
import com.ragsprout.agent.model.ToolDefinition;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.generation.PromptService;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.rag.RagPipeline;
import com.ragsprout.agent.service.tool.ToolHandler;
import com.ragsprout.agent.service.tool.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentServiceTest {

    @Mock
    private SiliconFlowClient siliconFlowClient;
    @Mock
    private SessionMemoryService sessionMemoryService;
    @Mock
    private SessionRepository sessionRepository;
    @Mock
    private DocumentRepository documentRepository;

    private final PromptService promptService = new PromptService();
    private final ToolRegistry toolRegistry = new ToolRegistry();
    private AgentConfig config;
    private AgentService service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        config = new AgentConfig();
        config.setModel("test-agent-model");
        config.setMaxSteps(4);
        config.setToolResultMaxChars(2000);
        config.setContextBudgetChars(30000);
        service = new AgentService(siliconFlowClient, sessionMemoryService, sessionRepository,
                promptService, toolRegistry, config);
        when(sessionMemoryService.getMessages(anyString())).thenReturn(List.of());
        when(sessionRepository.countMessages(anyString())).thenReturn(0);
    }

    private static ToolHandler simpleTool(String name, java.util.function.Function<JsonObject, String> fn) {
        return new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition(name, "test tool", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return fn.apply(arguments);
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                return fn.apply(arguments);
            }
        };
    }

    private static ToolHandler searchKnowledgeFake() {
        return new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("search_knowledge", "search", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return execute(arguments, null);
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                int ref = context.getSourceRegistry().register("doc-1", "退货制度.md",
                        "/knowledge/doc-1/chunks", "c1", "退货政策：7天无理由退货", 0.92);
                JsonObject response = new JsonObject();
                JsonArray results = new JsonArray();
                JsonObject item = new JsonObject();
                item.addProperty("refIndex", ref);
                item.addProperty("docId", "doc-1");
                item.addProperty("docName", "退货制度.md");
                item.addProperty("chunkId", "c1");
                item.addProperty("score", 0.92);
                item.addProperty("content", "退货政策：7天无理由退货");
                item.addProperty("sourceUrl", "/knowledge/doc-1/chunks");
                item.addProperty("uploadTime", "2026-01-01 00:00:00");
                results.add(item);
                response.add("results", results);
                return response.toString();
            }
        };
    }

    private static SiliconFlowClient.ToolStreamResult toolResult(ToolCall... calls) {
        return toolResultWithReasoning(null, calls);
    }

    private static SiliconFlowClient.ToolStreamResult toolResultWithReasoning(
            String reasoning, ToolCall... calls) {
        SiliconFlowClient.ToolStreamResult result = new SiliconFlowClient.ToolStreamResult();
        result.setReasoning(reasoning == null ? "" : reasoning);
        result.setToolCalls(List.of(calls));
        result.setPromptTokens(20);
        result.setCompletionTokens(10);
        return result;
    }

    private static ToolCall call(String id, String name, String args) {
        return new ToolCall(id, name, args);
    }

    private static SiliconFlowClient.ToolStreamResult contentResult(String content, String reasoning) {
        SiliconFlowClient.ToolStreamResult result = new SiliconFlowClient.ToolStreamResult();
        result.setContent(content);
        result.setReasoning(reasoning == null ? "" : reasoning);
        result.setPromptTokens(30);
        result.setCompletionTokens(15);
        return result;
    }

    private static final class RoundCall {
        String systemPrompt;
        List<JsonObject> messages;
        JsonArray tools;
        boolean thinking;
    }

    private List<RoundCall> mockRounds(SiliconFlowClient.ToolStreamResult... results) {
        List<RoundCall> calls = new ArrayList<>();
        AtomicInteger index = new AtomicInteger();
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            RoundCall call = new RoundCall();
            call.systemPrompt = inv.getArgument(0);
            List<JsonObject> messages = inv.getArgument(1);
            call.messages = new ArrayList<>();
            for (JsonObject message : messages) {
                call.messages.add(message.deepCopy());
            }
            call.tools = inv.getArgument(2);
            call.thinking = inv.getArgument(4);
            calls.add(call);
            int i = index.getAndIncrement();
            if (i >= results.length) {
                throw new AssertionError("unexpected extra LLM round " + i);
            }
            return results[i];
        });
        return calls;
    }

    private final class CaptureCallback implements RagPipeline.StreamCallback {
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<String> thinkings = new CopyOnWriteArrayList<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<SearchHit> searchHits = new ArrayList<>();
        final List<String> searchQueries = new ArrayList<>();
        final List<AgentStep> steps = new CopyOnWriteArrayList<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<RagResponse> completed = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();

        @Override
        public void onToken(String token) {
            tokens.add(token);
            events.add("token:" + token);
        }

        @Override
        public void onThinking(String thinking) {
            thinkings.add(thinking);
            events.add("thinking:" + thinking);
        }

        @Override
        public void onSearch(String query, List<SearchHit> hits) {
            searchQueries.add(query);
            searchHits.addAll(hits);
        }

        @Override
        public void onStep(AgentStep step) {
            steps.add(step);
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void onComplete(RagResponse response) {
            completed.set(response);
        }

        @Override
        public void onError(Exception e) {
            error.set(e);
        }
    }

    @Test
    void singleRoundAnswerStreamsTokensAndReportsUsage() {
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            cb.onContentDelta("你好");
            cb.onContentDelta("，世界");
            SiliconFlowClient.ToolStreamResult result = contentResult("你好，世界", null);
            result.setPromptTokens(11);
            result.setCompletionTokens(7);
            return result;
        });

        RagResponse response = service.execute("介绍一下你自己", "session-1");

        assertEquals("你好，世界", response.getAnswer());
        assertEquals("agent", response.getIntent());
        assertNotNull(response.getSteps());
        assertTrue(response.getSteps().isEmpty());
        assertNotNull(response.getWebSources());
        assertEquals(11, response.getUsage().getPromptTokens());
        assertEquals(7, response.getUsage().getCompletionTokens());
        verify(sessionMemoryService).addMessage("session-1", "user", "介绍一下你自己");
        verify(sessionMemoryService).addMessage("session-1", "assistant", "你好，世界");
    }

    @Test
    void streamingCallbackReceivesTokensWithoutDuplication() {
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            cb.onThinkingDelta("先");
            cb.onThinkingDelta("思考");
            cb.onContentDelta("你");
            cb.onContentDelta("好");
            return contentResult("你好", "先思考");
        });
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("介绍一下你自己", "session-1", false, false, null, false, null, callback);

        assertEquals(List.of("你", "好"), callback.tokens);
        assertEquals("先思考", String.join("", callback.thinkings));
        assertNotNull(callback.completed.get());
        assertEquals("你好", callback.completed.get().getAnswer());
        assertNull(callback.error.get());
    }

    @Test
    void toolRoundThenFinalAnswerBuildsCitationsStepsAndSearchEvents() {
        toolRegistry.register(searchKnowledgeFake());
        List<RoundCall> rounds = mockRounds(
                toolResultWithReasoning("先检索退货政策",
                        call("call_1", "search_knowledge", "{\"query\":\"退货政策\"}")),
                contentResult("退货政策是 7 天无理由退货[1]。", "最终轮思考"));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("退货政策是什么？", "session-1", false, false, null, false, null, callback);

        assertNull(callback.error.get());
        RagResponse response = callback.completed.get();
        assertNotNull(response);
        assertEquals("退货政策是 7 天无理由退货[1]。", response.getAnswer());
        assertEquals("agent", response.getIntent());
        assertEquals(1, response.getCitations().size());
        assertEquals("退货制度.md", response.getCitations().get(0).getSource());
        assertEquals("/knowledge/doc-1/chunks", response.getCitations().get(0).getSourceUrl());
        assertEquals(1, response.getSteps().size());
        AgentStep step = response.getSteps().get(0);
        assertEquals("search_knowledge", step.getTool());
        assertEquals("success", step.getStatus());
        assertEquals(1, step.getHits());
        assertEquals(List.of("退货制度.md"), step.getHitSources());
        assertEquals("先检索退货政策", step.getReasoning());
        assertEquals(50, response.getUsage().getPromptTokens());
        assertEquals(25, response.getUsage().getCompletionTokens());

        // 中间轮 reasoning 归属步骤，不进入主思考块；只有最终轮 reasoning 透传 thinking
        assertEquals(1, callback.thinkings.size());
        assertEquals("最终轮思考", callback.thinkings.get(0));
        assertEquals(List.of("退货政策"), callback.searchQueries);
        assertEquals(1, callback.searchHits.size());
        assertEquals("c1", callback.searchHits.get(0).getChunkId());
        // step 事件：running -> success
        assertEquals(2, callback.steps.size());
        assertEquals("running", callback.steps.get(0).getStatus());
        assertEquals("success", callback.steps.get(1).getStatus());

        // 第二轮 LLM 请求包含 assistant tool_calls 与 tool 消息
        assertEquals(2, rounds.size());
        List<JsonObject> secondMessages = rounds.get(1).messages;
        assertEquals(3, secondMessages.size());
        assertEquals("assistant", secondMessages.get(1).get("role").getAsString());
        assertTrue(secondMessages.get(1).has("tool_calls"));
        assertEquals("tool", secondMessages.get(2).get("role").getAsString());
        assertEquals("call_1", secondMessages.get(2).get("tool_call_id").getAsString());
        assertTrue(secondMessages.get(2).get("content").getAsString().contains("退货政策"));
        // 持久化步骤与知识库检索命中
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), anyString(), anyList(),
                eq("最终轮思考"), any(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1),
                isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1));
    }

    @Test
    void multipleToolCallsInOneRoundExecuteInParallelAndKeepOrder() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getOrderStatus", "order", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                try {
                    barrier.await(3, TimeUnit.SECONDS);
                } catch (Exception e) {
                    return "{\"error\":\"not parallel\"}";
                }
                return "{\"tool\":\"order\",\"orderId\":\"" + arguments.get("orderId").getAsString() + "\"}";
            }
        });
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getUserAnnualLeave", "leave", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                try {
                    barrier.await(3, TimeUnit.SECONDS);
                } catch (Exception e) {
                    return "{\"error\":\"not parallel\"}";
                }
                return "{\"tool\":\"leave\",\"employeeId\":\"" + arguments.get("employeeId").getAsString() + "\"}";
            }
        });
        List<RoundCall> rounds = mockRounds(
                toolResult(
                        call("call_a", "getOrderStatus", "{\"orderId\":\"ORD-1\"}"),
                        call("call_b", "getUserAnnualLeave", "{\"employeeId\":\"EMP-1\"}")),
                contentResult("订单已发货，年假剩 7 天。", null));

        RagResponse response = service.execute("查订单和年假");

        assertEquals("订单已发货，年假剩 7 天。", response.getAnswer());
        assertEquals(2, response.getSteps().size());
        assertEquals("success", response.getSteps().get(0).getStatus());
        assertEquals("success", response.getSteps().get(1).getStatus());
        assertNull(response.getSteps().get(0).getError());
        List<JsonObject> secondMessages = rounds.get(1).messages;
        assertEquals(4, secondMessages.size());
        assertEquals("call_a", secondMessages.get(2).get("tool_call_id").getAsString());
        assertEquals("call_b", secondMessages.get(3).get("tool_call_id").getAsString());
        assertTrue(secondMessages.get(2).get("content").getAsString().contains("ORD-1"));
        assertTrue(secondMessages.get(3).get("content").getAsString().contains("EMP-1"));
    }

    @Test
    void toolErrorIsFedBackToModelAndLoopContinues() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> {
            throw new IllegalStateException("boom");
        }));
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-9\"}")),
                contentResult("订单查询暂时失败，请稍后重试。", null));

        RagResponse response = service.execute("查订单");

        assertEquals("订单查询暂时失败，请稍后重试。", response.getAnswer());
        assertEquals(1, response.getSteps().size());
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("boom"));
        String toolContent = rounds.get(1).messages.get(2).get("content").getAsString();
        assertTrue(toolContent.contains("\"error\""));
        assertTrue(toolContent.contains("boom"));
    }

    @Test
    void unknownToolAndInvalidArgsReturnStructuredError() {
        mockRounds(
                toolResult(
                        call("call_x", "not_exists", "{}"),
                        call("call_y", "getOrderStatus", "{not-json")),
                contentResult("无法完成工具调用。", null));
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"ok\":true}"));

        RagResponse response = service.execute("随便");

        assertEquals("无法完成工具调用。", response.getAnswer());
        assertEquals(2, response.getSteps().size());
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("未知的工具"));
        assertEquals("error", response.getSteps().get(1).getStatus());
        assertTrue(response.getSteps().get(1).getError().contains("参数"));
    }

    @Test
    void maxStepsForcesFinalCallWithoutTools() {
        config.setMaxSteps(1);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}")),
                contentResult("根据已有信息：订单已发货。", null));

        RagResponse response = service.execute("查订单");

        assertEquals("根据已有信息：订单已发货。", response.getAnswer());
        assertEquals(2, rounds.size());
        assertNotNull(rounds.get(0).tools);
        assertTrue(rounds.get(0).tools.size() > 0);
        // 强制收尾轮不带工具，并在系统提示中要求直接回答
        assertTrue(rounds.get(1).tools == null || rounds.get(1).tools.isEmpty());
        assertTrue(rounds.get(1).systemPrompt.contains("不要再调用工具"));
        assertEquals(1, response.getSteps().size());
    }

    @Test
    void webToolsAreNotRegisteredOrExecutedWhenSearchDisabled() {
        AtomicInteger webCalls = new AtomicInteger();
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"ok\":true}"));
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("web_search", "web", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                webCalls.incrementAndGet();
                return "{\"results\":[]}";
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_w", "web_search", "{\"query\":\"最新消息\"}")),
                contentResult("无法联网查询。", null));

        RagResponse response = service.execute("最新消息");

        assertEquals(0, webCalls.get(), "search=false 时必须拒绝伪造的联网工具调用");
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("联网搜索未开启"));
        JsonArray firstRoundTools = rounds.get(0).tools;
        for (int i = 0; i < firstRoundTools.size(); i++) {
            String name = firstRoundTools.get(i).getAsJsonObject()
                    .getAsJsonObject("function").get("name").getAsString();
            assertNotEquals("web_search", name);
        }
    }

    @Test
    void webToolsRunWhenSearchEnabled() {
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("web_search", "web", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                assertTrue(context.isWebSearchEnabled());
                JsonObject item = new JsonObject();
                item.addProperty("title", "新闻标题");
                item.addProperty("url", "https://example.com/news");
                item.addProperty("site_name", "Example");
                item.addProperty("date", "2026-12-18T00:00:00Z");
                item.addProperty("snippet", "摘要");
                item.addProperty("site_icon", "https://example.com/icon.png");
                JsonArray results = new JsonArray();
                results.add(item);
                JsonObject response = new JsonObject();
                response.add("results", results);
                return response.toString();
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_w", "web_search", "{\"query\":\"今天新闻\"}")),
                contentResult("根据网页报道……", null));

        RagResponse response = executeStreamingSyncWithSearch("今天新闻", true);

        assertEquals("error".equals(response.getSteps().get(0).getStatus()), false);
        assertEquals(1, response.getWebSources().size());
        assertEquals("https://example.com/news", response.getWebSources().get(0).getUrl());
        assertEquals("新闻标题", response.getWebSources().get(0).getTitle());
        assertTrue(response.getCitations().isEmpty(), "网页来源不参与 [n] 知识库引用");
        JsonArray firstRoundTools = rounds.get(0).tools;
        boolean hasWeb = false;
        for (int i = 0; i < firstRoundTools.size(); i++) {
            String name = firstRoundTools.get(i).getAsJsonObject()
                    .getAsJsonObject("function").get("name").getAsString();
            if ("web_search".equals(name)) {
                hasWeb = true;
            }
        }
        assertTrue(hasWeb);
    }

    private RagResponse executeStreamingSyncWithSearch(String question, boolean search) {
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming(question, null, false, search, null, false, null, callback);
        assertNull(callback.error.get());
        return callback.completed.get();
    }

    @Test
    void cancellationBeforeRoundPreventsLlmCallsAndPersistsInterrupted() {
        CaptureCallback callback = new CaptureCallback();
        callback.cancelled.set(true);

        service.executeStreaming("问题", "session-1", false, false, null, false, null, callback);

        verify(siliconFlowClient, never()).streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any());
        assertNull(callback.completed.get());
        assertNull(callback.error.get());
        verify(sessionMemoryService).addMessage("session-1", "user", "问题");
        verify(sessionMemoryService, never()).addMessage(eq("session-1"), eq("assistant"), anyString());
    }

    @Test
    void cancellationAfterToolRoundStopsBeforeNextLlmCall() {
        CaptureCallback callback = new CaptureCallback();
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getOrderStatus", "order", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                callback.cancelled.set(true);
                return "{\"status\":\"已发货\"}";
            }
        });
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}")));

        service.executeStreaming("查订单", "session-1", false, false, null, false, null, callback);

        assertEquals(1, rounds.size(), "取消后不应再发起下一轮 LLM 调用");
        assertNull(callback.completed.get());
        assertNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("查订单"),
                any(), any(), any(), any(), any());
    }

    @Test
    void greetingFastPathSkipsLlmUnlessDocIdsOrSearchPresent() {
        RagResponse response = service.execute("你好", null);
        assertEquals("您好！请问有什么可以帮您的？", response.getAnswer());
        assertEquals("agent", response.getIntent());
        verify(siliconFlowClient, never()).streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any());

        mockRounds(contentResult("你好，我是知芽。", null));
        RagResponse withAttachments = executeWithDocs("你好", List.of("doc-1"));
        assertEquals("你好，我是知芽。", withAttachments.getAnswer());
        verify(siliconFlowClient, times(1)).streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any());
    }

    private RagResponse executeWithDocs(String question, List<String> docIds) {
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming(question, null, false, false, docIds, false, null, callback);
        assertNull(callback.error.get());
        return callback.completed.get();
    }

    @Test
    void replaceLastTurnDeletesPreviousTurnAndPersistsStepsAndAttachments() {
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of(
                new com.ragsprout.agent.model.ChatMessage("user", "旧的提问内容"),
                new com.ragsprout.agent.model.ChatMessage("assistant", "旧的回答内容")));
        toolRegistry.register(searchKnowledgeFake());
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_1", "search_knowledge", "{\"query\":\"退货\"}")),
                contentResult("见资料[1]。", null));
        List<Map<String, Object>> attachments = List.of(Map.of("id", "f1", "serverId", "doc-1", "name", "notes.md"));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("退货政策", "session-1", false, false, null, true, attachments, callback);

        assertNotNull(callback.completed.get());
        assertFalse(rounds.get(0).systemPrompt.contains("旧的提问内容"),
                "replaceLastTurn 时本轮上下文不应再包含被替换的旧问答");
        org.mockito.InOrder order = inOrder(sessionMemoryService, sessionRepository);
        order.verify(sessionMemoryService).removeLastTurn("session-1");
        order.verify(sessionMemoryService).addMessage("session-1", "user", "退货政策");
        order.verify(sessionMemoryService).addMessage("session-1", "assistant", "见资料[1]。");
        order.verify(sessionRepository).deleteLastTurn("session-1");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("退货政策"),
                isNull(), isNull(), isNull(), isNull(), eq(attachments));
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("见资料[1]。"),
                anyList(), isNull(), isNull(), argThat(arg -> arg instanceof List),
                isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1));
    }

    @Test
    void streamErrorPersistsPartialAnswerAndReturnsError() {
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            cb.onContentDelta("部分回答");
            SiliconFlowClient.ToolStreamResult result = contentResult("部分回答", null);
            result.setError(new RuntimeException("HTTP 429: busy"));
            return result;
        });
        CaptureCallback callback = new CaptureCallback();

        service.executeStreaming("问题", "session-1", false, false, null, false, null, callback);

        assertNotNull(callback.error.get());
        assertTrue(callback.error.get().getMessage().contains("HTTP 429"));
        assertNull(callback.completed.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("部分回答"),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void toolOutputTruncationKeepsLimit() {
        String longText = "a".repeat(5000);
        String truncated = AgentService.truncateToolResult(longText, 2000);
        assertTrue(truncated.length() <= 2000);
        assertTrue(truncated.endsWith("…[结果过长已截断]"));
        assertEquals("short", AgentService.truncateToolResult("short", 2000));
        assertEquals("", AgentService.truncateToolResult(null, 2000));
    }

    @Test
    void contextBudgetTruncatesOldestToolResultsFirst() {
        List<JsonObject> messages = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            JsonObject tool = new JsonObject();
            tool.addProperty("role", "tool");
            tool.addProperty("tool_call_id", "call_" + i);
            tool.addProperty("content", "x".repeat(600));
            messages.add(tool);
        }
        AgentService.enforceContextBudget(messages, 1200);

        int total = 0;
        for (JsonObject msg : messages) {
            total += msg.get("content").getAsString().length();
        }
        assertTrue(total <= 1200, "total tool content should fit budget: " + total);
        // 最早的被替换为占位提示，最新的尽量保留
        assertEquals("[早期工具结果已因上下文预算被截断]",
                messages.get(0).get("content").getAsString());
        assertEquals("x".repeat(600), messages.get(3).get("content").getAsString());
    }

    @Test
    void maxStepsZeroTreatedAsOne() {
        config.setMaxSteps(0);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"ok\":true}"));
        List<RoundCall> rounds = mockRounds(
                toolResult(call("call_1", "getOrderStatus", "{\"orderId\":\"1\"}")),
                contentResult("最终回答", null));
        RagResponse response = service.execute("查订单");
        assertEquals("最终回答", response.getAnswer());
        assertEquals(2, rounds.size());
    }

    @Test
    void multipleSearchCallsAcrossStepsDedupeCitations() {
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("search_knowledge", "search", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                SourceRegistry registry = context.getSourceRegistry();
                int ref1 = registry.register("doc-1", "手册.md", "/knowledge/doc-1/chunks", "c1", "内容一", 0.9);
                int ref2 = registry.register("doc-1", "手册.md", "/knowledge/doc-1/chunks", "c2", "内容二", 0.8);
                int ref3 = registry.register("doc-2", "规范.md", "/knowledge/doc-2/chunks", "c3", "规范内容", 0.7);
                JsonObject response = new JsonObject();
                JsonArray results = new JsonArray();
                results.add(hit("doc-1", "手册.md", "c1", ref1, "内容一", "/knowledge/doc-1/chunks"));
                results.add(hit("doc-1", "手册.md", "c2", ref2, "内容二", "/knowledge/doc-1/chunks"));
                results.add(hit("doc-2", "规范.md", "c3", ref3, "规范内容", "/knowledge/doc-2/chunks"));
                response.add("results", results);
                return response.toString();
            }
        });
        mockRounds(
                toolResult(call("call_1", "search_knowledge", "{\"query\":\"手册\"}")),
                toolResult(call("call_2", "search_knowledge", "{\"query\":\"规范\"}")),
                contentResult("手册要求内容一[1]，规范要求规范内容[2]。", null));

        RagResponse response = service.execute("对比手册和规范");

        assertEquals(2, response.getSteps().size());
        assertEquals(2, response.getCitations().size());
        assertEquals(1, response.getCitations().get(0).getIndex());
        assertEquals("手册.md", response.getCitations().get(0).getSource());
        assertEquals(2, response.getCitations().get(1).getIndex());
        assertEquals("规范.md", response.getCitations().get(1).getSource());
        assertTrue(response.getCitations().get(0).getChunkContent().contains("内容一"));
        assertTrue(response.getCitations().get(0).getChunkContent().contains("内容二"));
    }

    @Test
    void mixedRoundReasoningStaysInStepAndDoesNotLeakToMainThinking() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        AtomicInteger index = new AtomicInteger();
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            int i = index.getAndIncrement();
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            if (i == 0) {
                cb.onThinkingDelta("中间思考");
                cb.onToolCallDelta();
                cb.onContentDelta("先查订单");
                SiliconFlowClient.ToolStreamResult result = toolResultWithReasoning("中间思考",
                        call("c1", "getOrderStatus", "{\"orderId\":\"1\"}"));
                result.setContent("先查订单");
                return result;
            }
            cb.onThinkingDelta("最终思考");
            cb.onContentDelta("订单已发货。");
            return contentResult("订单已发货。", "最终思考");
        });
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("查订单", "session-1", true, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(List.of("先查订单", "订单已发货。"), callback.tokens);
        assertEquals(List.of("最终思考"), callback.thinkings,
                "混合轮的中间 reasoning 只能归属步骤，不得进入主思考块");
        assertEquals("中间思考", callback.completed.get().getSteps().get(0).getReasoning());
    }

    @Test
    void cancellationAfterToolRoundPersistsCompletedStepsWithoutAnswer() {
        CaptureCallback callback = new CaptureCallback();
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getOrderStatus", "order", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                callback.cancelled.set(true);
                return "{\"status\":\"已发货\"}";
            }
        });
        mockRounds(toolResult(call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}")));

        service.executeStreaming("查订单", "session-1", false, false, null, false, null, callback);

        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1
                        && "success".equals(((AgentStep) ((List<?>) arg).get(0)).getStatus())
                        && "getOrderStatus".equals(((AgentStep) ((List<?>) arg).get(0)).getTool())));
        verify(sessionMemoryService, never()).addMessage(eq("session-1"), eq("assistant"), anyString());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("查订单"),
                any(), any(), any(), any(), any());
    }

    @Test
    void cancelledFinalRoundWithOnlyThinkingPersistsThinking() {
        CaptureCallback callback = new CaptureCallback();
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            cb.onThinkingDelta("思考中");
            callback.cancelled.set(true);
            return contentResult("", "思考中");
        });

        service.executeStreaming("问题", "session-1", true, false, null, false, null, callback);

        assertNull(callback.completed.get());
        assertNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), eq("思考中"), any(), isNull(), isNull(), isNull());
        verify(sessionMemoryService, never()).addMessage(eq("session-1"), eq("assistant"), anyString());
    }

    @Test
    void streamErrorWithoutPartialAnswerPersistsCompletedSteps() {
        toolRegistry.register(searchKnowledgeFake());
        AtomicInteger index = new AtomicInteger();
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            if (index.getAndIncrement() == 0) {
                return toolResult(call("call_1", "search_knowledge", "{\"query\":\"退货政策\"}"));
            }
            SiliconFlowClient.ToolStreamResult result = contentResult("", null);
            result.setError(new RuntimeException("HTTP 500: upstream"));
            return result;
        });
        CaptureCallback callback = new CaptureCallback();

        service.executeStreaming("退货政策", "session-1", false, false, null, false, null, callback);

        assertNotNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1),
                isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1
                        && "search_knowledge".equals(((AgentStep) ((List<?>) arg).get(0)).getTool())));
    }

    @Test
    void toolResultsAreTruncatedEndToEndAndOldestTrimmedByBudget() {
        config.setToolResultMaxChars(100);
        config.setContextBudgetChars(150);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "x".repeat(500)));
        List<RoundCall> rounds = mockRounds(
                toolResult(call("c1", "getOrderStatus", "{\"orderId\":\"1\"}")),
                toolResult(call("c2", "getOrderStatus", "{\"orderId\":\"2\"}")),
                toolResult(call("c3", "getOrderStatus", "{\"orderId\":\"3\"}")),
                contentResult("done", null));

        RagResponse response = service.execute("q");

        assertEquals("done", response.getAnswer());
        String first = toolContent(rounds.get(1).messages, "c1");
        assertEquals(100, first.length());
        assertTrue(first.endsWith("…[结果过长已截断]"));
        assertEquals("…[结果过长已截断]", first.substring(first.indexOf("…")));
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(rounds.get(2).messages, "c1"));
        assertEquals(100, toolContent(rounds.get(2).messages, "c2").length());
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(rounds.get(3).messages, "c1"));
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(rounds.get(3).messages, "c2"));
        assertEquals(100, toolContent(rounds.get(3).messages, "c3").length());
    }

    private static String toolContent(List<JsonObject> messages, String toolCallId) {
        for (JsonObject message : messages) {
            if (message.has("role") && "tool".equals(message.get("role").getAsString())
                    && message.has("tool_call_id")
                    && toolCallId.equals(message.get("tool_call_id").getAsString())) {
                return message.get("content").getAsString();
            }
        }
        throw new AssertionError("tool message not found: " + toolCallId);
    }

    @Test
    void searchEventsAcrossParallelToolCallsAreOrderedByRefIndex() {
        CountDownLatch firstRegistered = new CountDownLatch(1);
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("search_knowledge", "search", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                String query = arguments.get("query").getAsString();
                SourceRegistry registry = context.getSourceRegistry();
                JsonObject response = new JsonObject();
                JsonArray results = new JsonArray();
                int ref;
                if ("规范".equals(query)) {
                    ref = registry.register("doc-2", "规范.md", "/knowledge/doc-2/chunks",
                            "c3", "规范内容", 0.9);
                    firstRegistered.countDown();
                    results.add(hit("doc-2", "规范.md", "c3", ref, "规范内容", "/knowledge/doc-2/chunks"));
                } else {
                    try {
                        assertTrue(firstRegistered.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    ref = registry.register("doc-1", "手册.md", "/knowledge/doc-1/chunks",
                            "c2", "手册内容", 0.8);
                    results.add(hit("doc-1", "手册.md", "c2", ref, "手册内容", "/knowledge/doc-1/chunks"));
                }
                response.add("results", results);
                return response.toString();
            }
        });
        mockRounds(
                toolResult(
                        call("call_1", "search_knowledge", "{\"query\":\"手册\"}"),
                        call("call_2", "search_knowledge", "{\"query\":\"规范\"}")),
                contentResult("规范要求规范内容[1]，手册要求手册内容[2]。", null));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("对比手册和规范", "session-1", false, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(List.of("规范", "手册"), callback.searchQueries);
        assertEquals(2, callback.searchHits.size());
        assertEquals("规范.md", callback.searchHits.get(0).getName());
        assertEquals("手册.md", callback.searchHits.get(1).getName());
        RagResponse response = callback.completed.get();
        assertEquals(2, response.getCitations().size());
        assertEquals(1, response.getCitations().get(0).getIndex());
        assertEquals("规范.md", response.getCitations().get(0).getSource());
        assertEquals(2, response.getCitations().get(1).getIndex());
        assertEquals("手册.md", response.getCitations().get(1).getSource());
    }

    @Test
    void concurrentRequestsIsolateWebSearchGatingAndInterceptBothWebTools() throws Exception {
        AtomicInteger webSearchCalls = new AtomicInteger();
        AtomicInteger fetchCalls = new AtomicInteger();
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("web_search", "web", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                webSearchCalls.incrementAndGet();
                assertTrue(context.isWebSearchEnabled());
                return "{\"results\":[]}";
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("fetch_url", "fetch", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                fetchCalls.incrementAndGet();
                assertTrue(context.isWebSearchEnabled());
                JsonObject response = new JsonObject();
                response.addProperty("url", arguments.get("url").getAsString());
                response.addProperty("title", "Page");
                response.addProperty("content", "Body");
                return response.toString();
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        java.util.Map<String, AtomicInteger> roundsByKey = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Map<String, List<String>> toolNamesByKey = new java.util.concurrent.ConcurrentHashMap<>();
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            String sys = inv.getArgument(0);
            boolean web = sys.contains("本次允许联网");
            String key = web ? "web" : "noweb";
            JsonArray tools = inv.getArgument(2);
            List<String> names = new ArrayList<>();
            if (tools != null) {
                for (int i = 0; i < tools.size(); i++) {
                    names.add(tools.get(i).getAsJsonObject()
                            .getAsJsonObject("function").get("name").getAsString());
                }
            }
            List<String> recorded = toolNamesByKey.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
            if (recorded.isEmpty()) {
                recorded.addAll(names);
            }
            int round = roundsByKey.computeIfAbsent(key, k -> new AtomicInteger()).getAndIncrement();
            if (round == 0) {
                return toolResult(
                        call("w_" + key + "_1", "web_search", "{\"query\":\"q\"}"),
                        call("w_" + key + "_2", "fetch_url", "{\"url\":\"https://example.com/a\"}"));
            }
            return contentResult(key + " done", null);
        });

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            java.util.concurrent.Future<CaptureCallback> webFuture = pool.submit(() -> {
                start.await(3, TimeUnit.SECONDS);
                CaptureCallback cb = new CaptureCallback();
                service.executeStreaming("联网问题", "session-web", false, true, null, false, null, cb);
                return cb;
            });
            java.util.concurrent.Future<CaptureCallback> plainFuture = pool.submit(() -> {
                start.await(3, TimeUnit.SECONDS);
                CaptureCallback cb = new CaptureCallback();
                service.executeStreaming("不联网问题", "session-plain", false, false, null, false, null, cb);
                return cb;
            });
            CaptureCallback webResult = webFuture.get(10, TimeUnit.SECONDS);
            CaptureCallback plainResult = plainFuture.get(10, TimeUnit.SECONDS);

            assertNull(webResult.error.get());
            assertNull(plainResult.error.get());
            assertEquals("web done", webResult.completed.get().getAnswer());
            assertEquals("noweb done", plainResult.completed.get().getAnswer());
            assertEquals(2, webResult.completed.get().getSteps().size());
            assertEquals("success", webResult.completed.get().getSteps().get(0).getStatus());
            assertEquals("success", webResult.completed.get().getSteps().get(1).getStatus());
            assertEquals(1, webResult.completed.get().getWebSources().size());
            assertEquals(1, webSearchCalls.get());
            assertEquals(1, fetchCalls.get());

            assertEquals(2, plainResult.completed.get().getSteps().size());
            assertEquals("error", plainResult.completed.get().getSteps().get(0).getStatus());
            assertEquals("error", plainResult.completed.get().getSteps().get(1).getStatus());
            assertTrue(plainResult.completed.get().getSteps().get(0).getError().contains("联网搜索未开启"));
            assertTrue(plainResult.completed.get().getSteps().get(1).getError().contains("联网搜索未开启"));
            assertTrue(plainResult.completed.get().getWebSources().isEmpty());

            assertTrue(toolNamesByKey.get("web").contains("web_search"));
            assertTrue(toolNamesByKey.get("web").contains("fetch_url"));
            assertFalse(toolNamesByKey.get("noweb").contains("web_search"));
            assertFalse(toolNamesByKey.get("noweb").contains("fetch_url"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fetchUrlSuccessCreatesDedupedWebSourceCard() {
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("fetch_url", "fetch", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                JsonObject response = new JsonObject();
                response.addProperty("url", arguments.get("url").getAsString());
                response.addProperty("title", "示例页面");
                response.addProperty("content", "页面正文");
                return response.toString();
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        mockRounds(
                toolResult(
                        call("f1", "fetch_url", "{\"url\":\"https://example.com/page\"}"),
                        call("f2", "fetch_url", "{\"url\":\"https://example.com/page\"}")),
                contentResult("网页内容显示……", null));

        RagResponse response = executeStreamingSyncWithSearch("抓取页面", true);

        assertEquals(2, response.getSteps().size());
        assertEquals(1, response.getWebSources().size());
        assertEquals("示例页面", response.getWebSources().get(0).getTitle());
        assertEquals("https://example.com/page", response.getWebSources().get(0).getUrl());
        assertEquals("example.com", response.getWebSources().get(0).getSiteName());
        assertTrue(response.getCitations().isEmpty());
    }

    @Test
    void mixedKnowledgeAndWebToolResultsOnlyKnowledgeGetsCitations() {
        toolRegistry.register(searchKnowledgeFake());
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("web_search", "web", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                JsonObject item = new JsonObject();
                item.addProperty("title", "网页标题");
                item.addProperty("url", "https://example.com/web");
                item.addProperty("siteName", "Example");
                JsonArray results = new JsonArray();
                results.add(item);
                JsonObject response = new JsonObject();
                response.add("results", results);
                return response.toString();
            }

            @Override
            public boolean requiresWebSearch() {
                return true;
            }
        });
        mockRounds(
                toolResult(
                        call("k1", "search_knowledge", "{\"query\":\"退货政策\"}"),
                        call("w1", "web_search", "{\"query\":\"退货新闻\"}")),
                contentResult("知识库显示 7 天无理由退货[1]，网页提到相关新闻。", null));

        RagResponse response = executeStreamingSyncWithSearch("退货政策与新闻", true);

        assertEquals(1, response.getCitations().size());
        assertEquals("退货制度.md", response.getCitations().get(0).getSource());
        assertEquals(1, response.getWebSources().size());
        assertEquals("https://example.com/web", response.getWebSources().get(0).getUrl());
        assertEquals(2, response.getSteps().size());
        assertEquals("success", response.getSteps().get(0).getStatus());
        assertEquals("success", response.getSteps().get(1).getStatus());
    }

    @Test
    void sourceRegistryNormalizesMissingUrlsAndPromptGroupingMatches() {
        SourceRegistry registry = new SourceRegistry();
        int first = registry.register("doc-1", "同名.md", "", "c1", "内容一", 0.9);
        int second = registry.register("doc-2", "同名.md", "", "c2", "内容二", 0.8);
        assertEquals(1, first);
        assertEquals(2, second);
        List<com.ragsprout.agent.model.Chunk> chunks = registry.toChunks();
        assertEquals(2, chunks.size());
        assertEquals("/knowledge/doc-1/chunks", chunks.get(0).getSourceUrl());
        assertEquals("/knowledge/doc-2/chunks", chunks.get(1).getSourceUrl());
        assertEquals(2, promptService.groupChunksByDocument(chunks).size(),
                "同名旧文档也应按 docId 映射的规范 URL 分成两组，与引用编号一致");
    }

    @Test
    void streamingGreetingEmitsTokenEvent() {
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("你好", "session-1", false, false, null, false, null, callback);

        assertEquals(List.of("您好！请问有什么可以帮您的？"), callback.tokens);
        assertNotNull(callback.completed.get());
        assertEquals("agent", callback.completed.get().getIntent());
    }

    @Test
    void cancellationDuringSameRoundStopsBeforeNextLlmCallAndPersistsSteps() throws Exception {
        CaptureCallback callback = new CaptureCallback();
        java.util.concurrent.CountDownLatch bothStarted = new java.util.concurrent.CountDownLatch(2);
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getOrderStatus", "order", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                bothStarted.countDown();
                try {
                    bothStarted.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                callback.cancelled.set(true);
                return "{\"status\":\"已发货\"}";
            }
        });
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getUserAnnualLeave", "leave", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                bothStarted.countDown();
                try {
                    bothStarted.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "{\"remainingDays\":7}";
            }
        });
        List<RoundCall> rounds = mockRounds(toolResult(
                call("c1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}"),
                call("c2", "getUserAnnualLeave", "{\"employeeId\":\"EMP-1\"}")));

        service.executeStreaming("查订单和年假", "session-1", false, false, null, false, null, callback);

        assertEquals(1, rounds.size(), "同轮工具执行中取消后不应再发起下一轮 LLM");
        assertTrue(callback.cancelled.get());
        assertNull(callback.completed.get());
        assertEquals(2, callback.steps.stream()
                .filter(step -> "success".equals(step.getStatus())).count());
        assertEquals(4, callback.steps.size(), "两个工具各有 running + success 事件");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2));
    }

    @Test
    void finalRoundThinkingIsEmittedBeforeContentTokens() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{}"));
        when(siliconFlowClient.streamChatWithTools(anyString(), anyList(), any(), anyString(),
                anyBoolean(), any())).thenAnswer(inv -> {
            SiliconFlowClient.ToolStreamCallback cb = inv.getArgument(5);
            cb.onThinkingDelta("最终");
            cb.onThinkingDelta("思考");
            cb.onContentDelta("答案");
            return contentResult("答案", "最终思考");
        });
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("问题", "session-1", true, false, null, false, null, callback);

        assertEquals(List.of("thinking:最终思考", "token:答案"), callback.events,
                "最终轮 thinking 必须先于正文 token 透传");
    }

    @Test
    void greetingFastPathIsSkippedWhenSearchEnabled() {
        mockRounds(contentResult("联网回答", null));
        RagResponse response = executeStreamingSyncWithSearch("你好", true);

        assertEquals("联网回答", response.getAnswer());
        verify(siliconFlowClient, times(1)).streamChatWithTools(anyString(), anyList(), any(),
                anyString(), anyBoolean(), any());
    }

    @Test
    void contextBudgetNeverExceedsLimitEvenWithManyPlaceholders() {
        List<JsonObject> messages = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            JsonObject tool = new JsonObject();
            tool.addProperty("role", "tool");
            tool.addProperty("tool_call_id", "c" + i);
            tool.addProperty("content", "x".repeat(200));
            messages.add(tool);
        }
        AgentService.enforceContextBudget(messages, 100);
        int total = 0;
        for (JsonObject message : messages) {
            total += message.get("content").getAsString().length();
        }
        assertTrue(total <= 100, "total " + total + " must not exceed budget");
    }

    @Test
    void preToolCancellationSkipsHandlerExecution() {
        AtomicInteger invocations = new AtomicInteger();
        toolRegistry.register(simpleTool("getOrderStatus", args -> {
            invocations.incrementAndGet();
            return "{\"ok\":true}";
        }));
        CaptureCallback callback = new CaptureCallback();
        callback.cancelled.set(true);
        ToolContext context = new ToolContext("q", List.of(), false, new SourceRegistry());
        Object outcome = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "executeSingleTool",
                call("c1", "getOrderStatus", "{\"orderId\":\"1\"}"),
                new JsonObject(), context, false, callback);
        assertNotNull(outcome);
        assertEquals("已取消",
                org.springframework.test.util.ReflectionTestUtils.getField(outcome, "error"));
        assertEquals(0, invocations.get(), "取消后不得执行工具处理器");
    }

    @Test
    void readDocumentAndChunkContextEmitSearchEventsAndPersistHits() {
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("read_document", "read", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                int ref = context.getSourceRegistry().register("doc-1", "手册.md",
                        "/knowledge/doc-1/chunks", "10", "切片内容", 0.0);
                JsonObject response = new JsonObject();
                response.addProperty("docId", "doc-1");
                response.addProperty("docName", "手册.md");
                response.addProperty("totalChunks", 1);
                JsonArray chunks = new JsonArray();
                JsonObject chunk = new JsonObject();
                chunk.addProperty("chunkId", "10");
                chunk.addProperty("content", "切片内容");
                chunk.addProperty("refIndex", ref);
                chunks.add(chunk);
                response.add("chunks", chunks);
                return response.toString();
            }
        });
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("get_chunk_context", "context", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                int ref = context.getSourceRegistry().register("doc-1", "手册.md",
                        "/knowledge/doc-1/chunks", "11", "相邻内容", 0.0);
                JsonObject response = new JsonObject();
                response.addProperty("chunkId", "11");
                response.addProperty("docId", "doc-1");
                response.addProperty("docName", "手册.md");
                JsonArray chunks = new JsonArray();
                JsonObject chunk = new JsonObject();
                chunk.addProperty("chunkId", "11");
                chunk.addProperty("content", "相邻内容");
                chunk.addProperty("isCurrent", true);
                chunk.addProperty("refIndex", ref);
                chunks.add(chunk);
                response.add("chunks", chunks);
                return response.toString();
            }
        });
        mockRounds(
                toolResult(
                        call("c1", "read_document", "{\"docId\":\"doc-1\"}"),
                        call("c2", "get_chunk_context", "{\"chunkId\":\"11\"}")),
                contentResult("根据手册内容回答[1]。", null));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("手册讲了什么", "session-1", false, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(2, callback.searchQueries.size(), "read_document 与 get_chunk_context 都应下发 search 事件");
        assertEquals(2, callback.searchHits.size());
        assertEquals("手册.md", callback.searchHits.get(0).getName());
        assertEquals("切片内容", callback.searchHits.get(0).getChunkText());
        assertEquals("切", callback.searchHits.get(0).getChunkText().substring(0, 1));
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("根据手册内容回答[1]。"),
                anyList(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2),
                isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2));
    }

    @Test
    void interruptedToolRoundReasoningStaysInStepsNotMainThinking() {
        CaptureCallback callback = new CaptureCallback();
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return new ToolDefinition("getOrderStatus", "order", new JsonObject());
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{}";
            }

            @Override
            public String execute(JsonObject arguments, ToolContext context) {
                callback.cancelled.set(true);
                return "{\"status\":\"已发货\"}";
            }
        });
        mockRounds(toolResultWithReasoning("先查订单",
                call("c1", "getOrderStatus", "{\"orderId\":\"1\"}")));

        service.executeStreaming("查订单", "session-1", true, false, null, false, null, callback);

        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List
                        && "先查订单".equals(((AgentStep) ((List<?>) arg).get(0)).getReasoning())));
        verify(sessionRepository).markLastAssistantInterrupted("session-1");
    }

    @Test
    void refusalAnswerHasNoCitationsWhenKnowledgeSearchReturnsNothing() {
        toolRegistry.register(simpleTool("search_knowledge", args -> "{\"results\":[]}"));
        mockRounds(
                toolResult(call("c1", "search_knowledge", "{\"query\":\"不存在的信息\"}")),
                contentResult("根据现有资料无法回答该问题，请补充相关信息。", null));

        RagResponse response = service.execute("知识库里没有的问题");

        assertEquals("根据现有资料无法回答该问题，请补充相关信息。", response.getAnswer());
        assertEquals("agent", response.getIntent());
        assertEquals(1, response.getSteps().size());
        assertEquals("search_knowledge", response.getSteps().get(0).getTool());
        assertEquals(0, response.getSteps().get(0).getHits());
        assertTrue(response.getCitations().isEmpty(), "拒答不得附带引用");
    }

    @Test
    void sequentialMultiHopQuestionRemindsSecondSearchAndStopsAfterTwo() {
        toolRegistry.register(searchKnowledgeFake());
        List<RoundCall> rounds = mockRounds(
                toolResult(call("c1", "search_knowledge", "{\"query\":\"宿舍管理办法\"}")),
                toolResult(call("c2", "search_knowledge", "{\"query\":\"住宿标准\"}")),
                contentResult("宿舍管理办法规定住宿标准为 4 人间[1][2]。", null));

        RagResponse response = service.execute("请先在员工手册中确认宿舍管理办法，再说明其规定的住宿标准");

        assertEquals("宿舍管理办法规定住宿标准为 4 人间[1][1]。", response.getAnswer());
        assertEquals(3, rounds.size());
        assertTrue(rounds.get(0).systemPrompt.contains("【引用纪律】"));
        List<JsonObject> afterFirst = rounds.get(1).messages;
        assertEquals(1, afterFirst.stream()
                .filter(m -> "user".equals(m.get("role").getAsString())
                        && m.get("content").getAsString().contains("【继续检索】"))
                .count(), "首轮仅一次知识库检索后应追加继续检索提醒");
        List<JsonObject> afterSecond = rounds.get(2).messages;
        assertEquals(1, afterSecond.stream()
                .filter(m -> "user".equals(m.get("role").getAsString())
                        && m.get("content").getAsString().contains("【继续检索】"))
                .count(), "完成两次知识库检索后不应重复追加提醒");
    }

    private static JsonObject hit(String docId, String docName, String chunkId, int refIndex,
                                  String content, String sourceUrl) {
        JsonObject item = new JsonObject();
        item.addProperty("refIndex", refIndex);
        item.addProperty("docId", docId);
        item.addProperty("docName", docName);
        item.addProperty("chunkId", chunkId);
        item.addProperty("score", 0.9);
        item.addProperty("content", content);
        item.addProperty("sourceUrl", sourceUrl);
        return item;
    }
}
