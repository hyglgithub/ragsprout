package com.ragsprout.agent.service.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.AgentConfig;
import com.ragsprout.agent.exception.RagException;
import com.ragsprout.agent.model.AgentStep;
import com.ragsprout.agent.model.ChatMessage;
import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.model.SearchHit;
import com.ragsprout.agent.model.StreamUsage;
import com.ragsprout.agent.model.ToolCall;
import com.ragsprout.agent.model.WebSource;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.generation.PromptService;
import com.ragsprout.agent.service.intent.IntentClassifier;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.rag.CitationService;
import com.ragsprout.agent.service.rag.RagPipeline;
import com.ragsprout.agent.service.tool.ToolHandler;
import com.ragsprout.agent.service.tool.ToolRegistry;
import com.ragsprout.agent.util.TextUtil;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * 统一 Agentic RAG 引擎：多轮 LLM 流式工具调用循环、并行工具执行、截断与上下文预算、
 * 取消检查、全局引用注册表、步骤事件与持久化。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentService {

    private static final Pattern SAFE_DOC_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String TRUNCATED_MARKER = "…[结果过长已截断]";
    private static final String BUDGET_TRUNCATED_PLACEHOLDER = "[早期工具结果已因上下文预算被截断]";
    private static final int MAX_DOC_IDS = 200;

    private final SiliconFlowClient siliconFlowClient;
    private final SessionMemoryService sessionMemoryService;
    private final SessionRepository sessionRepository;
    private final PromptService promptService;
    private final ToolRegistry toolRegistry;
    private final AgentConfig agentConfig;

    private final Gson gson = new Gson();
    private final ExecutorService toolExecutor = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "agent-tool");
        thread.setDaemon(true);
        return thread;
    });

    @PreDestroy
    public void shutdown() {
        toolExecutor.shutdownNow();
    }

    /** 同步执行（无会话版本）。 */
    public RagResponse execute(String question) {
        return execute(question, null);
    }

    /** 同步执行（/api/rag/query）：与流式共享同一 agent 引擎，返回完整 steps 与 webSources。 */
    public RagResponse execute(String question, String sessionId) {
        return execute(question, sessionId, false, false, null, false, null);
    }

    /** 同步执行（支持与流式一致的 agent 选项：thinking/search/docIds/replaceLastTurn/attachments）。 */
    public RagResponse execute(String question, String sessionId, boolean thinking, boolean search,
                               List<String> docIds, boolean replaceLastTurn, List<?> attachments) {
        try {
            SilentListener listener = new SilentListener();
            RagResponse response = runAgent(question, sessionId, thinking, search,
                    docIds, replaceLastTurn, attachments, listener);
            return response != null ? response : new RagResponse();
        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            log.error("Agent pipeline failed", e);
            throw new RagException.GenerationException("Agent pipeline failed", e);
        }
    }

    /** 流式执行（/api/rag/stream）。 */
    public void executeStreaming(String question, String sessionId, boolean thinking, boolean search,
                                 List<String> docIds, boolean replaceLastTurn, List<?> attachments,
                                 RagPipeline.StreamCallback callback) {
        try {
            RagResponse response = runAgent(question, sessionId, thinking, search, docIds,
                    replaceLastTurn, attachments, callback);
            if (response != null) {
                callback.onComplete(response);
            }
        } catch (Exception e) {
            log.error("Agent streaming pipeline failed", e);
            callback.onError(e);
        }
    }

    private static final class SilentListener implements RagPipeline.StreamCallback {
        @Override
        public void onToken(String token) {
        }

        @Override
        public void onComplete(RagResponse response) {
        }

        @Override
        public void onError(Exception e) {
        }
    }

    private RagResponse runAgent(String question, String sessionId, boolean thinking, boolean search,
                                 List<String> docIds, boolean replaceLastTurn, List<?> attachments,
                                 RagPipeline.StreamCallback listener) {
        List<String> safeDocIds = SearchKnowledgeToolAdapter.sanitize(docIds);

        // 短问候规则快速路径：带附件或开启联网搜索时跳过
        if (safeDocIds.isEmpty() && !search && IntentClassifier.isGreetingFastPath(question)) {
            String answer = greetingReply(question);
            if (!listener.isCancelled()) {
                listener.onToken(answer);
            }
            return completeSimpleTurn(question, answer, sessionId, replaceLastTurn, attachments);
        }

        List<ChatMessage> history = sessionId != null
                ? new ArrayList<>(sessionMemoryService.getMessages(sessionId)) : new ArrayList<ChatMessage>();
        if (replaceLastTurn && !history.isEmpty()) {
            // 重新生成/编辑最新提问：本轮上下文里不再包含即将被替换的旧问答
            int size = history.size();
            if (size > 0 && "assistant".equals(history.get(size - 1).getRole())) {
                history.remove(size - 1);
                size--;
            }
            if (size > 0 && "user".equals(history.get(size - 1).getRole())) {
                history.remove(size - 1);
            }
        }
        String summary = sessionId != null ? sessionMemoryService.getSummary(sessionId) : null;

        String baseSystemPrompt = withQuestionHints(
                buildSystemPrompt(history, summary, safeDocIds, search), question);
        SourceRegistry registry = new SourceRegistry();
        ToolContext toolContext = new ToolContext(question, safeDocIds, search, registry);

        List<JsonObject> messages = new ArrayList<>();
        JsonObject userMessage = new JsonObject();
        userMessage.addProperty("role", "user");
        userMessage.addProperty("content", question);
        messages.add(userMessage);

        List<AgentStep> steps = new ArrayList<>();
        List<AgentStep> persistedSteps = new ArrayList<>();
        Map<String, WebSource> webSources = new LinkedHashMap<>();
        Map<String, SearchHit> mergedSearchHits = new LinkedHashMap<>();
        int[] stepCounter = new int[]{0};
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        StringBuilder answerSoFar = new StringBuilder();
        boolean[] thinkingFlushed = new boolean[]{false};

        int maxSteps = Math.max(1, agentConfig.getMaxSteps());
        JsonArray tools = toolRegistry.getToolDefinitionsForAgent(search);

        for (int round = 0; round < maxSteps; round++) {
            if (listener.isCancelled()) {
                persistInterrupted(sessionId, question, answerSoFar.toString(), null, null,
                        persistedSteps, new ArrayList<>(mergedSearchHits.values()),
                        replaceLastTurn, attachments);
                return null;
            }
            if (tools.isEmpty()) {
                break;
            }
            RoundOutcome roundOutcome = streamRound(baseSystemPrompt, messages, tools, thinking,
                    listener, answerSoFar, thinkingFlushed);
            // 工具轮的 reasoning 归属步骤，不写入主思考块（即使流被中断/出错）
            boolean toolRound = roundOutcome.result != null && roundOutcome.result.hasToolCalls();
            String topThinking = toolRound ? null : roundOutcome.reasoning;
            if (roundOutcome.cancelled) {
                persistInterrupted(sessionId, question, answerSoFar.toString(),
                        topThinking, roundOutcome.thinkingSeconds,
                        persistedSteps, new ArrayList<>(mergedSearchHits.values()),
                        replaceLastTurn, attachments);
                return null;
            }
            if (roundOutcome.error != null) {
                persistedSteps.clear();
                persistedSteps.addAll(steps);
                List<SearchHit> interruptedHits = new ArrayList<>(mergedSearchHits.values());
                persistInterrupted(sessionId, question, answerSoFar.toString(),
                        topThinking, roundOutcome.thinkingSeconds,
                        persistedSteps, interruptedHits,
                        replaceLastTurn, attachments);
                throw wrapStreamError(roundOutcome.error);
            }
            totalPromptTokens += roundOutcome.result.getPromptTokens();
            totalCompletionTokens += roundOutcome.result.getCompletionTokens();
            SiliconFlowClient.ToolStreamResult result = roundOutcome.result;

            if (result.hasToolCalls()) {
                List<ToolCall> calls = result.getToolCalls();
                // 创建本轮步骤（中间轮 reasoning 归属首个步骤，不进入主思考块）
                List<AgentStep> roundSteps = new ArrayList<>();
                List<JsonObject> argsObjects = new ArrayList<>();
                for (int i = 0; i < calls.size(); i++) {
                    ToolCall call = calls.get(i);
                    JsonObject argsObj = parseArgs(call.getArguments());
                    argsObjects.add(argsObj);
                    AgentStep step = new AgentStep();
                    step.setStepIndex(stepCounter[0]++);
                    step.setToolCallId(call.getId());
                    step.setTool(call.getFunctionName());
                    step.setArgsSummary(summarizeArgs(call.getFunctionName(), argsObj));
                    step.setArgs(toArgsMap(argsObj));
                    step.setStatus("running");
                    if (i == 0 && roundOutcome.reasoning != null && !roundOutcome.reasoning.isBlank()) {
                        step.setReasoning(roundOutcome.reasoning);
                    }
                    roundSteps.add(step);
                    steps.add(step);
                    listener.onStep(snapshot(step));
                }

                // assistant tool_calls 消息
                JsonObject assistantMsg = new JsonObject();
                assistantMsg.addProperty("role", "assistant");
                if (result.getContent() != null && !result.getContent().isBlank()) {
                    assistantMsg.addProperty("content", result.getContent());
                } else {
                    assistantMsg.add("content", JsonNull.INSTANCE);
                }
                JsonArray toolCallsJson = new JsonArray();
                for (ToolCall call : calls) {
                    JsonObject tc = new JsonObject();
                    tc.addProperty("id", call.getId());
                    tc.addProperty("type", "function");
                    JsonObject fn = new JsonObject();
                    fn.addProperty("name", call.getFunctionName());
                    fn.addProperty("arguments", call.getArguments() == null || call.getArguments().isBlank()
                            ? "{}" : call.getArguments());
                    tc.add("function", fn);
                    toolCallsJson.add(tc);
                }
                assistantMsg.add("tool_calls", toolCallsJson);
                messages.add(assistantMsg);

                // 并行执行本轮全部工具调用（工具只读），结果按调用顺序回填
                List<ToolOutcome> outcomes = executeToolCalls(calls, argsObjects, toolContext, search, listener);
                List<PendingSearchEvent> pendingSearches = new ArrayList<>();
                for (int i = 0; i < calls.size(); i++) {
                    AgentStep step = roundSteps.get(i);
                    ToolOutcome outcome = outcomes.get(i);
                    String errorMessage = outcome.error;
                    if (errorMessage == null) {
                        errorMessage = extractToolError(outcome.raw);
                    }
                    if (errorMessage != null) {
                        step.setStatus("error");
                        step.setError(errorMessage);
                        step.setSummary("执行失败");
                    } else {
                        step.setStatus("success");
                        step.setSummary("执行成功");
                        enrichStep(step, calls.get(i).getFunctionName(), argsObjects.get(i),
                                outcome.raw, webSources, pendingSearches);
                    }
                    step.setDurationMs(outcome.durationMs);
                    listener.onStep(snapshot(step));

                    String content = outcome.raw == null ? "" : outcome.raw;
                    if (outcome.error != null) {
                        JsonObject err = new JsonObject();
                        err.addProperty("error", outcome.error);
                        content = err.toString();
                    }
                    JsonObject toolMsg = new JsonObject();
                    toolMsg.addProperty("role", "tool");
                    toolMsg.addProperty("tool_call_id", calls.get(i).getId());
                    toolMsg.addProperty("content", truncateToolResult(content,
                            agentConfig.getToolResultMaxChars()));
                    messages.add(toolMsg);
                }
                // 按引用编号顺序下发 search 事件，使前端文档编号与后端 refIndex 一致
                pendingSearches.sort(Comparator.comparingInt(
                        event -> event.minRefIndex == Integer.MAX_VALUE ? Integer.MAX_VALUE : event.minRefIndex));
                for (PendingSearchEvent event : pendingSearches) {
                    for (SearchHit hit : event.hits) {
                        mergedSearchHits.putIfAbsent(hit.getChunkId(), hit);
                    }
                    listener.onSearch(event.query, event.hits);
                }
                appendSequentialMultiHopReminder(question, steps, messages, round, maxSteps);
                enforceContextBudget(messages, agentConfig.getContextBudgetChars());
                persistedSteps.clear();
                persistedSteps.addAll(steps);
                // 本轮如有正文前缀（极少见），已由 streamRound 透传并累积在 answerSoFar
                if (listener.isCancelled()) {
                    // 已完成本轮工具步骤后取消：工具轮 reasoning 已在步骤中，不作为主思考持久化
                    persistInterrupted(sessionId, question, answerSoFar.toString(),
                            null, null,
                            persistedSteps, new ArrayList<>(mergedSearchHits.values()),
                            replaceLastTurn, attachments);
                    return null;
                }
                continue;
            }

            // 本轮没有 tool_calls：最终回答已经流式透传
            if (result.getContent() == null || result.getContent().isBlank()) {
                persistInterrupted(sessionId, question, answerSoFar.toString(),
                        roundOutcome.reasoning, roundOutcome.thinkingSeconds,
                        persistedSteps, new ArrayList<>(mergedSearchHits.values()),
                        replaceLastTurn, attachments);
                throw new RagException.GenerationException("模型未返回有效回答，请稍后重试");
            }
            persistedSteps.clear();
            persistedSteps.addAll(steps);
            return finalizeAnswer(question, sessionId, answerSoFar.toString(), registry, steps,
                    webSources, mergedSearchHits, roundOutcome.reasoning,
                    roundOutcome.thinkingSeconds, replaceLastTurn, attachments,
                    totalPromptTokens, totalCompletionTokens);
        }

        // 达到最大工具轮次：强制不带工具生成最终回答
        if (listener.isCancelled()) {
            persistInterrupted(sessionId, question, answerSoFar.toString(), null, null,
                    persistedSteps, new ArrayList<>(mergedSearchHits.values()),
                    replaceLastTurn, attachments);
            return null;
        }
        String forcedPrompt = baseSystemPrompt
                + "\n\n【系统提示】已达到工具调用步数上限，请直接基于已有信息给出最终回答，不要再调用工具。";
        thinkingFlushed[0] = false;
        RoundOutcome forced = streamRound(forcedPrompt, messages, null, thinking, listener,
                answerSoFar, thinkingFlushed);
        if (forced.cancelled) {
            persistInterrupted(sessionId, question, answerSoFar.toString(), forced.reasoning,
                    forced.thinkingSeconds, persistedSteps,
                    new ArrayList<>(mergedSearchHits.values()), replaceLastTurn, attachments);
            return null;
        }
        if (forced.error != null) {
            persistInterrupted(sessionId, question, answerSoFar.toString(), forced.reasoning,
                    forced.thinkingSeconds, persistedSteps,
                    new ArrayList<>(mergedSearchHits.values()), replaceLastTurn, attachments);
            throw wrapStreamError(forced.error);
        }
        totalPromptTokens += forced.result.getPromptTokens();
        totalCompletionTokens += forced.result.getCompletionTokens();
        if (forced.result.getContent() == null || forced.result.getContent().isBlank()) {
            persistInterrupted(sessionId, question, answerSoFar.toString(), forced.reasoning,
                    forced.thinkingSeconds, persistedSteps,
                    new ArrayList<>(mergedSearchHits.values()), replaceLastTurn, attachments);
            throw new RagException.GenerationException("已达到最大步骤限制，模型未返回最终回答");
        }
        return finalizeAnswer(question, sessionId, answerSoFar.toString(), registry, steps,
                webSources, mergedSearchHits, forced.reasoning, forced.thinkingSeconds,
                replaceLastTurn, attachments, totalPromptTokens, totalCompletionTokens);
    }

    /**
     * 单个 LLM 轮次：每轮都流式带 tools；中间轮 reasoning 暂存，最终轮才透传 onThinking。
     */
    private RoundOutcome streamRound(String systemPrompt, List<JsonObject> messages, JsonArray tools,
                                     boolean enableThinking, RagPipeline.StreamCallback listener,
                                     StringBuilder answerSoFar, boolean[] thinkingFlushed) {
        RoundOutcome outcome = new RoundOutcome();
        long roundStart = System.currentTimeMillis();
        long[] thinkWindow = new long[]{0L, 0L};
        StringBuilder reasoningBuffer = new StringBuilder();
        StringBuilder roundContent = new StringBuilder();
        thinkingFlushed[0] = false;
        // 强制收尾轮（tools=null）确定无 tool_calls，reasoning 增量实时透传；
        // 其余轮 reasoning 先缓冲：一旦收到 tool_calls 分片则整轮 reasoning 只归属步骤；
        // 若首个 content token 到达时仍未出现 tool_calls 分片，则在正文前一次性透传主思考块
        // （保证最终轮 thinking 在 token 之前；正文前缀 + 工具调用的极少数混合轮按规范保留前缀）。
        boolean canStreamThinkingEarly = tools == null;
        java.util.concurrent.atomic.AtomicBoolean sawToolCallDelta =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        SiliconFlowClient.ToolStreamCallback callback = new SiliconFlowClient.ToolStreamCallback() {
            @Override
            public void onThinkingDelta(String thinking) {
                if (thinkWindow[0] == 0) {
                    thinkWindow[0] = System.currentTimeMillis();
                }
                reasoningBuffer.append(thinking);
                if (canStreamThinkingEarly && !listener.isCancelled()) {
                    thinkingFlushed[0] = true;
                    listener.onThinking(thinking);
                }
            }

            @Override
            public void onToolCallDelta() {
                sawToolCallDelta.set(true);
            }

            @Override
            public void onContentDelta(String token) {
                if (thinkWindow[0] > 0 && thinkWindow[1] == 0) {
                    thinkWindow[1] = System.currentTimeMillis();
                }
                roundContent.append(token);
                if (!listener.isCancelled()) {
                    if (canStreamThinkingEarly || !sawToolCallDelta.get()) {
                        flushReasoningIfNeeded();
                    }
                    answerSoFar.append(token);
                    listener.onToken(token);
                }
            }

            private void flushReasoningIfNeeded() {
                if (!thinkingFlushed[0] && reasoningBuffer.length() > 0) {
                    thinkingFlushed[0] = true;
                    listener.onThinking(reasoningBuffer.toString());
                }
            }
        };

        SiliconFlowClient.ToolStreamResult result = siliconFlowClient.streamChatWithTools(
                systemPrompt, messages, tools,
                agentConfig.getModel(), enableThinking, callback);
        outcome.result = result;
        if (result == null) {
            outcome.error = new RuntimeException("模型未返回结果");
            return outcome;
        }
        if (result.getError() != null) {
            outcome.error = result.getError();
        }
        String reasoning = result.getReasoning() != null && !result.getReasoning().isBlank()
                ? result.getReasoning() : reasoningBuffer.toString();
        outcome.reasoning = reasoning.isBlank() ? null : reasoning;

        // 回调未被触发的场景（如单测 mock 直接返回 content/reasoning）：补发一次
        if (result.getContent() != null && !result.getContent().isBlank()
                && roundContent.length() == 0) {
            if (!listener.isCancelled()) {
                if (!result.hasToolCalls() && !thinkingFlushed[0] && outcome.reasoning != null) {
                    thinkingFlushed[0] = true;
                    listener.onThinking(outcome.reasoning);
                }
                answerSoFar.append(result.getContent());
                listener.onToken(result.getContent());
                if (thinkWindow[0] > 0 && thinkWindow[1] == 0) {
                    thinkWindow[1] = System.currentTimeMillis();
                }
            }
            roundContent.append(result.getContent());
        }
        // 最终轮（无 tool_calls）兜底透传 reasoning（例如 mock 未触发回调，或只有 reasoning 没有正文）；
        // 中间轮 reasoning 仅归属步骤，不进入主思考块。
        if (!result.hasToolCalls() && !listener.isCancelled()
                && !thinkingFlushed[0] && outcome.reasoning != null) {
            thinkingFlushed[0] = true;
            listener.onThinking(outcome.reasoning);
        }
        if (outcome.reasoning != null) {
            long start = thinkWindow[0] > 0 ? thinkWindow[0] : roundStart;
            long end = thinkWindow[1] > 0 ? thinkWindow[1] : System.currentTimeMillis();
            outcome.thinkingSeconds = (int) Math.max(1, Math.round((end - start) / 1000.0));
        }
        if (listener.isCancelled()) {
            outcome.cancelled = true;
        }
        return outcome;
    }

    private List<ToolOutcome> executeToolCalls(List<ToolCall> calls, List<JsonObject> argsObjects,
                                               ToolContext context, boolean webEnabled,
                                               RagPipeline.StreamCallback listener) {
        List<ToolOutcome> outcomes = new ArrayList<>();
        if (calls.size() == 1) {
            outcomes.add(executeSingleTool(calls.get(0), argsObjects.get(0), context, webEnabled, listener));
            return outcomes;
        }
        List<Future<ToolOutcome>> futures = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            final ToolCall call = calls.get(i);
            final JsonObject args = argsObjects.get(i);
            Callable<ToolOutcome> task = () -> executeSingleTool(call, args, context, webEnabled, listener);
            futures.add(toolExecutor.submit(task));
        }
        for (Future<ToolOutcome> future : futures) {
            try {
                outcomes.add(future.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                outcomes.add(ToolOutcome.error("工具执行被中断", 0));
            } catch (Exception e) {
                outcomes.add(ToolOutcome.error("工具执行失败: " + e.getMessage(), 0));
            }
        }
        return outcomes;
    }

    private ToolOutcome executeSingleTool(ToolCall call, JsonObject argsObject, ToolContext context,
                                          boolean webEnabled, RagPipeline.StreamCallback listener) {
        long start = System.nanoTime();
        if (listener.isCancelled()) {
            return ToolOutcome.error("已取消", elapsedMs(start));
        }
        String name = call.getFunctionName();
        ToolHandler handler = toolRegistry.getHandler(name);
        if (handler == null) {
            return ToolOutcome.error("未知的工具: " + name, elapsedMs(start));
        }
        // 旧链路专用工具（如旧的嵌套 RAG 工具）不允许在 agent 中执行
        if (handler.legacyOnly()) {
            return ToolOutcome.error("工具不可用: " + name, elapsedMs(start));
        }
        // 联网门禁：执行层再次按请求拦截（即使模型伪造调用也不会外呼）
        if (handler.requiresWebSearch() && (!webEnabled || !context.isWebSearchEnabled())) {
            return ToolOutcome.error("联网搜索未开启", elapsedMs(start));
        }
        if (argsObject == null) {
            return ToolOutcome.error("工具参数不是有效 JSON", elapsedMs(start));
        }
        try {
            String result = handler.execute(argsObject, context);
            return new ToolOutcome(result == null ? "" : result, elapsedMs(start), null);
        } catch (Throwable e) {
            log.warn("Tool execution failed: {} - {}", name, e.getMessage());
            return ToolOutcome.error("工具执行失败: " + e.getMessage(), elapsedMs(start));
        }
    }

    /** 分析工具结果：生成步骤摘要/网页来源，并在知识库检索成功时下发 search 事件。 */
    private void enrichStep(AgentStep step, String tool, JsonObject args, String rawResult,
                            Map<String, WebSource> webSources,
                            List<PendingSearchEvent> pendingSearches) {
        if ("search_knowledge".equals(tool)) {
            PendingSearchEvent event = parseKnowledgeEvent(args, rawResult);
            step.setHits(event.hits.size());
            List<String> sourceNames = new ArrayList<>();
            for (SearchHit hit : event.hits) {
                String name = hit.getName();
                if (name != null && !name.isBlank() && !sourceNames.contains(name)) {
                    sourceNames.add(name);
                    if (sourceNames.size() >= 3) {
                        break;
                    }
                }
            }
            step.setHitSources(sourceNames.isEmpty() ? null : sourceNames);
            step.setSummary(event.hits.isEmpty() ? "未命中相关切片" : "命中 " + event.hits.size() + " 条切片");
            pendingSearches.add(event);
            return;
        }
        if ("list_documents".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("documents") && json.get("documents").isJsonArray()
                    ? json.getAsJsonArray("documents").size() : 0;
            step.setSummary(count == 0 ? "未找到文档" : "找到 " + count + " 篇文档");
            return;
        }
        if ("read_document".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("chunks") && json.get("chunks").isJsonArray()
                    ? json.getAsJsonArray("chunks").size() : 0;
            int total = json != null && json.has("totalChunks") && !json.get("totalChunks").isJsonNull()
                    ? json.get("totalChunks").getAsInt() : count;
            String docName = json != null ? stringField(json, "docName") : null;
            if (docName != null && !docName.isBlank()) {
                step.setHitSources(List.of(docName));
            }
            step.setHits(count);
            PendingSearchEvent event = knowledgeToolEvent(args, json, docName);
            if (event != null) {
                pendingSearches.add(event);
            }
            step.setSummary("读取 " + count + " 个切片（共 " + total + " 个）");
            return;
        }
        if ("get_chunk_context".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("chunks") && json.get("chunks").isJsonArray()
                    ? json.getAsJsonArray("chunks").size() : 0;
            String docName = json != null ? stringField(json, "docName") : null;
            if (docName != null && !docName.isBlank()) {
                step.setHitSources(List.of(docName));
            }
            step.setHits(count > 0 ? 1 : 0);
            PendingSearchEvent event = knowledgeToolEvent(args, json, docName);
            if (event != null) {
                pendingSearches.add(event);
            }
            step.setSummary("返回 " + count + " 个切片上下文");
            return;
        }
        if ("web_search".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            List<WebSource> results = new ArrayList<>();
            if (json != null && json.has("results") && json.get("results").isJsonArray()) {
                for (JsonElement element : json.getAsJsonArray("results")) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject item = element.getAsJsonObject();
                    WebSource source = new WebSource(
                            stringField(item, "title"),
                            stringField(item, "url"),
                            firstNonBlank(stringField(item, "site_name"), stringField(item, "siteName")),
                            stringField(item, "date"),
                            stringField(item, "snippet"),
                            firstNonBlank(stringField(item, "site_icon"), stringField(item, "siteIcon")));
                    if (source.getUrl() == null || source.getUrl().isBlank()) {
                        continue;
                    }
                    results.add(source);
                    webSources.putIfAbsent(source.getUrl(), source);
                }
            }
            step.setResults(results);
            step.setHits(results.size());
            step.setSummary(results.isEmpty() ? "未找到网页结果" : "找到 " + results.size() + " 条网页结果");
            return;
        }
        if ("fetch_url".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            String url = json != null ? stringField(json, "url") : "";
            if ((url == null || url.isBlank()) && args != null) {
                url = stringField(args, "url");
            }
            String title = json != null ? stringField(json, "title") : "";
            String content = json != null ? stringField(json, "content") : "";
            WebSource source = new WebSource(
                    title == null || title.isBlank() ? url : title,
                    url,
                    hostOf(url),
                    null,
                    excerpt(content, 160),
                    null);
            List<WebSource> results = new ArrayList<>();
            if (url != null && !url.isBlank()) {
                results.add(source);
                webSources.putIfAbsent(url, source);
            }
            step.setResults(results);
            step.setSummary(title != null && !title.isBlank() ? "已抓取：" + title : "已抓取网页");
            return;
        }
        step.setSummary("执行成功");
    }

    /**
     * 把 read_document / get_chunk_context 的成功结果转换为 search 事件与 search_results 命中，
     * 使这些知识库工具与 search_knowledge 一样参与来源卡片与前端“已检索 N 个文档”汇总。
     */
    private PendingSearchEvent knowledgeToolEvent(JsonObject args, JsonObject json, String docName) {
        if (json == null) {
            return null;
        }
        String docId = stringField(json, "docId");
        String sourceUrl = docId != null && !docId.isBlank()
                ? "/knowledge/" + docId + "/chunks" : "";
        String query = args != null ? firstNonBlank(stringField(args, "query"),
                stringField(args, "docId"), stringField(args, "chunkId")) : "";
        if (query == null || query.isBlank()) {
            query = firstNonBlank(docName, docId);
        }
        List<SearchHit> hits = new ArrayList<>();
        int minRefIndex = Integer.MAX_VALUE;
        if (json.has("chunks") && json.get("chunks").isJsonArray()) {
            for (JsonElement element : json.getAsJsonArray("chunks")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                String chunkId = stringField(item, "chunkId");
                String content = stringField(item, "content");
                if (chunkId == null || chunkId.isBlank()) {
                    continue;
                }
                try {
                    if (item.has("refIndex") && !item.get("refIndex").isJsonNull()) {
                        minRefIndex = Math.min(minRefIndex, item.get("refIndex").getAsInt());
                    }
                } catch (Exception ignored) {
                    // ignore malformed refIndex
                }
                hits.add(new SearchHit(docId, chunkId, docName, sourceUrl, content, 0.0, null));
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        return new PendingSearchEvent(query, hits, minRefIndex);
    }

    private PendingSearchEvent parseKnowledgeEvent(JsonObject args, String rawResult) {
        List<SearchHit> hits = new ArrayList<>();
        int minRefIndex = Integer.MAX_VALUE;
        JsonObject json = parseJsonObject(rawResult);
        if (json != null && json.has("results") && json.get("results").isJsonArray()) {
            for (JsonElement element : json.getAsJsonArray("results")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                double score = 0;
                try {
                    if (item.has("score") && !item.get("score").isJsonNull()) {
                        score = item.get("score").getAsDouble();
                    }
                } catch (Exception ignored) {
                    // 忽略 score 解析异常
                }
                try {
                    if (item.has("refIndex") && !item.get("refIndex").isJsonNull()) {
                        minRefIndex = Math.min(minRefIndex, item.get("refIndex").getAsInt());
                    }
                } catch (Exception ignored) {
                    // 忽略 refIndex 解析异常
                }
                hits.add(new SearchHit(
                        stringField(item, "docId"),
                        stringField(item, "chunkId"),
                        stringField(item, "docName"),
                        stringField(item, "sourceUrl"),
                        stringField(item, "content"),
                        score,
                        stringField(item, "uploadTime")));
            }
        }
        String query = args != null ? stringField(args, "query") : null;
        return new PendingSearchEvent(query == null ? "" : query, hits, minRefIndex);
    }

    private RagResponse finalizeAnswer(String question, String sessionId, String rawContent,
                                       SourceRegistry registry, List<AgentStep> steps,
                                       Map<String, WebSource> webSources,
                                       Map<String, SearchHit> mergedSearchHits,
                                       String thinkingText, Integer thinkingSeconds,
                                       boolean replaceLastTurn, List<?> attachments,
                                       int promptTokens, int completionTokens) {
        String answer = rawContent;
        List<RagResponse.CitationInfo> citations = new ArrayList<>();
        List<Chunk> chunks = registry.toChunks();
        if (!chunks.isEmpty()) {
            answer = CitationService.normalizeAnswerCitations(rawContent, chunks, promptService);
            citations = CitationService.parseCitations(answer, chunks, promptService);
        }

        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        List<WebSource> webSourceList = new ArrayList<>(webSources.values());
        List<SearchHit> searchHits = new ArrayList<>(mergedSearchHits.values());
        persistToSqlite(sessionId, question, answer, citations, thinkingText, thinkingSeconds,
                searchHits.isEmpty() ? null : searchHits, replaceLastTurn, attachments, steps);

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setIntent("agent");
        response.setCitations(citations);
        response.setSteps(new ArrayList<>(steps));
        response.setWebSources(webSourceList);
        if (promptTokens > 0 || completionTokens > 0) {
            response.setUsage(new StreamUsage(promptTokens, completionTokens));
            log.info("Agent completed (session={}, steps={}): promptTokens={}, completionTokens={}",
                    sessionId, steps.size(), promptTokens, completionTokens);
        }
        return response;
    }

    private RagResponse completeSimpleTurn(String question, String answer, String sessionId,
                                           boolean replaceLastTurn, List<?> attachments) {
        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }
        persistToSqlite(sessionId, question, answer, new ArrayList<>(), null, null, null,
                replaceLastTurn, attachments, new ArrayList<>());
        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setIntent("agent");
        response.setCitations(new ArrayList<>());
        response.setSteps(new ArrayList<>());
        response.setWebSources(new ArrayList<>());
        return response;
    }

    private void persistInterrupted(String sessionId, String question, String partialAnswer,
                                    String thinking, Integer thinkingSeconds,
                                    List<AgentStep> steps, List<SearchHit> searchHits,
                                    boolean replaceLastTurn, List<?> attachments) {
        if (sessionId == null) {
            return;
        }
        boolean hasAnswer = partialAnswer != null && !partialAnswer.isBlank();
        boolean hasSteps = steps != null && !steps.isEmpty();
        boolean hasThinking = thinking != null && !thinking.isBlank();
        // 即使尚无正文，只要有已完成步骤或已生成的思考，也要保存 assistant 行承载 agent_steps/thinking，
        // 否则刷新后执行过程与网页来源会全部丢失。
        boolean hasAssistant = hasAnswer || hasSteps || hasThinking;
        if (replaceLastTurn) {
            sessionMemoryService.removeLastTurn(sessionId);
        }
        sessionMemoryService.addMessage(sessionId, "user", question);
        if (hasAnswer) {
            sessionMemoryService.addMessage(sessionId, "assistant", partialAnswer);
        }
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            int messageCount = sessionRepository.countMessages(sessionId) + (hasAssistant ? 2 : 1);
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);
            if (hasAssistant) {
                sessionRepository.saveMessage(sessionId, "assistant",
                        partialAnswer == null ? "" : partialAnswer,
                        new ArrayList<>(), thinking, thinkingSeconds,
                        searchHits == null || searchHits.isEmpty() ? null : searchHits,
                        null, normalizeInterruptedSteps(steps));
                sessionRepository.markLastAssistantInterrupted(sessionId);
            }
        } catch (Exception e) {
            log.warn("Failed to persist interrupted agent stream to SQLite: {}", e.getMessage());
        }
    }

    /** 中断持久化：未完成的 running 步骤标记为 error，避免刷新后显示“进行中” */
    private static List<AgentStep> normalizeInterruptedSteps(List<AgentStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        List<AgentStep> normalized = new ArrayList<>();
        for (AgentStep step : steps) {
            AgentStep copy = snapshot(step);
            if ("running".equals(copy.getStatus())) {
                copy.setStatus("error");
                if (copy.getError() == null || copy.getError().isBlank()) {
                    copy.setError("生成已中断");
                }
                if (copy.getSummary() == null || copy.getSummary().isBlank()) {
                    copy.setSummary("执行中断");
                }
            }
            normalized.add(copy);
        }
        return normalized;
    }

    private void persistToSqlite(String sessionId, String question, String answer,
                                 List<RagResponse.CitationInfo> citations, String thinking,
                                 Integer thinkingSeconds, List<SearchHit> searchResults,
                                 boolean replaceLastTurn, List<?> attachments, List<AgentStep> steps) {
        if (sessionId == null) {
            return;
        }
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            int messageCount = sessionRepository.countMessages(sessionId) + 2;
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);
            sessionRepository.saveMessage(sessionId, "assistant", answer, citations,
                    thinking, thinkingSeconds,
                    searchResults == null || searchResults.isEmpty() ? null : searchResults,
                    null,
                    steps == null || steps.isEmpty() ? null : steps);
        } catch (Exception e) {
            log.warn("Failed to persist agent turn to SQLite: {}", e.getMessage());
        }
    }

    /**
     * “先…再…”两步多跳问题：若模型首轮只做了一次知识库检索就准备作答，
     * 追加一条用户提醒要求完成第二步检索（避免一次宽泛检索覆盖多跳问题）。
     */
    private static void appendSequentialMultiHopReminder(String question, List<AgentStep> steps,
                                                         List<JsonObject> messages, int round, int maxSteps) {
        if (question == null || !question.contains("先") || !question.contains("再")) {
            return;
        }
        if (round + 1 >= maxSteps) {
            return;
        }
        long kbSuccess = 0;
        for (AgentStep step : steps) {
            if ("success".equals(step.getStatus()) && step.getTool() != null) {
                switch (step.getTool()) {
                    case "search_knowledge", "read_document", "get_chunk_context" -> kbSuccess++;
                    default -> {
                    }
                }
            }
        }
        if (kbSuccess < 2) {
            JsonObject reminder = new JsonObject();
            reminder.addProperty("role", "user");
            reminder.addProperty("content",
                    "【继续检索】这是“先…再…”的两步多跳问题：你目前只完成了 1 次知识库检索。"
                            + "请立即再调用一次 search_knowledge 检索问题的第二部分"
                            + "（使用第一步确认的名称或关键词），获得结果后再给出最终回答。");
            messages.add(reminder);
        }
    }

    private String buildSystemPrompt(List<ChatMessage> history, String summary,
                                     List<String> safeDocIds, boolean webEnabled) {
        StringBuilder sb = new StringBuilder(promptService.getSystemPrompt());
        sb.append("\n\n# Agent 工具使用规范\n")
                .append("- 在 agent 模式下，工具返回的检索结果与网页内容即视为参考资料。\n")
                .append("- 重要：回答任何需要资料的问题前，必须先调用工具检索。在尚未调用任何工具之前，")
                .append("禁止直接给出兜底回复，也禁止声称知识库中没有资料。\n")
                .append("- 你可以分多步调用工具收集信息；同一轮可以并行发起多个相互独立的工具调用。\n")
                .append("- 知识库检索优先使用 search_knowledge；需要浏览文档列表、通读文档或扩展切片上下文时，")
                .append("使用 list_documents / read_document / get_chunk_context。\n")
                .append("- read_document / get_chunk_context 的 docId / chunkId 必须来自 search_knowledge 或 list_documents ")
                .append("真实返回的 ID；禁止凭空猜测或编造文档 ID。不确定 docId 时先用 list_documents 或 search_knowledge 按关键词检索。\n")
                .append("- 对比、汇总或多跳问题必须拆解为子问题：只要问题中出现\"对比/比较/各自/分别/哪个更高/综合对比/汇总\"等")
                .append("字样，或明显涉及多个对象/多个子问题，就必须至少发起两次独立的 search_knowledge 调用，")
                .append("分别检索每个对象或子问题后再综合回答；禁止只用一次宽泛检索覆盖所有子问题。\n")
                .append("- 多跳问题（例如\"先在 A 中确认某信息，再据此查 B\"）必须分别检索两处资料：先检索 A 确认信息，")
                .append("再用确认出的名称/关键词检索 B；不能只检索一次，也不能只引用其中一篇文档。")
                .append("对\"先…再…\"类问题，必须至少调用两次 search_knowledge：第一次只查前半步（如确认制度名称），")
                .append("第二次用前半步得到的名称只查后半步（如住宿标准）；即使第一次检索碰巧包含后半步信息，")
                .append("也必须按两步分别检索后再回答。\n")
                .append("- 区分业务工具与知识库工具：员工手册、公司制度、政策、流程、项目文档中的规定属于知识库，")
                .append("必须用 search_knowledge / read_document 等知识库工具检索；getOrderStatus / getUserAnnualLeave ")
                .append("只用于查询某个具体订单/员工的数据，不能用来回答制度类问题。\n")
                .append("- 所有知识库工具（search_knowledge、read_document、get_chunk_context）返回的切片都带有 ")
                .append("refIndex（文档引用编号）。引用知识库内容时必须使用对应的 [refIndex] 格式；")
                .append("只引用直接、必要地回答本题的知识库资料。如果某篇其他文档只是内容相似、可以互相印证或顺带提及，")
                .append("不要引用它，也不要在答案中提及它；禁止添加“注：其他文档也记录了…”“某某也与此一致”之类的旁证、")
                .append("交叉核对或题外补充。禁止给未实际引用的文档标注 [n] 编号；")
                .append("业务工具结果与网页结果不要标注 [n] 编号。\n")
                .append("回答时优先沿用检索资料中的原始术语和表述（尤其是资料中的专有名词、职能称谓和数字），不要随意替换成同义改写。\n")
                .append("每次工具结果都明确标注了各自的 refIndex；引用不同文档的事实时必须使用该文档对应的 refIndex")
                .append("（不要把所有引用都写成 [1]）。多跳/对比问题中实际用到的每一篇文档都要在对应事实后标注其 [refIndex]，")
                .append("不得遗漏其中任何一篇。\n")
                .append("- 同一问题若同时涉及业务数据（订单、年假等）和知识库资料，必须分别调用业务工具和知识库工具，")
                .append("业务工具结果不能替代知识库检索；在尚未针对某个子问题调用对应工具前，")
                .append("不得声称知识库或工具中没有相关信息。\n")
                .append("- 如果检索结果不足或不相关，可以换关键词、调整作用域再次检索；信息足够后直接给出最终回答，不要再调用工具。\n")
                .append("- 保持知芽身份与上述回答规则；不要编造资料中没有的信息。\n");
        if (webEnabled) {
            sb.append("- 本次允许联网：可使用 web_search 搜索互联网、使用 fetch_url 抓取网页正文。")
                    .append("网页来源不需要 [n] 引用编号，可在正文中说明信息来自网页。\n");
        }
        if (!safeDocIds.isEmpty()) {
            sb.append("\n【附件文档】用户随本轮消息附带了文档：")
                    .append(String.join("、", safeDocIds))
                    .append("。请优先在这些文档中检索（search_knowledge 会先按附件作用域检索，无命中再回退全局知识库）。\n");
        }
        if (summary != null && !summary.isEmpty()) {
            sb.append("\n\n【对话背景摘要】\n").append(summary);
        }
        String historyText = TextUtil.formatHistory(history,
                TextUtil.PROMPT_HISTORY_MAX_CHARS,
                TextUtil.PROMPT_HISTORY_MESSAGE_MAX_CHARS);
        if (!historyText.isEmpty()) {
            sb.append("\n\n【近期对话】\n").append(historyText);
        }
        return sb.toString();
    }

    /** 在系统提示末尾追加与当前问题相关的检索要求（近因位置更易被模型遵守）。 */
    private static String withQuestionHints(String prompt, String question) {
        StringBuilder sb = new StringBuilder(prompt);
        if (question != null && question.contains("先") && question.contains("再")) {
            sb.append("\n\n【本轮检索要求】本题包含\"先…再…\"的两步依赖："
                    + "必须先调用 search_knowledge 只检索前半步，得到结果后再调用 search_knowledge "
                    + "用前半步确认的名称检索后半步；不得把两步合并为一次查询，也不得只调用一次检索。\n");
        }
        sb.append("\n【引用纪律】只引用直接且必要地回答本题的文档，并在对应事实后标注其 [refIndex]；")
                .append("不要引用仅作相似参考、旁证或交叉核对的其他文档，不要提及这类文档的名称，")
                .append("也不要写出“另记录有/也与此一致/可相互印证”等题外补充。")
                .append("回答中的专有名词、技术术语和职能称谓必须沿用资料原文的完整表述，")
                .append("不要替换成近义泛称或省略关键修饰语。\n");
        return sb.toString();
    }

    private static String greetingReply(String question) {
        if (question.contains("你好") || question.contains("您好")) {
            return "您好！请问有什么可以帮您的？";
        }
        if (question.contains("谢谢") || question.contains("感谢")) {
            return "不客气，还有其他问题随时问我。";
        }
        return "好的，如果您有任何问题，随时告诉我。";
    }

    private static RagException wrapStreamError(Exception error) {
        if (error instanceof RagException ragException) {
            return ragException;
        }
        return new RagException.GenerationException(
                error.getMessage() != null ? error.getMessage() : "模型调用失败", error);
    }

    private static JsonObject parseArgs(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return new JsonObject();
        }
        try {
            JsonElement element = JsonParser.parseString(arguments);
            if (element != null && element.isJsonObject()) {
                return element.getAsJsonObject();
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> toArgsMap(JsonObject args) {
        if (args == null) {
            return new LinkedHashMap<>();
        }
        try {
            Type type = new TypeToken<Map<String, Object>>() { }.getType();
            Map<String, Object> map = gson.fromJson(args, type);
            return map != null ? map : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    static String summarizeArgs(String tool, JsonObject args) {
        if (args == null) {
            return "(参数无法解析)";
        }
        String value = null;
        if ("search_knowledge".equals(tool) || "web_search".equals(tool)) {
            value = stringField(args, "query");
        } else if ("list_documents".equals(tool)) {
            value = stringField(args, "query");
            if (value == null || value.isBlank()) {
                String folder = stringField(args, "folderId");
                value = folder == null || folder.isBlank() ? "全部文档" : "文件夹 " + folder;
            }
        } else if ("read_document".equals(tool)) {
            value = stringField(args, "docId");
        } else if ("get_chunk_context".equals(tool)) {
            value = stringField(args, "chunkId");
        } else if ("fetch_url".equals(tool)) {
            value = stringField(args, "url");
        } else if ("getOrderStatus".equals(tool)) {
            value = stringField(args, "orderId");
        } else if ("getUserAnnualLeave".equals(tool)) {
            value = stringField(args, "employeeId");
        }
        if (value == null || value.isBlank()) {
            for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    value = entry.getValue().getAsString();
                    break;
                }
            }
        }
        if (value == null || value.isBlank()) {
            value = args.toString();
        }
        return excerpt(value, 60);
    }

    private static String stringField(JsonObject json, String field) {
        if (json == null || !json.has(field) || json.get(field).isJsonNull()) {
            return null;
        }
        try {
            return json.get(field).getAsString();
        } catch (Exception e) {
            return json.get(field).toString();
        }
    }

    private static JsonObject parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(raw);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractToolError(String rawResult) {
        JsonObject json = parseJsonObject(rawResult);
        if (json != null && json.has("error") && !json.get("error").isJsonNull()) {
            String error = stringField(json, "error");
            if (error != null && !error.isBlank()) {
                return excerpt(error, 300);
            }
        }
        return null;
    }

    static String truncateToolResult(String result, int maxChars) {
        if (result == null) {
            return "";
        }
        if (maxChars <= 0 || result.length() <= maxChars) {
            return result;
        }
        if (maxChars <= TRUNCATED_MARKER.length()) {
            return result.substring(0, maxChars);
        }
        return result.substring(0, maxChars - TRUNCATED_MARKER.length()) + TRUNCATED_MARKER;
    }

    /**
     * 累计工具结果超出预算时，优先截断最早的工具结果（替换为占位说明），
     * 仍超出则裁剪最新的工具结果，确保总长度不超过 budget。
     */
    static void enforceContextBudget(List<JsonObject> messages, int budget) {
        if (messages == null || budget <= 0) {
            return;
        }
        List<JsonObject> toolMessages = new ArrayList<>();
        int total = 0;
        for (JsonObject msg : messages) {
            if (isToolMessage(msg)) {
                String content = contentOf(msg);
                toolMessages.add(msg);
                total += content.length();
            }
        }
        if (total <= budget) {
            return;
        }
        // 从最早的工具消息开始，将其压缩为占位提示（不把短内容替换得更长）
        for (int i = 0; i < toolMessages.size() - 1 && total > budget; i++) {
            JsonObject msg = toolMessages.get(i);
            String content = contentOf(msg);
            if (content.length() > BUDGET_TRUNCATED_PLACEHOLDER.length()) {
                total -= content.length() - BUDGET_TRUNCATED_PLACEHOLDER.length();
                setContent(msg, BUDGET_TRUNCATED_PLACEHOLDER);
            }
        }
        // 占位提示本身也可能累计超过预算：从最旧开始清空（保留最新一条直到最后裁剪），保证总长度 <= budget
        for (int i = 0; i < toolMessages.size() - 1 && total > budget; i++) {
            JsonObject msg = toolMessages.get(i);
            String content = contentOf(msg);
            if (!content.isEmpty()) {
                total -= content.length();
                setContent(msg, "");
            }
        }
        if (total > budget && !toolMessages.isEmpty()) {
            JsonObject newest = toolMessages.get(toolMessages.size() - 1);
            int others = total - contentOf(newest).length();
            int allowed = Math.max(0, budget - others);
            String content = contentOf(newest);
            if (content.length() > allowed) {
                setContent(newest, allowed > 0 ? content.substring(0, allowed) : "");
            }
        }
    }

    private static boolean isToolMessage(JsonObject msg) {
        return msg != null && msg.has("role") && !msg.get("role").isJsonNull()
                && "tool".equals(msg.get("role").getAsString());
    }

    private static String contentOf(JsonObject msg) {
        if (msg == null || !msg.has("content") || msg.get("content").isJsonNull()) {
            return "";
        }
        try {
            return msg.get("content").getAsString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void setContent(JsonObject msg, String content) {
        msg.addProperty("content", content);
    }

    private static String excerpt(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.length() <= maxChars ? compact : compact.substring(0, maxChars) + "…";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) {
                return null;
            }
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return null;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0, Math.round((System.nanoTime() - startNanos) / 1_000_000.0));
    }

    private static AgentStep snapshot(AgentStep step) {
        return new AgentStep(step.getStepIndex(), step.getToolCallId(), step.getTool(),
                step.getArgsSummary(), step.getArgs(), step.getStatus(), step.getSummary(),
                step.getHits(),
                step.getHitSources() == null ? null : new ArrayList<>(step.getHitSources()),
                step.getResults() == null ? null : new ArrayList<>(step.getResults()),
                step.getError(), step.getDurationMs(), step.getReasoning());
    }

    private static final class PendingSearchEvent {
        private final String query;
        private final List<SearchHit> hits;
        private final int minRefIndex;

        private PendingSearchEvent(String query, List<SearchHit> hits, int minRefIndex) {
            this.query = query;
            this.hits = hits;
            this.minRefIndex = minRefIndex;
        }
    }

    private static final class RoundOutcome {
        private SiliconFlowClient.ToolStreamResult result;
        private Exception error;
        private boolean cancelled;
        private String reasoning;
        private Integer thinkingSeconds;
    }

    private static final class ToolOutcome {
        private final String raw;
        private final long durationMs;
        private final String error;

        private ToolOutcome(String raw, long durationMs, String error) {
            this.raw = raw;
            this.durationMs = durationMs;
            this.error = error;
        }

        private static ToolOutcome error(String message, long durationMs) {
            return new ToolOutcome(null, durationMs, message);
        }
    }

    /** 复用 SearchKnowledgeTool 的 docId 安全过滤（避免重复实现两套规则）。 */
    private static final class SearchKnowledgeToolAdapter {
        private static List<String> sanitize(List<String> ids) {
            if (ids == null || ids.isEmpty()) {
                return List.of();
            }
            List<String> safe = new ArrayList<>();
            for (String id : ids) {
                if (id == null) {
                    continue;
                }
                String trimmed = id.trim();
                if (SAFE_DOC_ID.matcher(trimmed).matches() && !safe.contains(trimmed)) {
                    safe.add(trimmed);
                    if (safe.size() >= MAX_DOC_IDS) {
                        break;
                    }
                }
            }
            return safe;
        }
    }
}
