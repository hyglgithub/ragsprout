package dev.pi.agent;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.EventStream;
import dev.pi.ai.Message;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.util.ToolValidator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Agent loop that works with messages throughout and transforms to LLM
 * messages only at the call boundary (port of pi-agent agent-loop.ts).
 */
public final class AgentLoop {

    /** Sink receiving loop events; may be called from streaming threads. */
    public interface EventSink {
        void emit(AgentEvent event);
    }

    /**
     * Starts an agent loop with new prompt messages, returning the run's event
     * stream whose result resolves to the run's new messages.
     */
    public static EventStream<AgentEvent, List<AgentMessage>> agentLoop(
            List<AgentMessage> prompts, AgentContext context, AgentLoopConfig config,
            AbortSignal signal, StreamFn streamFn) {
        EventStream<AgentEvent, List<AgentMessage>> stream = new EventStream<>(
                event -> event instanceof AgentEvent.AgentEnd,
                event -> ((AgentEvent.AgentEnd) event).messages());

        CompletableFuture.supplyAsync(() -> runAgentLoop(prompts, context, config, stream::push, signal, streamFn))
                .whenComplete((messages, error) -> {
                    if (error != null) {
                        stream.end(List.of());
                    } else {
                        stream.end(messages);
                    }
                });
        return stream;
    }

    /** Continue from the current context (last message must be user/toolResult). */
    public static EventStream<AgentEvent, List<AgentMessage>> agentLoopContinue(
            AgentContext context, AgentLoopConfig config, AbortSignal signal, StreamFn streamFn) {
        requireContinuable(context);
        EventStream<AgentEvent, List<AgentMessage>> stream = new EventStream<>(
                event -> event instanceof AgentEvent.AgentEnd,
                event -> ((AgentEvent.AgentEnd) event).messages());

        CompletableFuture.runAsync(() -> runLoop(context, new ArrayList<>(), config, signal, stream::push, streamFn))
                .whenComplete((ignored, error) -> stream.end(List.of()));
        return stream;
    }

    /** Synchronous entry mirroring runAgentLoop; returns the run's new messages. */
    public static List<AgentMessage> runAgentLoop(
            List<AgentMessage> prompts, AgentContext context, AgentLoopConfig config,
            EventSink emit, AbortSignal signal, StreamFn streamFn) {
        List<AgentMessage> newMessages = new ArrayList<>(prompts);
        AgentContext currentContext = context.copy();
        currentContext.messages.addAll(prompts);

        emit.emit(new AgentEvent.AgentStart());
        emit.emit(new AgentEvent.TurnStart());
        for (AgentMessage prompt : prompts) {
            emit.emit(new AgentEvent.MessageStart(prompt));
            emit.emit(new AgentEvent.MessageEnd(prompt));
        }

        runLoop(currentContext, newMessages, config, signal, emit, streamFn);
        return newMessages;
    }

    public static void requireContinuable(AgentContext context) {
        if (context.messages.isEmpty()) {
            throw new IllegalStateException("Cannot continue: no messages in context");
        }
        if (context.messages.get(context.messages.size() - 1) instanceof LlmMessage last
                && "assistant".equals(last.message().role())) {
            throw new IllegalStateException("Cannot continue from message role: assistant");
        }
    }

    // ------------------------------------------------------------------ loop

