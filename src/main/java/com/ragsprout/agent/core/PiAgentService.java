package com.ragsprout.agent.core;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.ragsprout.agent.config.AgentProperties;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.AgentStep;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchHit;
import com.ragsprout.agent.domain.WebSource;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.core.PiAgentSupport;
import com.ragsprout.agent.core.SourceRegistry;
import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.service.prompt.PromptService;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.core.skill.PiSkillRegistry;
import com.ragsprout.agent.core.tool.PiTool;
import com.ragsprout.agent.core.tool.PiToolCatalog;
import com.ragsprout.agent.core.tool.UseSkillTool;
import com.ragsprout.agent.service.rag.RagService;
import com.ragsprout.agent.tool.ToolRegistry;
import dev.pi.agent.AgentContext;
import dev.pi.agent.AgentEvent;
import dev.pi.agent.AgentLoop;
import dev.pi.agent.AgentLoopConfig;
import dev.pi.agent.AgentMessage;
import dev.pi.agent.AgentTool;
import dev.pi.agent.LlmMessage;
import dev.pi.agent.StreamFn;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.ContentPart;
import dev.pi.ai.Context;
import dev.pi.ai.EventStream;
import dev.pi.ai.Message;
import dev.pi.ai.Model;
import dev.pi.ai.Models;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.UserMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Pi agent core — the single execution engine of the application.
 *
 * <p>Every request runs on the vendored {@code dev.pi.agent.AgentLoop} with
 * the {@code dev.pi.ai} streaming model API: the model autonomously decides
 * which native {@code PiTool}s to call, loads {@code SKILL.md} skills via
 * {@code use_skill}, and iterates multi-step tool use. Around the loop this
 * class provides the product integration: session history/summary, streaming
 * callbacks for SSE, context-budget/truncation hooks, citation registration,
 * persistence and cancellation.</p>
 */
@Slf4j
@Service
public class PiAgentService {

    static final String SILICONFLOW_PROVIDER = "siliconflow";
    private static final double TEMPERATURE = 0.1;

    private final SiliconFlowProperties siliconFlowConfig;
    private final SessionMemoryService sessionMemoryService;
    private final SessionRepository sessionRepository;
    private final PromptService promptService;
    private final PiToolCatalog toolCatalog;
    private final PiSkillRegistry skillRegistry;
    private final AgentProperties agentConfig;
    /** Optional custom stream function (tests / advanced embedding); null uses Models.streamSimple. */
    private final StreamFn customStreamFn;

    private final Gson gson = new Gson();

    @Autowired
    public PiAgentService(SiliconFlowProperties siliconFlowConfig,
                          SessionMemoryService sessionMemoryService,
                          SessionRepository sessionRepository,
                          PromptService promptService,
                          PiToolCatalog toolCatalog,
                          PiSkillRegistry skillRegistry,
                          AgentProperties agentConfig) {
        this(siliconFlowConfig, sessionMemoryService, sessionRepository, promptService,
                toolCatalog, skillRegistry, agentConfig, null);
    }

    public PiAgentService(SiliconFlowProperties siliconFlowConfig,
                          SessionMemoryService sessionMemoryService,
                          SessionRepository sessionRepository,
                          PromptService promptService,
                          PiToolCatalog toolCatalog,
                          PiSkillRegistry skillRegistry,
                          AgentProperties agentConfig,
                          StreamFn customStreamFn) {
        this.siliconFlowConfig = siliconFlowConfig != null ? siliconFlowConfig : new SiliconFlowProperties();
        this.sessionMemoryService = sessionMemoryService;
        this.sessionRepository = sessionRepository;
        this.promptService = promptService;
        this.toolCatalog = toolCatalog != null ? toolCatalog : new PiToolCatalog(new ToolRegistry());
        this.skillRegistry = skillRegistry != null ? skillRegistry : new PiSkillRegistry();
        this.agentConfig = agentConfig != null ? agentConfig : new AgentProperties();
        this.customStreamFn = customStreamFn;
    }

    /** Convenience constructor preserving the ToolRegistry-based test/embedding API. */
    public PiAgentService(SiliconFlowProperties siliconFlowConfig,
                          SessionMemoryService sessionMemoryService,
                          SessionRepository sessionRepository,
                          PromptService promptService,
                          ToolRegistry toolRegistry,
                          AgentProperties agentConfig) {
        this(siliconFlowConfig, sessionMemoryService, sessionRepository, promptService,
                new PiToolCatalog(toolRegistry), new PiSkillRegistry(), agentConfig, null);
    }

