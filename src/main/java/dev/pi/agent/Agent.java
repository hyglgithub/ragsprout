package dev.pi.agent;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.EventStream;

import dev.pi.ai.Model;
import dev.pi.ai.Models;
import dev.pi.ai.StreamOptions;
import dev.pi.agent.harness.Result;
import dev.pi.agent.harness.compaction.Compaction;
import dev.pi.agent.harness.compaction.CompactionError;
import dev.pi.agent.harness.compaction.CompactionLlm;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * Stateful agent facade over {@link AgentLoop} (port of pi-agent agent.ts core).
 *
 * <p>Holds system prompt, model, thinking level, tools, and transcript.
 * {@link #prompt} runs the loop synchronously and rejects reentry while a run
 * is active — use {@link #steer} or {@link #followUp} to queue messages into a
 * running agent. Subscribers see every {@link AgentEvent} of every run, and
 * the {@code isStreaming}/{@code streamingMessage}/{@code pendingToolCalls}/
 * {@code errorMessage} accessors mirror the TS AgentState.</p>
 */
public final class Agent {

    private String systemPrompt;
    private Model model;
    private StreamOptions.ThinkingLevel thinkingLevel;
    private final List<AgentTool> tools = new ArrayList<>();
    private final List<AgentMessage> messages = new ArrayList<>();
    private final List<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<>();
    private String apiKey;
    private Compaction.CompactionSettings compactionSettings = Compaction.CompactionSettings.defaults();
    private Compaction.BranchSummarySettings branchSummarySettings = Compaction.BranchSummarySettings.defaults();

    private final LinkedBlockingQueue<AgentMessage> steeringQueue = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<AgentMessage> followUpQueue = new LinkedBlockingQueue<>();
    private final Set<String> pendingToolCalls = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean runningFlag =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile AgentMessage streamingMessage;
    private volatile String errorMessage;
    private volatile AbortSignal abortSignal;
    private final StreamFn streamFn;

    public Agent(String systemPrompt, Model model) {
        this(systemPrompt, model, (m, c, o) -> Models.streamSimple(m, c, o));
    }

    /** Port of the TS Agent's streamFn injection point. */
    public Agent(String systemPrompt, Model model, StreamFn streamFn) {
        this.systemPrompt = systemPrompt;
        this.model = model;
        this.streamFn = streamFn;
    }

    // -------------------------------------------------------------- state

    public String systemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public Model model() {
        return model;
    }

    public void setModel(Model model) {
        this.model = model;
    }

    public StreamOptions.ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    public void setThinkingLevel(StreamOptions.ThinkingLevel thinkingLevel) {
        this.thinkingLevel = thinkingLevel;
    }

    public String apiKey() {
        return apiKey != null ? apiKey : Models.resolveApiKey(model.provider());
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public Compaction.CompactionSettings compactionSettings() {
        return compactionSettings;
    }

    public void setCompactionSettings(Compaction.CompactionSettings settings) {
        this.compactionSettings = settings == null ? Compaction.CompactionSettings.defaults() : settings;
    }

    public Compaction.BranchSummarySettings branchSummarySettings() {
        return branchSummarySettings;
    }

    public void setBranchSummarySettings(Compaction.BranchSummarySettings settings) {
        this.branchSummarySettings = settings == null ? Compaction.BranchSummarySettings.defaults() : settings;
    }

    public List<AgentTool> tools() {
        return tools;
    }

    public List<AgentMessage> messages() {
        return messages;
    }

    public boolean isStreaming() {
        return runningFlag.get();
    }

    public AgentMessage streamingMessage() {
        return streamingMessage;
    }

    public Set<String> pendingToolCalls() {
        return pendingToolCalls;
    }

    public String errorMessage() {
        return errorMessage;
    }

    public void subscribe(Consumer<AgentEvent> listener) {
        listeners.add(listener);
    }

    // ------------------------------------------------------------- queues

    /**
     * Queues a steering message into the running agent. Injected after the
     * current turn's tool calls finish, before the next model call.
     */
    public void steer(String message) {
        steeringQueue.add(AgentMessage.user(message));
    }

    /**
     * Queues a follow-up message, processed after the agent would otherwise
     * stop; a non-empty follow-up queue restarts the loop.
     */
    public void followUp(String message) {
        followUpQueue.add(AgentMessage.user(message));
    }

    /** True while either queue still holds messages. */
    public boolean hasPendingQueueMessages() {
        return !steeringQueue.isEmpty() || !followUpQueue.isEmpty();
    }

    /** Aborts the active run (no-op when idle). */
    public void abort() {
        AbortSignal signal = abortSignal;
        if (signal != null) {
            signal.abort();
        }
    }

    // -------------------------------------------------------------- prompt

    /**
     * Runs one prompt through the agent loop, blocking until the run settles.
     * Rejects immediately when a run is already active (use steer/followUp
     * instead), mirroring the TS Agent.
     */
    public List<AgentMessage> prompt(String prompt, AbortSignal externalSignal) {
        if (!runningFlag.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "Agent is already processing a prompt. Use steer() or followUp() to queue messages, "
                            + "or wait for completion.");
        }
        errorMessage = null;
        AbortSignal signal = new AbortSignal();
        abortSignal = signal;
        if (externalSignal != null) {
            externalSignal.addListener(s -> signal.abort());
        }
        try {
            return runPrompt(prompt, signal);
        } finally {
            abortSignal = null;
            runningFlag.set(false);
            streamingMessage = null;
        }
    }

    private List<AgentMessage> runPrompt(String prompt, AbortSignal signal) {
        compactIfNeeded(signal);
        AgentContext context = new AgentContext(systemPrompt);
        context.tools.addAll(tools);
        context.messages.addAll(messages);

        AgentLoopConfig config = new AgentLoopConfig();
        config.model = model;
        config.thinkingLevel = thinkingLevel;
        config.apiKey = apiKey();
        config.getSteeringMessages = () -> CompletableFuture.completedFuture(drain(steeringQueue));
        config.getFollowUpMessages = () -> CompletableFuture.completedFuture(drain(followUpQueue));

        EventStream<AgentEvent, List<AgentMessage>> run = AgentLoop.agentLoop(
                List.of(AgentMessage.user(prompt)), context, config, signal, streamFn);

        for (AgentEvent event : run) {
            trackState(event);
            for (Consumer<AgentEvent> listener : listeners) {
                listener.accept(event);
            }
        }
        List<AgentMessage> newMessages = run.result().join();
        messages.addAll(newMessages);
        return newMessages;
    }

    private void compactIfNeeded(AbortSignal signal) {
        if (!compactionSettings.enabled() || messages.isEmpty()) {
            return;
        }
        long contextWindow = model.contextWindow() > 0 ? model.contextWindow() : 128_000L;
        Compaction.ContextUsageEstimate estimate = Compaction.estimateContextTokens(messages);
        if (!Compaction.shouldCompact(estimate.tokens(), contextWindow, compactionSettings)) {
            return;
        }
        Result<CompactionLlm.SummaryText, CompactionError> result = CompactionLlm.generateSummaryWithUsage(
                messages, model, compactionSettings.reserveTokens(), signal, null, null, thinkingLevel);
        if (result instanceof Result.Ok<CompactionLlm.SummaryText, CompactionError> ok) {
            messages.clear();
            messages.add(new CompactionSummaryMessage(ok.value().text(), estimate.tokens(),
                    System.currentTimeMillis()));
        }
    }

    private static List<AgentMessage> drain(LinkedBlockingQueue<AgentMessage> queue) {
        List<AgentMessage> drained = new ArrayList<>();
        queue.drainTo(drained);
        return drained;
    }

    private void trackState(AgentEvent event) {
        switch (event) {
            case AgentEvent.MessageUpdate update -> streamingMessage = update.message();
            case AgentEvent.MessageStart start -> {
                if (start.message() instanceof LlmMessage llm
                        && llm.message() instanceof dev.pi.ai.AssistantMessage) {
                    streamingMessage = start.message();
                }
            }
            case AgentEvent.ToolExecutionStart start -> pendingToolCalls.add(start.toolCallId());
            case AgentEvent.ToolExecutionEnd end -> pendingToolCalls.remove(end.toolCallId());
            case AgentEvent.MessageEnd ended -> {
                if (ended.message() instanceof LlmMessage llm
                        && llm.message() instanceof dev.pi.ai.AssistantMessage assistant
                        && (assistant.stopReason == dev.pi.ai.StopReason.ERROR
                                || assistant.stopReason == dev.pi.ai.StopReason.ABORTED)) {
                    errorMessage = assistant.errorMessage;
                }
            }
            default -> {
            }
        }
    }
}