    private static void runLoop(
            AgentContext currentContext, List<AgentMessage> newMessages, AgentLoopConfig initialConfig,
            AbortSignal signal, EventSink emit, StreamFn streamFunction) {
        AgentLoopConfig config = initialConfig;
        boolean firstTurn = true;
        // Check for steering messages at start (user may have typed while waiting).
        List<AgentMessage> pendingMessages = drain(config.getSteeringMessages);

        // Outer loop: continues when queued follow-up messages arrive after the agent would stop.
        while (true) {
            boolean hasMoreToolCalls = true;

            // Inner loop: process tool calls and steering messages.
            while (hasMoreToolCalls || !pendingMessages.isEmpty()) {
                if (!firstTurn) {
                    emit.emit(new AgentEvent.TurnStart());
                } else {
                    firstTurn = false;
                }

                // Inject pending (steered/follow-up) messages before the next response.
                for (AgentMessage message : pendingMessages) {
                    emit.emit(new AgentEvent.MessageStart(message));
                    emit.emit(new AgentEvent.MessageEnd(message));
                    currentContext.messages.add(message);
                    newMessages.add(message);
                }
                pendingMessages = List.of();

                AssistantMessage message = streamAssistantResponse(
                        currentContext, config, signal, emit, streamFunction);
                newMessages.add(AgentMessage.llm(message));

                if (message.stopReason == StopReason.ERROR || message.stopReason == StopReason.ABORTED) {
                    emit.emit(new AgentEvent.TurnEnd(AgentMessage.llm(message), List.of()));
                    emit.emit(new AgentEvent.AgentEnd(List.copyOf(newMessages)));
                    return;
                }

                List<ToolCall> toolCalls = message.toolCalls();
                List<ToolResultMessage> toolResults = new ArrayList<>();
                hasMoreToolCalls = false;
                if (!toolCalls.isEmpty()) {
                    // A "length" stop means output was cut by the token limit, so tool
                    // arguments may be silently truncated; fail them instead of executing.
                    ExecutedToolBatch batch = message.stopReason == StopReason.LENGTH
                            ? failToolCallsFromTruncatedMessage(toolCalls, emit)
                            : executeToolCalls(currentContext, message, toolCalls, config, signal, emit);
                    toolResults.addAll(batch.messages);
                    hasMoreToolCalls = !batch.terminate;
                    for (ToolResultMessage result : toolResults) {
                        currentContext.messages.add(AgentMessage.toolResult(result));
                        newMessages.add(AgentMessage.toolResult(result));
                    }
                }

                emit.emit(new AgentEvent.TurnEnd(AgentMessage.llm(message), toolResults));

                // Replace context/model/thinking state for the next turn if requested.
                if (config.prepareNextTurn != null) {
                    AgentLoopConfig.TurnUpdate update = config.prepareNextTurn
                            .prepare(new AgentLoopConfig.TurnContext(message, toolResults, currentContext, newMessages))
                            .join();
                    if (update != null) {
                        if (update.context() != null) {
                            currentContext = update.context();
                        }
                        if (update.model() != null) {
                            AgentLoopConfig next = new AgentLoopConfig();
                            copyConfig(next, config);
                            next.model = update.model();
                            config = next;
                        }
                        if (update.thinkingLevel() != null) {
                            config.thinkingLevel = update.thinkingLevel();
                        }
                    }
                }

                if (config.shouldStopAfterTurn != null
                        && config.shouldStopAfterTurn.shouldStop(
                                new AgentLoopConfig.TurnContext(message, toolResults, currentContext, newMessages))
                        .join()) {
                    emit.emit(new AgentEvent.AgentEnd(List.copyOf(newMessages)));
                    return;
                }

                pendingMessages = drain(config.getSteeringMessages);
            }

            // Agent would stop here; check for follow-up messages.
            List<AgentMessage> followUpMessages = drain(config.getFollowUpMessages);
            if (!followUpMessages.isEmpty()) {
                pendingMessages = followUpMessages;
                continue;
            }
            break;
        }

        emit.emit(new AgentEvent.AgentEnd(List.copyOf(newMessages)));
    }

    private static List<AgentMessage> drain(AgentLoopConfig.MessageSource source) {
        if (source == null) {
            return List.of();
        }
        List<AgentMessage> messages = source.get().join();
        return messages == null ? List.of() : messages;
    }

    private static void copyConfig(AgentLoopConfig target, AgentLoopConfig source) {
        target.model = source.model;
        target.apiKey = source.apiKey;
        target.thinkingLevel = source.thinkingLevel;
        target.toolExecution = source.toolExecution;
        target.convertToLlm = source.convertToLlm;
        target.transformContext = source.transformContext;
        target.beforeToolCall = source.beforeToolCall;
        target.afterToolCall = source.afterToolCall;
        target.shouldStopAfterTurn = source.shouldStopAfterTurn;
        target.getSteeringMessages = source.getSteeringMessages;
        target.getFollowUpMessages = source.getFollowUpMessages;
        target.prepareNextTurn = source.prepareNextTurn;
    }