    public PiAgentService(SiliconFlowProperties siliconFlowConfig,
                          SessionMemoryService sessionMemoryService,
                          SessionRepository sessionRepository,
                          PromptService promptService,
                          ToolRegistry toolRegistry,
                          AgentProperties agentConfig,
                          StreamFn customStreamFn) {
        this(siliconFlowConfig, sessionMemoryService, sessionRepository, promptService,
                new PiToolCatalog(toolRegistry), new PiSkillRegistry(), agentConfig, customStreamFn);
    }

    public PiAgentService(SiliconFlowProperties siliconFlowConfig,
                          SessionMemoryService sessionMemoryService,
                          SessionRepository sessionRepository,
                          PromptService promptService,
                          ToolRegistry toolRegistry,
                          AgentProperties agentConfig,
                          StreamFn customStreamFn,
                          PiSkillRegistry skillRegistry) {
        this(siliconFlowConfig, sessionMemoryService, sessionRepository, promptService,
                new PiToolCatalog(toolRegistry), skillRegistry, agentConfig, customStreamFn);
    }

    // ------------------------------------------------------------ sync API

    public RagResponse execute(String question) {
        return execute(question, null);
    }

    public RagResponse execute(String question, String sessionId) {
        return execute(question, sessionId, false, false, null, false, null);
    }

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
            log.error("Pi agent pipeline failed", e);
            throw new RagException.GenerationException("Agent pipeline failed", e);
        }
    }

    // ------------------------------------------------------------ streaming API

    public void executeStreaming(String question, String sessionId, boolean thinking, boolean search,
                                 List<String> docIds, boolean replaceLastTurn, List<?> attachments,
                                 RagService.StreamCallback callback) {
        try {
            RagResponse response = runAgent(question, sessionId, thinking, search, docIds,
                    replaceLastTurn, attachments, callback);
            if (response != null) {
                callback.onComplete(response);
            }
        } catch (Exception e) {
            log.error("Pi agent streaming pipeline failed", e);
            callback.onError(e);
        }
    }

    private static final class SilentListener implements RagService.StreamCallback {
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

    // ------------------------------------------------------------ engine run

    private RagResponse runAgent(String question, String sessionId, boolean thinking, boolean search,
                                 List<String> docIds, boolean replaceLastTurn, List<?> attachments,
                                 RagService.StreamCallback listener) {
        List<String> safeDocIds = PiAgentSupport.sanitizeDocIds(docIds);

        // 短问候规则快速路径：带附件或开启联网搜索时跳过
        if (safeDocIds.isEmpty() && !search && PiAgentSupport.isGreetingFastPath(question)) {
            String answer = PiAgentSupport.greetingReply(question);
            if (!listener.isCancelled()) {
                listener.onToken(answer);
            }
            return PiAgentSupport.completeSimpleTurn(sessionMemoryService, sessionRepository,
                    question, answer, sessionId, replaceLastTurn, attachments);
        }

        List<ChatMessage> history = sessionId != null
                ? new ArrayList<>(sessionMemoryService.getMessages(sessionId)) : new ArrayList<>();
        if (replaceLastTurn && !history.isEmpty()) {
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

        String baseSystemPrompt = PiAgentSupport.withQuestionHints(
                PiAgentSupport.buildSystemPrompt(promptService, history, summary, safeDocIds, search,
                        skillRegistry.autoLoadInstructions(), skillRegistry.catalogPrompt(search)),
                question);
        SourceRegistry registry = new SourceRegistry();
        ToolContext toolContext = new ToolContext(question, safeDocIds, search, registry);

        List<AgentStep> steps = new ArrayList<>();
        Map<String, WebSource> webSources = new LinkedHashMap<>();
        Map<String, SearchHit> mergedSearchHits = new LinkedHashMap<>();

        // 取消前置检查：尚未调用模型前已取消，则只持久化用户消息
        if (listener.isCancelled()) {
            PiAgentSupport.persistInterrupted(sessionMemoryService, sessionRepository, sessionId, question,
                    "", null, null, null, steps, new ArrayList<>(mergedSearchHits.values()),
                    replaceLastTurn, attachments);
            return null;
        }

        int maxSteps = Math.max(1, agentConfig.getMaxSteps());
        String modelId = agentConfig.getModel() != null && !agentConfig.getModel().isBlank()
                ? agentConfig.getModel() : siliconFlowConfig.getChatModel();
        String baseUrl = siliconFlowConfig.getBaseUrl() != null ? siliconFlowConfig.getBaseUrl()
                : "https://api.siliconflow.cn/v1";
        long requestMaxTokens = thinking
                ? siliconFlowConfig.getThinkingMaxTokens() : siliconFlowConfig.getStreamMaxTokens();
        Model model = Model.builder(modelId, modelId, Models.API_OPENAI, SILICONFLOW_PROVIDER, baseUrl)
                .reasoning(true)
                .contextWindow(128_000)
                .maxTokens(requestMaxTokens)
                .build();

        List<PiTool> piTools = toolCatalog.buildRequestTools(toolContext, listener,
                agentConfig.getToolResultMaxChars());
        if (!piTools.isEmpty() && !skillRegistry.isEmpty()) {
            piTools.add(new UseSkillTool(skillRegistry, listener, agentConfig.getToolResultMaxChars()));
        }
        java.util.Set<String> webToolNames = PiToolCatalog.webToolNames(piTools);
        List<AgentTool> agentTools = new ArrayList<>(piTools);
        boolean noTools = agentTools.isEmpty()
                || (!search && agentTools.size() == webToolNames.size());

        AbortSignal signal = new AbortSignal();
        HookState hookState = new HookState(noTools, maxSteps);

        AgentContext context = new AgentContext(noTools
                ? baseSystemPrompt + PiAgentSupport.FORCED_FINAL_SUFFIX : baseSystemPrompt);
        context.tools.addAll(agentTools);

        AgentLoopConfig config = new AgentLoopConfig();
        config.model = model;
        config.apiKey = siliconFlowConfig.getApiKey();
        config.thinkingLevel = thinking ? StreamOptions.ThinkingLevel.MEDIUM : StreamOptions.ThinkingLevel.OFF;
        config.toolExecution = AgentLoopConfig.ToolExecution.PARALLEL;
        config.prepareNextTurn = turnContext -> {
            hookState.onTurnCompleted(turnContext);
            if (hookState.shouldForceNext) {
                hookState.shouldForceNext = false;
                AgentContext next = turnContext.context().copy();
                next.systemPrompt = baseSystemPrompt + PiAgentSupport.FORCED_FINAL_SUFFIX;
                next.tools.clear();
                return CompletableFuture.completedFuture(
                        new AgentLoopConfig.TurnUpdate(next, null, null));
            }
            return CompletableFuture.completedFuture(null);
        };
        config.shouldStopAfterTurn = turnContext -> CompletableFuture.completedFuture(
                hookState.forceNoTools && hookState.completedToolRounds >= hookState.forcedTurnTarget);
        config.transformContext = messages ->
                CompletableFuture.completedFuture(transformContext(messages, question, hookState));
        config.afterToolCall = resultContext -> {
            Object details = resultContext.result() != null ? resultContext.result().details() : null;
            if (details instanceof Map<?, ?> map && map.get("error") != null) {
                return CompletableFuture.completedFuture(
                        new AgentLoopConfig.AfterResult(null, null, Boolean.TRUE, null, null));
            }
            return CompletableFuture.completedFuture(null);
        };

        StreamFn delegate = customStreamFn != null
                ? customStreamFn
                : (m, c, o) -> Models.streamSimple(m, c, o);
        StreamFn requestStreamFn = (m, c, o) -> {
            if (listener.isCancelled()) {
                signal.abort();
                return errorStream(m, StopReason.ABORTED, "Request was aborted");
            }
            o.temperature(TEMPERATURE);
            o.maxTokens(requestMaxTokens);
            if (o.apiKey() == null || o.apiKey().isBlank()) {
                o.apiKey(siliconFlowConfig.getApiKey());
            }
            Context effectiveContext = c;
            if (!search && !webToolNames.isEmpty()) {
                List<Tool> filtered = new ArrayList<>();
                for (Tool tool : c.tools()) {
                    if (!webToolNames.contains(tool.name())) {
                        filtered.add(tool);
                    }
                }
                effectiveContext = new Context(c.systemPrompt(), c.messages(), filtered);
            }
            try {
                AssistantMessageEventStream stream = delegate.stream(m, effectiveContext, o);
                if (stream == null) {
                    return errorStream(m, StopReason.ERROR, "模型流为空");
                }
                return stream;
            } catch (RuntimeException e) {
                return errorStream(m, StopReason.ERROR,
                        e.getMessage() != null ? e.getMessage() : String.valueOf(e));
            }
        };

        Bridge bridge = new Bridge(question, sessionId, listener, toolContext, signal,
                steps, webSources, mergedSearchHits);

        EventStream<AgentEvent, List<AgentMessage>> run = AgentLoop.agentLoop(
                List.of(AgentMessage.user(question)), context, config, signal, requestStreamFn);
        for (AgentEvent event : run) {
            bridge.onEvent(event);
        }
        List<AgentMessage> newMessages;
        try {
            newMessages = run.result().join();
        } catch (Exception e) {
            newMessages = List.of();
        }

        boolean cancelled = listener.isCancelled() || bridge.cancelled;
        List<SearchHit> searchHitList = new ArrayList<>(mergedSearchHits.values());
        String topThinking = bridge.lastRoundHasToolCalls ? null : bridge.lastRoundReasoning;
        Integer thinkingSeconds = bridge.lastRoundHasToolCalls ? null : bridge.lastRoundThinkingSeconds;
        Long thinkingDurationMs = bridge.lastRoundHasToolCalls ? null : bridge.lastRoundThinkingDurationMs;

        if (cancelled) {
            PiAgentSupport.persistInterrupted(sessionMemoryService, sessionRepository, sessionId, question,
                    bridge.answerSoFar.toString(), topThinking, thinkingSeconds, thinkingDurationMs,
                    steps, searchHitList, replaceLastTurn, attachments);
            return null;
        }
        if (bridge.errorMessage != null) {
            PiAgentSupport.persistInterrupted(sessionMemoryService, sessionRepository, sessionId, question,
                    bridge.answerSoFar.toString(), topThinking, thinkingSeconds, thinkingDurationMs,
                    steps, searchHitList, replaceLastTurn, attachments);
            throw wrapStreamError(new RuntimeException(bridge.errorMessage));
        }

        String rawContent = bridge.answerSoFar.toString();
        AssistantMessage finalAssistant = lastAssistantMessage(newMessages);
        if (rawContent.isBlank()) {
            PiAgentSupport.persistInterrupted(sessionMemoryService, sessionRepository, sessionId, question,
                    rawContent, bridge.lastRoundReasoning, bridge.lastRoundThinkingSeconds,
                    bridge.lastRoundThinkingDurationMs,
                    steps, searchHitList, replaceLastTurn, attachments);
            boolean forcedNoTools = finalAssistant != null && !finalAssistant.toolCalls().isEmpty();
            throw new RagException.GenerationException(forcedNoTools
                    ? "已达到最大步骤限制，模型未返回最终回答"
                    : "模型未返回有效回答，请稍后重试");
        }

        return PiAgentSupport.finalizeAnswer(promptService, sessionMemoryService, sessionRepository,
                question, sessionId, rawContent, registry, steps, webSources, mergedSearchHits,
                bridge.lastRoundReasoning, bridge.lastRoundThinkingSeconds, bridge.lastRoundThinkingDurationMs,
                replaceLastTurn, attachments,
                bridge.totalPromptTokens, bridge.totalCompletionTokens);
    }

    private static AssistantMessage lastAssistantMessage(List<AgentMessage> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgentMessage message = messages.get(i);
            if (message instanceof LlmMessage llm && llm.message() instanceof AssistantMessage assistant) {
                return assistant;
            }
        }
        return null;
    }

    private static RagException wrapStreamError(Exception error) {
        if (error instanceof RagException ragException) {
            return ragException;
        }
        return new RagException.GenerationException(
                error.getMessage() != null ? error.getMessage() : "模型调用失败", error);
    }

    // ------------------------------------------------------------ hooks

    private static final class HookState {
        final int maxSteps;
        boolean forceNoTools;
        int completedToolRounds;
        int forcedTurnTarget = Integer.MAX_VALUE;
        boolean shouldForceNext;

        private HookState(boolean noTools, int maxSteps) {
            this.maxSteps = maxSteps;
            if (noTools) {
                this.forceNoTools = true;
                this.forcedTurnTarget = 1;
            }
        }

        private void onTurnCompleted(AgentLoopConfig.TurnContext context) {
            completedToolRounds++;
            if (!forceNoTools && context.message() != null
                    && !context.message().toolCalls().isEmpty()
                    && completedToolRounds >= maxSteps) {
                forceNoTools = true;
                shouldForceNext = true;
                forcedTurnTarget = completedToolRounds + 1;
            }
        }
    }

    private List<AgentMessage> transformContext(List<AgentMessage> messages, String question,
                                                HookState hookState) {
        List<AgentMessage> transformed = new ArrayList<>(messages);
        if (!hookState.forceNoTools && PiAgentSupport.shouldAppendMultiHopReminder(
                question, countKbSuccess(messages), hookState.completedToolRounds,
                Math.max(1, agentConfig.getMaxSteps()))) {
            transformed.add(AgentMessage.llm(UserMessage.of(PiAgentSupport.MULTIHOP_REMINDER_TEXT)));
        }
        return applyContextBudget(transformed, agentConfig.getContextBudgetChars());
    }

    private static long countKbSuccess(List<AgentMessage> messages) {
        long count = 0;
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage llm && llm.message() instanceof ToolResultMessage trm) {
                String name = trm.toolName;
                if (name == null) {
                    continue;
                }
                if (!("search_knowledge".equals(name) || "read_document".equals(name)
                        || "get_chunk_context".equals(name))) {
                    continue;
                }
                if (trm.isError) {
                    continue;
                }
                if (PiAgentSupport.extractToolError(trm.text()) != null) {
                    continue;
                }
                count++;
            }
        }
        return count;
    }

    private static List<AgentMessage> applyContextBudget(List<AgentMessage> messages, int budget) {
        if (budget <= 0) {
            return messages;
        }
        List<Integer> positions = new ArrayList<>();
        List<ToolResultMessage> toolMessages = new ArrayList<>();
        List<String> contents = new ArrayList<>();
        List<Message> llmRefs = new ArrayList<>();
        int total = 0;
        for (int i = 0; i < messages.size(); i++) {
            AgentMessage message = messages.get(i);
            if (message instanceof LlmMessage llm && llm.message() instanceof ToolResultMessage trm) {
                String text = trm.text();
                positions.add(i);
                toolMessages.add(trm);
                contents.add(text);
                llmRefs.add(llm.message());
                total += text.length();
            }
        }
        if (total <= budget) {
            return messages;
        }
        String placeholder = PiAgentSupport.BUDGET_TRUNCATED_PLACEHOLDER;
        int n = contents.size();
        for (int i = 0; i < n - 1 && total > budget; i++) {
            String content = contents.get(i);
            if (content.length() > placeholder.length()) {
                total -= content.length() - placeholder.length();
                contents.set(i, placeholder);
            }
        }
        for (int i = 0; i < n - 1 && total > budget; i++) {
            String content = contents.get(i);
            if (!content.isEmpty()) {
                total -= content.length();
                contents.set(i, "");
            }
        }
        if (total > budget && n > 0) {
            int last = n - 1;
            int others = total - contents.get(last).length();
            int allowed = Math.max(0, budget - others);
            String content = contents.get(last);
            if (content.length() > allowed) {
                contents.set(last, allowed > 0 ? content.substring(0, allowed) : "");
            }
        }
        List<AgentMessage> result = new ArrayList<>(messages);
        for (int i = 0; i < n; i++) {
            ToolResultMessage original = toolMessages.get(i);
            String newContent = contents.get(i);
            if (newContent.equals(original.text())) {
                continue;
            }
            List<ContentPart> parts = newContent.isEmpty()
                    ? List.of(new TextContent("")) : List.of(new TextContent(newContent));
            ToolResultMessage replacement = new ToolResultMessage(
                    original.toolCallId, original.toolName, parts, original.details,
                    original.usage, original.addedToolNames, original.isError, original.timestamp);
            result.set(positions.get(i), AgentMessage.llm(replacement));
        }
        return result;
    }

    // ------------------------------------------------------------ stream helpers

    private static AssistantMessageEventStream errorStream(Model model, StopReason reason, String message) {
        AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
        error.stopReason = reason;
        error.errorMessage = message;
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        stream.push(new AssistantMessageEvent.ErrorEvent(reason, error));
        stream.end(null);
        return stream;
    }

    // ------------------------------------------------------------ event bridge

    private static final class RoundState {
        boolean active;
        boolean thinkingFlushed;
        boolean firstStepInRound = true;
        final StringBuilder reasoningBuffer = new StringBuilder();
        final StringBuilder contentDeltaBuffer = new StringBuilder();
        /** 本轮流式正文增量：仅当本轮不调用工具（最终回答轮）时才下发给前端并进入回答 */
        final List<String> textDeltas = new ArrayList<>();
        long roundStart;
        long thinkStart;
        long thinkContentStart;
        String reasoning;
        boolean hasToolCalls;
        Integer thinkingSeconds;
        Long thinkingDurationMs;

        void reset(long now) {
            active = false;
            thinkingFlushed = false;
            firstStepInRound = true;
            reasoningBuffer.setLength(0);
            contentDeltaBuffer.setLength(0);
            textDeltas.clear();
            roundStart = now;
            thinkStart = 0;
            thinkContentStart = 0;
            reasoning = null;
            hasToolCalls = false;
            thinkingSeconds = null;
            thinkingDurationMs = null;
        }
    }

    private static final class StepEntry {
        final AgentStep step;
        final JsonObject argsJson;

        private StepEntry(AgentStep step, JsonObject argsJson) {
            this.step = step;
            this.argsJson = argsJson;
        }
    }

    private final class Bridge {
        final String question;
        final String sessionId;
        final RagService.StreamCallback listener;
        final ToolContext toolContext;
        final AbortSignal signal;
        final List<AgentStep> steps;
        final Map<String, WebSource> webSources;
        final Map<String, SearchHit> mergedSearchHits;

        final Map<String, Deque<StepEntry>> runningByCallId = new HashMap<>();
        final List<PiAgentSupport.PendingSearchEvent> pendingSearches = new ArrayList<>();
        final StringBuilder answerSoFar = new StringBuilder();
        final RoundState round = new RoundState();

        int stepCounter = 0;
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        boolean cancelled = false;
        String errorMessage;
        String lastRoundReasoning;
        Integer lastRoundThinkingSeconds;
        Long lastRoundThinkingDurationMs;
        boolean lastRoundHasToolCalls;

        private Bridge(String question, String sessionId, RagService.StreamCallback listener,
                       ToolContext toolContext, AbortSignal signal, List<AgentStep> steps,
                       Map<String, WebSource> webSources, Map<String, SearchHit> mergedSearchHits) {
            this.question = question;
            this.sessionId = sessionId;
            this.listener = listener;
            this.toolContext = toolContext;
            this.signal = signal;
            this.steps = steps;
            this.webSources = webSources;
            this.mergedSearchHits = mergedSearchHits;
            this.round.reset(System.currentTimeMillis());
        }

        private void checkCancellation() {
            if (listener.isCancelled()) {
                cancelled = true;
                signal.abort();
            }
        }

        private void onEvent(AgentEvent event) {
            switch (event) {
                case AgentEvent.TurnStart turnStart -> {
                    pendingSearches.clear();
                    round.reset(System.currentTimeMillis());
                }
                case AgentEvent.MessageStart start -> {
                    if (start.message() instanceof LlmMessage llm
                            && llm.message() instanceof AssistantMessage) {
                        beginAssistantRound();
                    }
                }
                case AgentEvent.MessageUpdate update -> {
                    if (update.message() instanceof LlmMessage llm
                            && llm.message() instanceof AssistantMessage) {
                        handleUpdate(update.assistantMessageEvent());
                    }
                }
                case AgentEvent.MessageEnd end -> {
                    if (end.message() instanceof LlmMessage llm
                            && llm.message() instanceof AssistantMessage assistant) {
                        handleAssistantEnd(assistant);
                    }
                }
                case AgentEvent.ToolExecutionStart toolStart -> handleToolStart(toolStart);
                case AgentEvent.ToolExecutionEnd toolEnd -> handleToolEnd(toolEnd);
                case AgentEvent.TurnEnd turnEnd -> flushPendingSearches();
                default -> {
                }
            }
        }

        private void beginAssistantRound() {
            long now = System.currentTimeMillis();
            round.reset(now);
            round.active = true;
        }

        private void handleUpdate(AssistantMessageEvent event) {
            checkCancellation();
            if (event == null) {
                return;
            }
            if (event instanceof AssistantMessageEvent.ThinkingDelta thinkingDelta) {
                String delta = thinkingDelta.delta();
                if (delta == null || delta.isEmpty()) {
                    return;
                }
                if (round.thinkStart == 0) {
                    round.thinkStart = System.currentTimeMillis();
                }
                round.reasoningBuffer.append(delta);
                // 每一轮（包括中间的工具调用轮）的思考都实时下发给前端，
                // 让时间线呈现“思考 → 工具调用 → 思考 → … → 回答”的过程。
                if (!listener.isCancelled()) {
                    round.thinkingFlushed = true;
                    listener.onThinking(delta);
                }
                return;
            }
            if (event instanceof AssistantMessageEvent.ToolCallDelta) {
                return;
            }
            if (event instanceof AssistantMessageEvent.TextDelta textDelta) {
                String delta = textDelta.delta();
                if (delta == null || delta.isEmpty()) {
                    return;
                }
                if (round.thinkStart > 0 && round.thinkContentStart == 0) {
                    round.thinkContentStart = System.currentTimeMillis();
                }
                round.contentDeltaBuffer.append(delta);
                checkCancellation();
                if (!listener.isCancelled()) {
                    flushBufferedReasoning();
                    // 先缓存本轮正文：若本轮后续触发工具调用，这段正文只是中间过程，不应渲染为回答
                    round.textDeltas.add(delta);
                }
            }
        }

        private void flushBufferedReasoning() {
            if (!round.thinkingFlushed && round.reasoningBuffer.length() > 0) {
                round.thinkingFlushed = true;
                listener.onThinking(round.reasoningBuffer.toString());
            }
        }

        private void handleAssistantEnd(AssistantMessage assistant) {
            checkCancellation();
            String fullText = assistant.text();
            String thinking = extractThinking(assistant);
            if (thinking == null || thinking.isBlank()) {
                thinking = round.reasoningBuffer.length() > 0 ? round.reasoningBuffer.toString() : null;
            }
            if (thinking != null && thinking.isBlank()) {
                thinking = null;
            }
            boolean hasToolCalls = !assistant.toolCalls().isEmpty();
            round.reasoning = thinking;
            round.hasToolCalls = hasToolCalls;

            // 兜底：模型只在最终消息里携带 reasoning、没有流式 delta 时，在此补发思考（先于文本与工具事件）。
            if (!listener.isCancelled() && !round.thinkingFlushed && round.reasoning != null) {
                round.thinkingFlushed = true;
                listener.onThinking(round.reasoning);
            }

            if (fullText != null && !fullText.isBlank() && round.contentDeltaBuffer.length() == 0) {
                round.textDeltas.add(fullText);
                round.contentDeltaBuffer.append(fullText);
            }

            // 只有不调用工具的最终回答轮（或错误/中止的终止轮）的正文才作为回答输出；
            // 工具调用轮中模型附带的说明文字属于中间思考过程，不发送 token、不拼入最终回答。
            boolean terminalRound = !hasToolCalls
                    || assistant.stopReason == StopReason.ERROR
                    || assistant.stopReason == StopReason.ABORTED;
            if (terminalRound) {
                for (String delta : round.textDeltas) {
                    answerSoFar.append(delta);
                    if (!listener.isCancelled()) {
                        listener.onToken(delta);
                    }
                }
            }

            if (round.reasoning != null) {
                long start = round.thinkStart > 0 ? round.thinkStart
                        : (round.roundStart > 0 ? round.roundStart : System.currentTimeMillis());
                long end = round.thinkContentStart > 0 ? round.thinkContentStart : System.currentTimeMillis();
                long durationMs = Math.max(0L, end - start);
                round.thinkingDurationMs = durationMs;
                round.thinkingSeconds = (int) Math.max(1, Math.round(durationMs / 1000.0));
            } else {
                round.thinkingSeconds = null;
                round.thinkingDurationMs = null;
            }

            if (assistant.stopReason != StopReason.ERROR && assistant.stopReason != StopReason.ABORTED) {
                totalPromptTokens += (int) (assistant.usage.input
                        + assistant.usage.cacheRead + assistant.usage.cacheWrite);
                totalCompletionTokens += (int) assistant.usage.output;
            } else if (assistant.stopReason == StopReason.ERROR) {
                errorMessage = assistant.errorMessage != null ? assistant.errorMessage : "模型调用失败";
            }

            lastRoundReasoning = round.reasoning;
            lastRoundThinkingSeconds = round.thinkingSeconds;
            lastRoundThinkingDurationMs = round.thinkingDurationMs;
            lastRoundHasToolCalls = hasToolCalls;
        }

        private String extractThinking(AssistantMessage assistant) {
            if (assistant == null || assistant.content == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (ContentPart part : assistant.content) {
                if (part instanceof ThinkingContent tc && tc.thinking() != null) {
                    sb.append(tc.thinking());
                }
            }
            return sb.length() > 0 ? sb.toString() : null;
        }

        private void handleToolStart(AgentEvent.ToolExecutionStart start) {
            checkCancellation();
            Object rawArgs = start.args();
            JsonObject argsJson;
            Map<String, Object> argsMap;
            if (rawArgs == null) {
                argsJson = null;
                argsMap = new LinkedHashMap<>();
            } else {
                argsMap = PiAgentSupport.toArgsMap(rawArgs);
                try {
                    argsJson = gson.toJsonTree(argsMap).getAsJsonObject();
                } catch (Exception e) {
                    argsJson = null;
                }
            }
            AgentStep step = new AgentStep();
            step.setStepIndex(stepCounter++);
            step.setToolCallId(start.toolCallId());
            step.setTool(start.toolName());
            step.setArgsSummary(PiAgentSupport.summarizeArgs(start.toolName(), argsJson));
            step.setArgs(argsMap);
            step.setStatus("running");
            if (round.firstStepInRound) {
                round.firstStepInRound = false;
                if (round.reasoning != null && !round.reasoning.isBlank()) {
                    step.setReasoning(round.reasoning);
                    step.setReasoningDurationMs(round.thinkingDurationMs);
                }
            }
            steps.add(step);
            runningByCallId.computeIfAbsent(start.toolCallId(), k -> new ArrayDeque<>())
                    .addLast(new StepEntry(step, argsJson));
            listener.onStep(PiAgentSupport.snapshot(step));
        }

        private void handleToolEnd(AgentEvent.ToolExecutionEnd end) {
            checkCancellation();
            Deque<StepEntry> queue = runningByCallId.get(end.toolCallId());
            StepEntry entry = queue == null ? null : queue.pollFirst();
            AgentStep step;
            JsonObject argsJson;
            if (entry == null) {
                step = new AgentStep();
                step.setStepIndex(stepCounter++);
                step.setToolCallId(end.toolCallId());
                step.setTool(end.toolName());
                step.setArgsSummary(PiAgentSupport.summarizeArgs(end.toolName(), null));
                step.setArgs(new LinkedHashMap<>());
                step.setStatus("running");
                steps.add(step);
                argsJson = null;
            } else {
                step = entry.step;
                argsJson = entry.argsJson;
            }

            AgentTool.AgentToolResult result = end.result();
            String raw = null;
            String toolError = null;
            Long durationMs = null;
            boolean hasDetails = result != null && result.details() instanceof Map<?, ?>;
            if (hasDetails) {
                Map<?, ?> details = (Map<?, ?>) result.details();
                Object rawValue = details.get("raw");
                if (rawValue != null) {
                    raw = rawValue.toString();
                }
                Object errorValue = details.get("error");
                if (errorValue != null) {
                    toolError = errorValue.toString();
                }
                Object durationValue = details.get("durationMs");
                if (durationValue instanceof Number number) {
                    durationMs = number.longValue();
                }
            }
            if (toolError == null && raw != null) {
                String extracted = PiAgentSupport.extractToolError(raw);
                if (extracted != null && !extracted.isBlank()) {
                    toolError = extracted;
                }
            }
            if (toolError == null && end.isError() && raw == null) {
                String text = resultText(result);
                toolError = PiAgentSupport.excerpt(text.isBlank() ? "工具执行失败" : text, 300);
            }

            if (toolError != null) {
                step.setStatus("error");
                step.setError(toolError);
                step.setSummary("执行失败");
            } else {
                step.setStatus("success");
                step.setSummary("执行成功");
                PiAgentSupport.PendingSearchEvent event = PiAgentSupport.enrichStep(
                        step, end.toolName(), argsJson, raw == null ? "" : raw, webSources);
                if (event != null) {
                    pendingSearches.add(event);
                }
            }
            step.setDurationMs(durationMs != null ? durationMs : 0L);
            listener.onStep(PiAgentSupport.snapshot(step));
        }

        private String resultText(AgentTool.AgentToolResult result) {
            if (result == null || result.content() == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (ContentPart part : result.content()) {
                if (part instanceof TextContent text) {
                    sb.append(text.text());
                }
            }
            return sb.toString();
        }

        private void flushPendingSearches() {
            if (pendingSearches.isEmpty()) {
                return;
            }
            pendingSearches.sort(Comparator.comparingInt(
                    event -> event.minRefIndex == Integer.MAX_VALUE
                            ? Integer.MAX_VALUE : event.minRefIndex));
            for (PiAgentSupport.PendingSearchEvent event : pendingSearches) {
                for (SearchHit hit : event.hits) {
                    mergedSearchHits.putIfAbsent(hit.getChunkId(), hit);
                }
                listener.onSearch(event.query, event.hits);
            }
            pendingSearches.clear();
        }
    }
}
