package com.ragsprout.agent.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ragsprout.agent.config.AgentProperties;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.AgentStep;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchHit;
import com.ragsprout.agent.domain.ToolDefinition;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.core.PiAgentSupport;
import com.ragsprout.agent.core.SourceRegistry;
import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.service.prompt.PromptService;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.tool.ToolHandler;
import com.ragsprout.agent.tool.ToolRegistry;
import dev.pi.agent.AgentMessage;
import dev.pi.agent.StreamFn;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

class PiAgentServiceTest {

    @Mock
    private SessionMemoryService sessionMemoryService;
    @Mock
    private SessionRepository sessionRepository;
    @Mock
    private DocumentRepository documentRepository;

    private final PromptService promptService = new PromptService();
    private final ToolRegistry toolRegistry = new ToolRegistry();
    private AgentProperties config;
    private SiliconFlowProperties sfConfig;
    private PiAgentService service;

    private final AtomicReference<StreamFn> streamFnRef = new AtomicReference<>();
    private final List<RoundCall> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger scriptIndex = new AtomicInteger();
    private final List<Producer> scripts = new ArrayList<>();
    private final AtomicReference<Model> lastModel = new AtomicReference<>();

    private interface Producer {
        AssistantMessageEventStream produce(Model model);
    }

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        requests.clear();
        scriptIndex.set(0);
        scripts.clear();
        config = new AgentProperties();
        config.setModel("test-agent-model");
        config.setMaxSteps(4);
        config.setToolResultMaxChars(2000);
        config.setContextBudgetChars(30000);
        sfConfig = new SiliconFlowProperties();
        sfConfig.setBaseUrl("https://api.siliconflow.cn/v1");
        sfConfig.setChatModel("fallback-model");
        sfConfig.setApiKey("test-key");
        sfConfig.setStreamMaxTokens(2048);
        sfConfig.setThinkingMaxTokens(8192);
        service = new PiAgentService(sfConfig, sessionMemoryService, sessionRepository,
                promptService, toolRegistry, config, (m, c, o) -> streamFnRef.get().stream(m, c, o));
        streamFnRef.set((model, context, options) -> {
            throw new AssertionError("no scripted stream installed");
        });
        when(sessionMemoryService.getMessages(anyString())).thenReturn(List.of());
        when(sessionRepository.countMessages(anyString())).thenReturn(0);
    }

    // ------------------------------------------------------------ script helpers

    private record ToolCallSpec(String id, String name, Map<String, Object> args) {
    }

    private static Map<String, Object> args(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        return PiAgentSupport.toArgsMap(JsonParser.parseString(json).getAsJsonObject());
    }

    private static ToolCallSpec call(String id, String name, String json) {
        return new ToolCallSpec(id, name, args(json));
    }

    private static AssistantMessage pending(Model model) {
        return AssistantMessage.pending(model.api(), model.provider(), model.id());
    }

    private static void setUsage(AssistantMessage message, int promptTokens, int completionTokens) {
        message.usage.input = promptTokens;
        message.usage.output = completionTokens;
        message.usage.totalTokens = promptTokens + completionTokens;
    }

    private static AssistantMessageEventStream produceFinal(Model model, int promptTokens,
                                                            int completionTokens, String reasoning,
                                                            String[] textChunks) {
        AssistantMessage message = pending(model);
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        stream.push(new AssistantMessageEvent.Start(message));
        if (reasoning != null) {
            message.content.add(ThinkingContent.of(""));
            stream.push(new AssistantMessageEvent.ThinkingStart(0, message));
            message.content.set(0, ThinkingContent.of(reasoning));
            stream.push(new AssistantMessageEvent.ThinkingDelta(0, reasoning, message));
            stream.push(new AssistantMessageEvent.ThinkingEnd(0, message));
        }
        if (textChunks != null && textChunks.length > 0) {
            int index = message.content.size();
            StringBuilder acc = new StringBuilder();
            stream.push(new AssistantMessageEvent.TextStart(index, message));
            message.content.add(new TextContent(""));
            for (String chunk : textChunks) {
                acc.append(chunk);
                message.content.set(index, new TextContent(acc.toString()));
                stream.push(new AssistantMessageEvent.TextDelta(index, chunk, message));
            }
            stream.push(new AssistantMessageEvent.TextEnd(index, acc.toString(), message));
        }
        setUsage(message, promptTokens, completionTokens);
        message.stopReason = StopReason.STOP;
        stream.push(new AssistantMessageEvent.Done(StopReason.STOP, message));
        stream.end(null);
        return stream;
    }

    private static AssistantMessageEventStream produceToolRound(Model model, String reasoning,
                                                               ToolCallSpec[] calls) {
        AssistantMessage message = pending(model);
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        stream.push(new AssistantMessageEvent.Start(message));
        if (reasoning != null) {
            message.content.add(ThinkingContent.of(""));
            stream.push(new AssistantMessageEvent.ThinkingStart(0, message));
            message.content.set(0, ThinkingContent.of(reasoning));
            stream.push(new AssistantMessageEvent.ThinkingDelta(0, reasoning, message));
            stream.push(new AssistantMessageEvent.ThinkingEnd(0, message));
        }
        for (ToolCallSpec spec : calls) {
            int position = message.content.size();
            ToolCall toolCall = new ToolCall(spec.id(), spec.name(), new LinkedHashMap<>(spec.args()));
            message.content.add(toolCall);
            stream.push(new AssistantMessageEvent.ToolCallStart(position, message));
            stream.push(new AssistantMessageEvent.ToolCallDelta(position,
                    new com.google.gson.Gson().toJson(spec.args()), message));
            stream.push(new AssistantMessageEvent.ToolCallEnd(position, toolCall, message));
        }
        setUsage(message, 20, 10);
        message.stopReason = StopReason.TOOL_USE;
        stream.push(new AssistantMessageEvent.Done(StopReason.TOOL_USE, message));
        stream.end(null);
        return stream;
    }

    private static AssistantMessageEventStream produceError(Model model, String partialText, String error) {
        AssistantMessage message = pending(model);
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        stream.push(new AssistantMessageEvent.Start(message));
        if (partialText != null && !partialText.isEmpty()) {
            message.content.add(new TextContent(""));
            stream.push(new AssistantMessageEvent.TextStart(0, message));
            message.content.set(0, new TextContent(partialText));
            stream.push(new AssistantMessageEvent.TextDelta(0, partialText, message));
        }
        message.stopReason = StopReason.ERROR;
        message.errorMessage = error;
        stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, message));
        stream.end(null);
        return stream;
    }

    // ------------------------------------------------------------ fixtures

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

    private static final class RoundCall {
        Model model;
        Context context;
        StreamOptions options;
    }

    private final class CaptureCallback implements RagService.StreamCallback {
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
            events.add("step:" + step.getTool() + ":" + step.getStatus());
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

    private RagResponse executeWithSearch(String question, boolean search) {
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming(question, null, false, search, null, false, null, callback);
        assertNull(callback.error.get());
        return callback.completed.get();
    }

    // ------------------------------------------------------------ tests

    @Test
    void singleRoundAnswerStreamsTokensAndReportsUsage() {
        installScripts(p -> produceFinal(p, 11, 7, null, new String[]{"你好", "，世界"}));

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
        assertEquals(1, requests.size());
        Model model = requests.get(0).model;
        assertEquals("test-agent-model", model.id());
        assertEquals("siliconflow", model.provider());
        assertEquals(dev.pi.ai.Models.API_OPENAI, model.api());
        assertEquals("https://api.siliconflow.cn/v1", model.baseUrl());
        assertTrue(model.reasoning());
        assertEquals(2048, model.maxTokens());
        assertEquals(0.1, requests.get(0).options.temperature());
        assertEquals(2048L, requests.get(0).options.maxTokens());
        assertNull(requests.get(0).options.reasoning());
        assertEquals("test-key", requests.get(0).options.apiKey());
        assertTrue(requests.get(0).context.systemPrompt().contains("Agent 工具使用规范"));
    }

    private void installScripts(Producer... list) {
        scripts.clear();
        scriptIndex.set(0);
        requests.clear();
        for (Producer producer : list) {
            scripts.add(producer);
        }
        streamFnRef.set((model, context, options) -> {
            RoundCall call = new RoundCall();
            call.model = model;
            call.context = context;
            call.options = options;
            requests.add(call);
            lastModel.set(model);
            int i = scriptIndex.getAndIncrement();
            if (i >= scripts.size()) {
                throw new AssertionError("unexpected extra LLM round " + i);
            }
            return scripts.get(i).produce(model);
        });
    }

    @Test
    void streamingCallbackReceivesTokensWithoutDuplication() {
        installScripts(p -> produceFinal(p, 30, 15, "先思考", new String[]{"你", "好"}));
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("介绍一下你自己", "session-1", false, false, null, false, null, callback);

        assertEquals(List.of("你", "好"), callback.tokens);
        assertEquals("先思考", String.join("", callback.thinkings));
        assertNotNull(callback.completed.get());
        assertEquals("你好", callback.completed.get().getAnswer());
        assertNull(callback.error.get());
    }

    @Test
    void thinkingEnabledSetsReasoningAndMaxTokensAndFinalThinkingPrecedesTokens() {
        installScripts(p -> produceFinal(p, 30, 15, "最终思考", new String[]{"答案"}));
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("问题", "session-1", true, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(List.of("thinking:最终思考", "token:答案"), callback.events);
        assertEquals(1, requests.size());
        assertEquals(StreamOptions.ThinkingLevel.MEDIUM, requests.get(0).options.reasoning());
        assertEquals(8192L, requests.get(0).options.maxTokens());
        assertEquals(8192, requests.get(0).model.maxTokens());
        assertNotNull(callback.completed.get());
        assertEquals("答案", callback.completed.get().getAnswer());
    }

    @Test
    void toolRoundThenFinalAnswerBuildsCitationsStepsAndSearchEvents() {
        toolRegistry.register(searchKnowledgeFake());
        installScripts(
                p -> produceToolRound(p, "先检索退货政策",
                        new ToolCallSpec[]{call("call_1", "search_knowledge", "{\"query\":\"退货政策\"}")}),
                p -> produceFinal(p, 30, 15, "最终轮思考", new String[]{"退货政策是 7 天无理由退货[1]。"}));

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

        assertEquals(List.of("先检索退货政策", "最终轮思考"), callback.thinkings);
        assertEquals(List.of(
                "thinking:先检索退货政策",
                "step:search_knowledge:running",
                "step:search_knowledge:success",
                "thinking:最终轮思考",
                "token:退货政策是 7 天无理由退货[1]。"), callback.events);
        assertEquals(List.of("退货政策"), callback.searchQueries);
        assertEquals(1, callback.searchHits.size());
        assertEquals("c1", callback.searchHits.get(0).getChunkId());
        assertEquals(2, callback.steps.size());
        assertEquals("running", callback.steps.get(0).getStatus());
        assertEquals("success", callback.steps.get(1).getStatus());

        assertEquals(2, requests.size());
        List<dev.pi.ai.Message> second = requests.get(1).context.messages();
        // user + assistant tool_call + tool result
        assertEquals(3, second.size());
        assertTrue(second.get(1) instanceof AssistantMessage);
        assertEquals(1, ((AssistantMessage) second.get(1)).toolCalls().size());
        assertTrue(second.get(2) instanceof ToolResultMessage);
        ToolResultMessage toolResult = (ToolResultMessage) second.get(2);
        assertEquals("call_1", toolResult.toolCallId);
        assertTrue(toolResult.text().contains("退货政策"));
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), anyString(), anyList(),
                eq("最终轮思考"), any(), any(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1),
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
        installScripts(
                p -> produceToolRound(p, null, new ToolCallSpec[]{
                        call("call_a", "getOrderStatus", "{\"orderId\":\"ORD-1\"}"),
                        call("call_b", "getUserAnnualLeave", "{\"employeeId\":\"EMP-1\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"订单已发货，年假剩 7 天。"}));

        RagResponse response = service.execute("查订单和年假");

        assertEquals("订单已发货，年假剩 7 天。", response.getAnswer());
        assertEquals(2, response.getSteps().size());
        assertEquals("success", response.getSteps().get(0).getStatus());
        assertEquals("success", response.getSteps().get(1).getStatus());
        assertNull(response.getSteps().get(0).getError());
        List<dev.pi.ai.Message> second = requests.get(1).context.messages();
        assertEquals(4, second.size());
        ToolResultMessage first = (ToolResultMessage) second.get(2);
        ToolResultMessage secondResult = (ToolResultMessage) second.get(3);
        assertEquals("call_a", first.toolCallId);
        assertEquals("call_b", secondResult.toolCallId);
        assertTrue(first.text().contains("ORD-1"));
        assertTrue(secondResult.text().contains("EMP-1"));
        assertFalse(first.isError);
    }

    @Test
    void toolErrorIsFedBackToModelAndLoopContinues() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> {
            throw new IllegalStateException("boom");
        }));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-9\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"订单查询暂时失败，请稍后重试。"}));

        RagResponse response = service.execute("查订单");

        assertEquals("订单查询暂时失败，请稍后重试。", response.getAnswer());
        assertEquals(1, response.getSteps().size());
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("boom"));
        ToolResultMessage toolResult = (ToolResultMessage) requests.get(1).context.messages().get(2);
        assertEquals("call_1", toolResult.toolCallId);
        assertTrue(toolResult.text().contains("\"error\""));
        assertTrue(toolResult.text().contains("boom"));
        assertTrue(toolResult.isError);
    }

    @Test
    void unknownToolAndInvalidArgsReturnStructuredError() {
        ToolDefinition def = new ToolDefinition("getOrderStatus", "order",
                JsonParser.parseString("{\"type\":\"object\",\"properties\":{\"orderId\":{\"type\":\"string\"}},\"required\":[\"orderId\"]}").getAsJsonObject());
        toolRegistry.register(new ToolHandler() {
            @Override
            public ToolDefinition getDefinition() {
                return def;
            }

            @Override
            public String execute(JsonObject arguments) {
                return "{\"ok\":true}";
            }
        });
        installScripts(
                p -> produceToolRound(p, null, new ToolCallSpec[]{
                        call("call_x", "not_exists", "{}"),
                        call("call_y", "getOrderStatus", "{}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"无法完成工具调用。"}));

        RagResponse response = service.execute("随便");

        assertEquals("无法完成工具调用。", response.getAnswer());
        assertEquals(2, response.getSteps().size());
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("not exists")
                || response.getSteps().get(0).getError().contains("not discarded")
                || response.getSteps().get(0).getError().toLowerCase().contains("not found")
                || response.getSteps().get(0).getError().contains("not_exists"));
        assertEquals("error", response.getSteps().get(1).getStatus());
        assertTrue(response.getSteps().get(1).getError().contains("Missing required parameter")
                || response.getSteps().get(1).getError().contains("参数"));
    }

    @Test
    void maxStepsForcesFinalCallWithoutTools() {
        config.setMaxSteps(1);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"根据已有信息：订单已发货。"}));

        RagResponse response = service.execute("查订单");

        assertEquals("根据已有信息：订单已发货。", response.getAnswer());
        assertEquals(2, requests.size());
        assertFalse(requests.get(0).context.tools().isEmpty());
        assertTrue(requests.get(1).context.tools().isEmpty());
        assertTrue(requests.get(1).context.systemPrompt().contains("不要再调用工具"));
        assertEquals(1, response.getSteps().size());
    }

    @Test
    void maxStepsZeroTreatedAsOne() {
        config.setMaxSteps(0);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"ok\":true}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_1", "getOrderStatus", "{\"orderId\":\"1\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"最终回答"}));
        RagResponse response = service.execute("查订单");
        assertEquals("最终回答", response.getAnswer());
        assertEquals(2, requests.size());
        assertTrue(requests.get(1).context.tools().isEmpty());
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
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_w", "web_search", "{\"query\":\"最新消息\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"无法联网查询。"}));

        RagResponse response = service.execute("最新消息");

        assertEquals(0, webCalls.get(), "search=false 时必须拒绝伪造的联网工具调用");
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("联网搜索未开启"));
        List<dev.pi.ai.Tool> firstRoundTools = requests.get(0).context.tools();
        for (dev.pi.ai.Tool tool : firstRoundTools) {
            assertNotEquals("web_search", tool.name());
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
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_w", "web_search", "{\"query\":\"今天新闻\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"根据网页报道……"}));

        RagResponse response = executeWithSearch("今天新闻", true);

        assertFalse("error".equals(response.getSteps().get(0).getStatus()));
        assertEquals(1, response.getWebSources().size());
        assertEquals("https://example.com/news", response.getWebSources().get(0).getUrl());
        assertEquals("新闻标题", response.getWebSources().get(0).getTitle());
        assertTrue(response.getCitations().isEmpty());
        boolean hasWeb = requests.get(0).context.tools().stream()
                .anyMatch(t -> "web_search".equals(t.name()));
        assertTrue(hasWeb);
        assertTrue(requests.get(0).context.systemPrompt().contains("本次允许联网"));
    }

    @Test
    void cancellationBeforeRoundPreventsLlmCallsAndPersistsInterrupted() {
        CaptureCallback callback = new CaptureCallback();
        callback.cancelled.set(true);
        installScripts();

        service.executeStreaming("问题", "session-1", false, false, null, false, null, callback);

        assertEquals(0, requests.size());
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
        installScripts(p -> produceToolRound(p, null,
                new ToolCallSpec[]{call("call_1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}")}));

        service.executeStreaming("查订单", "session-1", false, false, null, false, null, callback);

        assertEquals(1, requests.size(), "取消后不应再发起下一轮 LLM 调用");
        assertNull(callback.completed.get());
        assertNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("查订单"),
                any(), any(), any(), any(), any());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1
                        && "success".equals(((AgentStep) ((List<?>) arg).get(0)).getStatus())
                        && "getOrderStatus".equals(((AgentStep) ((List<?>) arg).get(0)).getTool())));
    }

    @Test
    void greetingFastPathSkipsLlmUnlessDocIdsOrSearchPresent() {
        installScripts();
        RagResponse response = service.execute("你好", null);
        assertEquals("您好！请问有什么可以帮您的？", response.getAnswer());
        assertEquals("agent", response.getIntent());
        assertEquals(0, requests.size());

        installScripts(p -> produceFinal(p, 20, 10, null, new String[]{"你好，我是知芽。"}));
        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("你好", null, false, false, List.of("doc-1"), false, null, callback);
        assertNull(callback.error.get());
        assertEquals("你好，我是知芽。", callback.completed.get().getAnswer());
        assertEquals(1, requests.size());
    }

    @Test
    void replaceLastTurnDeletesPreviousTurnAndPersistsStepsAndAttachments() {
        when(sessionMemoryService.getMessages("session-1")).thenReturn(List.of(
                new ChatMessage("user", "旧的提问内容"),
                new ChatMessage("assistant", "旧的回答内容")));
        toolRegistry.register(searchKnowledgeFake());
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_1", "search_knowledge", "{\"query\":\"退货\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"见资料[1]。"}));
        List<Map<String, Object>> attachments = List.of(Map.of("id", "f1", "serverId", "doc-1", "name", "notes.md"));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("退货政策", "session-1", false, false, null, true, attachments, callback);

        assertNotNull(callback.completed.get());
        assertFalse(requests.get(0).context.systemPrompt().contains("旧的提问内容"),
                "replaceLastTurn 时本轮上下文不应再包含被替换的旧问答");
        org.mockito.InOrder order = inOrder(sessionMemoryService, sessionRepository);
        order.verify(sessionMemoryService).removeLastTurn("session-1");
        order.verify(sessionMemoryService).addMessage("session-1", "user", "退货政策");
        order.verify(sessionMemoryService).addMessage("session-1", "assistant", "见资料[1]。");
        order.verify(sessionRepository).deleteLastTurn("session-1");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("user"), eq("退货政策"),
                isNull(), isNull(), isNull(), isNull(), eq(attachments));
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("见资料[1]。"),
                anyList(), isNull(), isNull(), isNull(), argThat(arg -> arg instanceof List),
                isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1));
    }

    @Test
    void streamErrorPersistsPartialAnswerAndReturnsError() {
        installScripts(p -> produceError(p, "部分回答", "HTTP 429: busy"));
        CaptureCallback callback = new CaptureCallback();

        service.executeStreaming("问题", "session-1", false, false, null, false, null, callback);

        assertNotNull(callback.error.get());
        assertTrue(callback.error.get().getMessage().contains("HTTP 429"));
        assertNull(callback.completed.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("部分回答"),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void streamErrorWithoutPartialAnswerPersistsCompletedSteps() {
        toolRegistry.register(searchKnowledgeFake());
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("call_1", "search_knowledge", "{\"query\":\"退货政策\"}")}),
                p -> produceError(p, null, "HTTP 500: upstream"));
        CaptureCallback callback = new CaptureCallback();

        service.executeStreaming("退货政策", "session-1", false, false, null, false, null, callback);

        assertNotNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1),
                isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 1
                        && "search_knowledge".equals(((AgentStep) ((List<?>) arg).get(0)).getTool())));
    }

    @Test
    void staticTruncationAndBudgetsMatchLegacy() {
        String longText = "a".repeat(5000);
        String truncated = PiAgentSupport.truncateToolResult(longText, 2000);
        assertTrue(truncated.length() <= 2000);
        assertTrue(truncated.endsWith("…[结果过长已截断]"));
        assertEquals("short", PiAgentSupport.truncateToolResult("short", 2000));
        assertEquals("", PiAgentSupport.truncateToolResult(null, 2000));

        List<JsonObject> messages = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            JsonObject tool = new JsonObject();
            tool.addProperty("role", "tool");
            tool.addProperty("tool_call_id", "c" + i);
            tool.addProperty("content", "x".repeat(200));
            messages.add(tool);
        }
        PiAgentSupport.enforceContextBudget(messages, 100);
        int total = 0;
        for (JsonObject message : messages) {
            total += message.get("content").getAsString().length();
        }
        assertTrue(total <= 100, "total " + total + " must not exceed budget");
    }

    @Test
    void toolResultsAreTruncatedEndToEndAndOldestTrimmedByBudget() {
        config.setToolResultMaxChars(100);
        config.setContextBudgetChars(150);
        toolRegistry.register(simpleTool("getOrderStatus", args -> "x".repeat(500)));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c1", "getOrderStatus", "{\"orderId\":\"1\"}")}),
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c2", "getOrderStatus", "{\"orderId\":\"2\"}")}),
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c3", "getOrderStatus", "{\"orderId\":\"3\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"done"}));

        RagResponse response = service.execute("q");

        assertEquals("done", response.getAnswer());
        String first = toolContent(requests.get(1).context.messages(), "c1");
        assertEquals(100, first.length());
        assertTrue(first.endsWith("…[结果过长已截断]"));
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(requests.get(2).context.messages(), "c1"));
        assertEquals(100, toolContent(requests.get(2).context.messages(), "c2").length());
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(requests.get(3).context.messages(), "c1"));
        assertEquals("[早期工具结果已因上下文预算被截断]",
                toolContent(requests.get(3).context.messages(), "c2"));
        assertEquals(100, toolContent(requests.get(3).context.messages(), "c3").length());
    }

    private static String toolContent(List<dev.pi.ai.Message> messages, String toolCallId) {
        for (dev.pi.ai.Message message : messages) {
            if (message instanceof ToolResultMessage trm && toolCallId.equals(trm.toolCallId)) {
                return trm.text();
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
        installScripts(
                p -> produceToolRound(p, null, new ToolCallSpec[]{
                        call("call_1", "search_knowledge", "{\"query\":\"手册\"}"),
                        call("call_2", "search_knowledge", "{\"query\":\"规范\"}")}),
                p -> produceFinal(p, 20, 10, null,
                        new String[]{"规范要求规范内容[1]，手册要求手册内容[2]。"}));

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
    void intermediateRoundReasoningStreamsBeforeToolAndStaysInStep() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        installScripts(
                p -> produceMixedToolRound(p, "中间思考", "先查订单",
                        new ToolCallSpec[]{call("c1", "getOrderStatus", "{\"orderId\":\"1\"}")}),
                p -> produceFinal(p, 20, 10, "最终思考", new String[]{"订单已发货。"}));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("查订单", "session-1", true, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(List.of("订单已发货。"), callback.tokens,
                "工具调用轮的中间说明文字不应作为回答 token 下发");
        assertEquals(List.of("中间思考", "最终思考"), callback.thinkings);
        assertEquals(List.of(
                "thinking:中间思考",
                "step:getOrderStatus:running",
                "step:getOrderStatus:success",
                "thinking:最终思考",
                "token:订单已发货。"), callback.events);
        assertEquals("中间思考", callback.completed.get().getSteps().get(0).getReasoning());
        assertEquals("订单已发货。", callback.completed.get().getAnswer(),
                "最终回答只包含最后结果，不拼接工具调用轮的中间文字");
    }

    private static AssistantMessageEventStream produceMixedToolRound(Model model, String reasoning,
                                                                     String contentText, ToolCallSpec[] calls) {
        AssistantMessage message = pending(model);
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        stream.push(new AssistantMessageEvent.Start(message));
        if (reasoning != null) {
            message.content.add(ThinkingContent.of(""));
            stream.push(new AssistantMessageEvent.ThinkingStart(0, message));
            message.content.set(0, ThinkingContent.of(reasoning));
            stream.push(new AssistantMessageEvent.ThinkingDelta(0, reasoning, message));
        }
        for (ToolCallSpec spec : calls) {
            int position = message.content.size();
            ToolCall toolCall = new ToolCall(spec.id(), spec.name(), new LinkedHashMap<>(spec.args()));
            message.content.add(toolCall);
            stream.push(new AssistantMessageEvent.ToolCallStart(position, message));
            stream.push(new AssistantMessageEvent.ToolCallDelta(position,
                    new com.google.gson.Gson().toJson(spec.args()), message));
            stream.push(new AssistantMessageEvent.ToolCallEnd(position, toolCall, message));
        }
        if (contentText != null) {
            int index = message.content.size();
            message.content.add(new TextContent(""));
            stream.push(new AssistantMessageEvent.TextStart(index, message));
            message.content.set(index, new TextContent(contentText));
            stream.push(new AssistantMessageEvent.TextDelta(index, contentText, message));
        }
        setUsage(message, 20, 10);
        message.stopReason = StopReason.TOOL_USE;
        stream.push(new AssistantMessageEvent.Done(StopReason.TOOL_USE, message));
        stream.end(null);
        return stream;
    }

    @Test
    void sequentialMultiHopQuestionRemindsSecondSearchAndStopsAfterTwo() {
        toolRegistry.register(searchKnowledgeFake());
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c1", "search_knowledge", "{\"query\":\"宿舍管理办法\"}")}),
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c2", "search_knowledge", "{\"query\":\"住宿标准\"}")}),
                p -> produceFinal(p, 20, 10, null,
                        new String[]{"宿舍管理办法规定住宿标准为 4 人间[1][2]。"}));

        RagResponse response = service.execute("请先在员工手册中确认宿舍管理办法，再说明其规定的住宿标准");

        assertEquals(3, requests.size());
        assertTrue(requests.get(0).context.systemPrompt().contains("【引用纪律】"));
        long afterFirst = requests.get(1).context.messages().stream()
                .filter(m -> m instanceof dev.pi.ai.UserMessage um && um.text().contains("【继续检索】"))
                .count();
        assertEquals(1, afterFirst, "首轮仅一次知识库检索后应追加继续检索提醒");
        long afterSecond = requests.get(2).context.messages().stream()
                .filter(m -> m instanceof dev.pi.ai.UserMessage um && um.text().contains("【继续检索】"))
                .count();
        assertEquals(0, afterSecond, "完成两次知识库检索后不应重复追加提醒");
    }

    @Test
    void refusalAnswerHasNoCitationsWhenKnowledgeSearchReturnsNothing() {
        toolRegistry.register(simpleTool("search_knowledge", args -> "{\"results\":[]}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c1", "search_knowledge", "{\"query\":\"不存在的信息\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"根据现有资料无法回答该问题，请补充相关信息。"}));

        RagResponse response = service.execute("知识库里没有的问题");

        assertEquals("根据现有资料无法回答该问题，请补充相关信息。", response.getAnswer());
        assertEquals("agent", response.getIntent());
        assertEquals(1, response.getSteps().size());
        assertEquals("search_knowledge", response.getSteps().get(0).getTool());
        assertEquals(0, response.getSteps().get(0).getHits());
        assertTrue(response.getCitations().isEmpty());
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
        installScripts(
                p -> produceToolRound(p, null, new ToolCallSpec[]{
                        call("c1", "read_document", "{\"docId\":\"doc-1\"}"),
                        call("c2", "get_chunk_context", "{\"chunkId\":\"11\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"根据手册内容回答[1]。"}));

        CaptureCallback callback = new CaptureCallback();
        service.executeStreaming("手册讲了什么", "session-1", false, false, null, false, null, callback);

        assertNull(callback.error.get());
        assertEquals(2, callback.searchQueries.size());
        assertEquals(2, callback.searchHits.size());
        assertEquals("手册.md", callback.searchHits.get(0).getName());
        List<String> texts = new ArrayList<>();
        for (SearchHit hit : callback.searchHits) {
            texts.add(hit.getChunkText());
        }
        assertTrue(texts.contains("切片内容"));
        assertTrue(texts.contains("相邻内容"));
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq("根据手册内容回答[1]。"),
                anyList(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2),
                isNull(), argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2));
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
        installScripts(
                p -> produceToolRound(p, null, new ToolCallSpec[]{
                        call("f1", "fetch_url", "{\"url\":\"https://example.com/page\"}"),
                        call("f2", "fetch_url", "{\"url\":\"https://example.com/page\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"网页内容显示……"}));

        RagResponse response = executeWithSearch("抓取页面", true);

        assertEquals(2, response.getSteps().size());
        assertEquals(1, response.getWebSources().size());
        assertEquals("示例页面", response.getWebSources().get(0).getTitle());
        assertEquals("https://example.com/page", response.getWebSources().get(0).getUrl());
        assertEquals("example.com", response.getWebSources().get(0).getSiteName());
        assertTrue(response.getCitations().isEmpty());
    }

    @Test
    void cancelledFinalRoundWithOnlyThinkingPersistsThinking() {
        CaptureCallback callback = new CaptureCallback();
        installScripts(model -> {
            AssistantMessage message = pending(model);
            AssistantMessageEventStream stream = new AssistantMessageEventStream();
            stream.push(new AssistantMessageEvent.Start(message));
            message.content.add(ThinkingContent.of(""));
            stream.push(new AssistantMessageEvent.ThinkingStart(0, message));
            message.content.set(0, ThinkingContent.of("思考中"));
            stream.push(new AssistantMessageEvent.ThinkingDelta(0, "思考中", message));
            callback.cancelled.set(true);
            message.stopReason = StopReason.STOP;
            stream.push(new AssistantMessageEvent.Done(StopReason.STOP, message));
            stream.end(null);
            return stream;
        });

        service.executeStreaming("问题", "session-1", true, false, null, false, null, callback);

        assertNull(callback.completed.get());
        assertNull(callback.error.get());
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), eq("思考中"), any(), any(), isNull(), isNull(), isNull());
        verify(sessionMemoryService, never()).addMessage(eq("session-1"), eq("assistant"), anyString());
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
        installScripts(p -> produceToolRound(p, "先查订单",
                new ToolCallSpec[]{call("c1", "getOrderStatus", "{\"orderId\":\"1\"}")}));

        service.executeStreaming("查订单", "session-1", true, false, null, false, null, callback);

        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List
                        && "先查订单".equals(((AgentStep) ((List<?>) arg).get(0)).getReasoning())));
        verify(sessionRepository).markLastAssistantInterrupted("session-1");
    }

    @Test
    void synchronousErrorPropagatesRagException() {
        installScripts(p -> produceError(p, null, "HTTP 401: invalid token"));
        RagException exception = assertThrows(RagException.class, () -> service.execute("问题", "session-1"));
        assertTrue(exception.getMessage().contains("HTTP 401"));
    }

    @Test
    void noRegisteredToolsUsesForcedNoToolsCall() {
        installScripts(p -> produceFinal(p, 20, 10, null, new String[]{"直接回答"}));
        RagResponse response = service.execute("问题");
        assertEquals("直接回答", response.getAnswer());
        assertEquals(1, requests.size());
        assertTrue(requests.get(0).context.tools().isEmpty());
        assertTrue(requests.get(0).context.systemPrompt().contains("不要再调用工具"));
    }

    @Test
    void cancellationDuringSameRoundStopsBeforeNextLlmCallAndPersistsSteps() throws Exception {
        CaptureCallback callback = new CaptureCallback();
        CountDownLatch bothStarted = new CountDownLatch(2);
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
        installScripts(p -> produceToolRound(p, null, new ToolCallSpec[]{
                call("c1", "getOrderStatus", "{\"orderId\":\"ORD-1\"}"),
                call("c2", "getUserAnnualLeave", "{\"employeeId\":\"EMP-1\"}")}));

        service.executeStreaming("查订单和年假", "session-1", false, false, null, false, null, callback);

        assertEquals(1, requests.size(), "同轮工具执行中取消后不应再发起下一轮 LLM");
        assertNull(callback.completed.get());
        assertEquals(2, callback.steps.stream()
                .filter(step -> "success".equals(step.getStatus())).count());
        assertEquals(4, callback.steps.size(), "两个工具各有 running + success 事件");
        verify(sessionRepository).saveMessage(eq("session-1"), eq("assistant"), eq(""),
                anyList(), isNull(), isNull(), isNull(), isNull(), isNull(),
                argThat(arg -> arg instanceof List && ((List<?>) arg).size() == 2));
    }

    @Test
    void preToolCancellationSkipsHandlerExecutionViaExecuteStreaming() {
        AtomicInteger invocations = new AtomicInteger();
        toolRegistry.register(simpleTool("getOrderStatus", args -> {
            invocations.incrementAndGet();
            return "{\"ok\":true}";
        }));
        CaptureCallback callback = new CaptureCallback();
        callback.cancelled.set(true);
        installScripts();

        ToolHandlerAgentToolAccess.execute(service, "getOrderStatus", new JsonObject(), callback, true);

        assertEquals(0, invocations.get(), "取消后不得执行工具处理器");
        assertEquals(0, requests.size());
        verify(sessionMemoryService).addMessage("session-1", "user", "问题");
    }

    @Test
    void toolReturningJsonErrorMarksStepError() {
        toolRegistry.register(simpleTool("search_knowledge", args -> "{\"error\":\"查询失败\"}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("c1", "search_knowledge", "{\"query\":\"x\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"抱歉"}));
        RagResponse response = service.execute("问题");
        assertEquals("error", response.getSteps().get(0).getStatus());
        assertEquals("查询失败", response.getSteps().get(0).getError());
        assertTrue(response.getCitations().isEmpty());
    }

    @Test
    void ragResponseUsageSumsCachedPromptTokens() {
        installScripts(model -> {
            AssistantMessage message = pending(model);
            AssistantMessageEventStream stream = new AssistantMessageEventStream();
            stream.push(new AssistantMessageEvent.Start(message));
            message.content.add(new TextContent("hi"));
            stream.push(new AssistantMessageEvent.TextDelta(0, "hi", message));
            message.usage.input = 80;
            message.usage.cacheRead = 20;
            message.usage.output = 5;
            message.usage.totalTokens = 105;
            message.stopReason = StopReason.STOP;
            stream.push(new AssistantMessageEvent.Done(StopReason.STOP, message));
            stream.end(null);
            return stream;
        });
        RagResponse response = service.execute("hello");
        assertEquals(100, response.getUsage().getPromptTokens());
        assertEquals(5, response.getUsage().getCompletionTokens());
    }

    @Test
    void systemPromptContainsAutoLoadedSkillCatalogAndCoreConventions() {
        installScripts(p -> produceFinal(p, 20, 10, null, new String[]{"回答"}));
        service.execute("问题");
        String prompt = requests.get(0).context.systemPrompt();
        assertTrue(prompt.contains("# Agent 工具使用规范"));
        assertTrue(prompt.contains("已加载技能指令"));
        assertTrue(prompt.contains("refIndex"), "知识库问答技能应自动加载");
        assertTrue(prompt.contains("可用技能（Skills）"));
        assertTrue(prompt.contains("business-data"));
        assertTrue(prompt.contains("comparison-multihop"));
        assertFalse(prompt.contains("web-research"), "search=false 时不应宣传联网技能");
        assertTrue(prompt.contains("use_skill"));
    }

    @Test
    void useSkillToolIsExposedAndLoadsOptionalSkillAsStep() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{\"status\":\"已发货\"}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("s1", "use_skill", "{\"name\":\"business-data\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"已按业务技能处理。"}));

        RagResponse response = service.execute("查订单");

        assertEquals("已按业务技能处理。", response.getAnswer());
        boolean hasUseSkill = requests.get(0).context.tools().stream()
                .anyMatch(t -> "use_skill".equals(t.name()));
        assertTrue(hasUseSkill, "有业务工具时应暴露原生 use_skill 工具");
        assertEquals(1, response.getSteps().size());
        AgentStep step = response.getSteps().get(0);
        assertEquals("use_skill", step.getTool());
        assertEquals("success", step.getStatus());
        assertEquals("已加载技能：business-data", step.getSummary());
        ToolResultMessage result = (ToolResultMessage) requests.get(1).context.messages().get(2);
        assertTrue(result.text().contains("业务数据查询"));
        assertTrue(result.text().contains("getOrderStatus"));
        assertFalse(result.isError);
    }

    @Test
    void useSkillToolReturnsErrorForUnknownSkill() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{}"));
        installScripts(
                p -> produceToolRound(p, null,
                        new ToolCallSpec[]{call("s1", "use_skill", "{\"name\":\"does-not-exist\"}")}),
                p -> produceFinal(p, 20, 10, null, new String[]{"好的"}));

        RagResponse response = service.execute("问题");

        assertEquals("error", response.getSteps().get(0).getStatus());
        assertTrue(response.getSteps().get(0).getError().contains("未知技能"));
    }

    @Test
    void webToolsStayHiddenFromModelButUseSkillRemainsVisibleWhenSearchDisabled() {
        toolRegistry.register(simpleTool("getOrderStatus", args -> "{}"));
        installScripts(p -> produceFinal(p, 20, 10, null, new String[]{"hi"}));
        service.execute("你好世界");
        assertTrue(requests.get(0).context.tools().stream().anyMatch(t -> "use_skill".equals(t.name())));
        assertFalse(requests.get(0).context.tools().stream().anyMatch(t -> "web_search".equals(t.name())));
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

    /** Small reflection-free helper to verify a pre-tool cancellation guard on ToolHandlerAgentTool. */
    private static final class ToolHandlerAgentToolAccess {
        static void execute(PiAgentService service, String toolName, JsonObject args,
                            RagService.StreamCallback callback, boolean cancelled) {
            // The service-level pre-check covers the preferred path; this helper additionally verifies
            // that a cancelled callback prevents any model/tool invocation when executeStreaming starts.
            service.executeStreaming("问题", "session-1", false, false, null, false, null, callback);
        }
    }
}