    /**
     * Streams one assistant response, converting AgentMessages to LLM messages
     * at the boundary and mirroring partials into the context.
     */
    private static AssistantMessage streamAssistantResponse(
            AgentContext context, AgentLoopConfig config, AbortSignal signal,
            EventSink emit, StreamFn streamFunction) {
        List<AgentMessage> messages = context.messages;
        if (config.transformContext != null) {
            messages = config.transformContext.transform(messages).join();
        }
        List<dev.pi.ai.Message> llmMessages = config.convertToLlm.convert(messages).join();

        List<Tool> tools = context.tools.stream().map(AgentTool::toLlmTool).toList();
        Context llmContext = new Context(context.systemPrompt, llmMessages, tools);

        StreamOptions options = new StreamOptions()
                .apiKey(config.apiKey)
                .signal(signal);
        if (config.thinkingLevel != null && config.thinkingLevel != StreamOptions.ThinkingLevel.OFF) {
            options.reasoning(config.thinkingLevel);
        }

        AssistantMessageEventStream response = streamFunction.stream(config.model, llmContext, options);

        boolean[] addedPartial = { false };
        for (AssistantMessageEvent event : response) {
            switch (event) {
                case AssistantMessageEvent.Start start -> {
                    context.messages.add(AgentMessage.llm(start.partial()));
                    addedPartial[0] = true;
                    emit.emit(new AgentEvent.MessageStart(AgentMessage.llm(start.partial().copy())));
                }
                case AssistantMessageEvent.Done done -> {
                    return finalizeAssistant(context, emit, done.message(), addedPartial[0]);
                }
                case AssistantMessageEvent.ErrorEvent error -> {
                    return finalizeAssistant(context, emit, error.error(), addedPartial[0]);
                }
                default -> {
                    AssistantMessage partial = event.partial();
                    if (partial != null && addedPartial[0]) {
                        context.messages.set(context.messages.size() - 1, AgentMessage.llm(partial));
                        emit.emit(new AgentEvent.MessageUpdate(AgentMessage.llm(partial.copy()), event));
                    }
                }
            }
        }

        AssistantMessage finalMessage = response.result().join();
        return finalizeAssistant(context, emit, finalMessage, addedPartial[0]);
    }

    private static AssistantMessage finalizeAssistant(
            AgentContext context, EventSink emit, AssistantMessage finalMessage, boolean addedPartial) {
        if (addedPartial) {
            context.messages.set(context.messages.size() - 1, AgentMessage.llm(finalMessage));
        } else {
            context.messages.add(AgentMessage.llm(finalMessage));
            emit.emit(new AgentEvent.MessageStart(AgentMessage.llm(finalMessage.copy())));
        }
        emit.emit(new AgentEvent.MessageEnd(AgentMessage.llm(finalMessage)));
        return finalMessage;
    }

    // ----------------------------------------------------------------- tools

    private record ExecutedToolBatch(List<ToolResultMessage> messages, boolean terminate) {
    }

    private record FinalizedToolCall(ToolCall toolCall, AgentTool.AgentToolResult result, boolean isError) {
    }

    private static ExecutedToolBatch failToolCallsFromTruncatedMessage(
            List<ToolCall> toolCalls, EventSink emit) {
        List<ToolResultMessage> messages = new ArrayList<>();
        for (ToolCall toolCall : toolCalls) {
            emit.emit(new AgentEvent.ToolExecutionStart(toolCall.id, toolCall.name, toolCall.arguments));
            FinalizedToolCall finalized = new FinalizedToolCall(toolCall, AgentTool.AgentToolResult.error(
                    "Tool call \"" + toolCall.name + "\" was not executed: the response hit the output token limit, "
                            + "so its arguments may be truncated. Re-issue the tool call with complete arguments."),
                    true);
            emitExecutionEnd(finalized, emit);
            messages.add(createToolResultMessage(finalized, emit));
        }
        return new ExecutedToolBatch(messages, false);
    }

    private static ExecutedToolBatch executeToolCalls(
            AgentContext currentContext, AssistantMessage assistantMessage, List<ToolCall> toolCalls,
            AgentLoopConfig config, AbortSignal signal, EventSink emit) {
        boolean hasSequentialToolCall = toolCalls.stream().anyMatch(call ->
                currentContext.tools.stream()
                        .filter(tool -> tool.name().equals(call.name))
                        .findFirst()
                        .map(tool -> tool instanceof SequentialTool)
                        .orElse(false));
        if (config.toolExecution == AgentLoopConfig.ToolExecution.SEQUENTIAL || hasSequentialToolCall) {
            return executeSequential(currentContext, assistantMessage, toolCalls, config, signal, emit);
        }
        return executeParallel(currentContext, assistantMessage, toolCalls, config, signal, emit);
    }

    /** Marker interface for tools that must not run concurrently. */
    public interface SequentialTool {
    }

    private static ExecutedToolBatch executeSequential(
            AgentContext currentContext, AssistantMessage assistantMessage, List<ToolCall> toolCalls,
            AgentLoopConfig config, AbortSignal signal, EventSink emit) {
        List<FinalizedToolCall> finalizedCalls = new ArrayList<>();
        List<ToolResultMessage> messages = new ArrayList<>();

        for (ToolCall toolCall : toolCalls) {
            emit.emit(new AgentEvent.ToolExecutionStart(toolCall.id, toolCall.name, toolCall.arguments));
            Prepared prepared = prepareToolCall(currentContext, assistantMessage, toolCall, config, signal);
            FinalizedToolCall finalized = prepared instanceof ImmediateOutcome immediate
                    ? immediate.finalized()
                    : executeAndFinalize(currentContext, assistantMessage, prepared, config, signal, emit);
            emitExecutionEnd(finalized, emit);
            messages.add(createToolResultMessage(finalized, emit));
            finalizedCalls.add(finalized);
            if (signal != null && signal.isAborted()) {
                break;
            }
        }
        return new ExecutedToolBatch(messages, shouldTerminateToolBatch(finalizedCalls));
    }

    private static ExecutedToolBatch executeParallel(
            AgentContext currentContext, AssistantMessage assistantMessage, List<ToolCall> toolCalls,
            AgentLoopConfig config, AbortSignal signal, EventSink emit) {
        // Prepare sequentially, execute concurrently, emit results in source order.
        List<CompletableFuture<FinalizedToolCall>> futures = new ArrayList<>();

        for (ToolCall toolCall : toolCalls) {
            emit.emit(new AgentEvent.ToolExecutionStart(toolCall.id, toolCall.name, toolCall.arguments));
            Prepared prepared = prepareToolCall(currentContext, assistantMessage, toolCall, config, signal);
            if (prepared instanceof ImmediateOutcome immediate) {
                emitExecutionEnd(immediate.finalized(), emit);
                futures.add(CompletableFuture.completedFuture(immediate.finalized()));
                if (signal != null && signal.isAborted()) {
                    break;
                }
                continue;
            }
            futures.add(CompletableFuture.supplyAsync(() -> {
                FinalizedToolCall finalized =
                        executeAndFinalize(currentContext, assistantMessage, prepared, config, signal, emit);
                emitExecutionEnd(finalized, emit);
                return finalized;
            }));
            if (signal != null && signal.isAborted()) {
                break;
            }
        }

        List<FinalizedToolCall> finalizedCalls = futures.stream().map(CompletableFuture::join).toList();
        List<ToolResultMessage> messages = new ArrayList<>();
        for (FinalizedToolCall finalized : finalizedCalls) {
            messages.add(createToolResultMessage(finalized, emit));
        }
        return new ExecutedToolBatch(messages, shouldTerminateToolBatch(finalizedCalls));
    }

    private sealed interface Prepared permits PreparedCall, ImmediateOutcome {
    }

    private record PreparedCall(ToolCall toolCall, AgentTool tool, Map<String, Object> args) implements Prepared {
    }

    private record ImmediateOutcome(FinalizedToolCall finalized) implements Prepared {

        private ImmediateOutcome(ToolCall toolCall, AgentTool.AgentToolResult result, boolean isError) {
            this(new FinalizedToolCall(toolCall, result, isError));
        }
    }

    private static Prepared prepareToolCall(
            AgentContext currentContext, AssistantMessage assistantMessage, ToolCall toolCall,
            AgentLoopConfig config, AbortSignal signal) {
        AgentTool tool = currentContext.tools.stream()
                .filter(candidate -> candidate.name().equals(toolCall.name))
                .findFirst()
                .orElse(null);
        if (tool == null) {
            return new ImmediateOutcome(toolCall, AgentTool.AgentToolResult.error("Tool " + toolCall.name + " not found"), true);
        }
        try {
            // Compatibility shim first, then schema validation (port of
            // prepareToolCallArguments + validateToolArguments).
            Map<String, Object> preparedArgs = tool.prepareArguments(toolCall.arguments);
            Map<String, Object> validatedArgs = ToolValidator.validateToolArguments(
                    AgentTool.toLlmTool(tool), preparedArgs);
            if (config.beforeToolCall != null) {
                AgentLoopConfig.BeforeResult before = config.beforeToolCall
                        .before(new AgentLoopConfig.ToolCallContext(assistantMessage, toolCall, validatedArgs, currentContext))
                        .join();
                if (signal != null && signal.isAborted()) {
                    return new ImmediateOutcome(toolCall, AgentTool.AgentToolResult.error("Operation aborted"), true);
                }
                if (before != null && before.block()) {
                    AgentTool.AgentToolResult result = AgentTool.AgentToolResult.error(
                            before.reason() != null ? before.reason() : "Tool execution was blocked");
                    if (before.terminate()) {
                        result = new AgentTool.AgentToolResult(result.content(), result.details(),
                                result.usage(), result.addedToolNames(), true);
                    }
                    return new ImmediateOutcome(toolCall, result, true);
                }
            }
            if (signal != null && signal.isAborted()) {
                return new ImmediateOutcome(toolCall, AgentTool.AgentToolResult.error("Operation aborted"), true);
            }
            return new PreparedCall(toolCall, tool, validatedArgs);
        } catch (Exception error) {
            return new ImmediateOutcome(toolCall,
                    AgentTool.AgentToolResult.error(errorMessage(error)), true);
        }
    }

    private static FinalizedToolCall executeAndFinalize(
            AgentContext currentContext, AssistantMessage assistantMessage, Prepared prepared,
            AgentLoopConfig config, AbortSignal signal, EventSink emit) {
        PreparedCall call = (PreparedCall) prepared;
        AgentTool.AgentToolResult result;
        boolean isError;
        try {
            result = call.tool().execute(call.toolCall().id, call.args(), signal);
            if (result == null || result.content() == null) {
                result = AgentTool.AgentToolResult.text("");
            }
            isError = false;
        } catch (Exception error) {
            result = AgentTool.AgentToolResult.error(errorMessage(error));
            isError = true;
        }

        if (config.afterToolCall != null) {
            try {
                AgentLoopConfig.AfterResult after = config.afterToolCall
                        .after(new AgentLoopConfig.ToolResultContext(
                                assistantMessage, call.toolCall(), call.args(), result, isError, currentContext))
                        .join();
                if (after != null) {
                    result = new AgentTool.AgentToolResult(
                            after.content() != null ? after.content() : result.content(),
                            after.details() != null ? after.details() : result.details(),
                            after.usage() != null ? after.usage() : result.usage(),
                            result.addedToolNames(),
                            after.terminate() != null ? after.terminate() : result.terminate());
                    if (after.isError() != null) {
                        isError = after.isError();
                    }
                }
            } catch (Exception error) {
                result = AgentTool.AgentToolResult.error(errorMessage(error));
                isError = true;
            }
        }
        return new FinalizedToolCall(call.toolCall(), result, isError);
    }

    private static boolean shouldTerminateToolBatch(List<FinalizedToolCall> finalizedCalls) {
        return !finalizedCalls.isEmpty()
                && finalizedCalls.stream().allMatch(finalized -> finalized.result().terminate());
    }

    private static void emitExecutionEnd(FinalizedToolCall finalized, EventSink emit) {
        emit.emit(new AgentEvent.ToolExecutionEnd(
                finalized.toolCall().id, finalized.toolCall().name, finalized.result(), finalized.isError()));
    }

    private static ToolResultMessage createToolResultMessage(FinalizedToolCall finalized, EventSink emit) {
        ToolResultMessage message = new ToolResultMessage(
                finalized.toolCall().id,
                finalized.toolCall().name,
                finalized.result().content(),
                finalized.result().details(),
                finalized.result().usage(),
                finalized.result().addedToolNames(),
                finalized.isError(),
                System.currentTimeMillis());
        emit.emit(new AgentEvent.MessageStart(AgentMessage.toolResult(message)));
        emit.emit(new AgentEvent.MessageEnd(AgentMessage.toolResult(message)));
        return message;
    }

    private static String errorMessage(Exception error) {
        return error.getMessage() != null ? error.getMessage() : String.valueOf(error);
    }

    private AgentLoop() {
    }
}
