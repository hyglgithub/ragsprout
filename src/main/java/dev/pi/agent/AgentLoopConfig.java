package dev.pi.agent;

import dev.pi.ai.Model;
import dev.pi.ai.StreamOptions;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Loop configuration (port of pi-agent AgentLoopConfig core hooks).
 */
public final class AgentLoopConfig {

    public Model model;
    public String apiKey;
    public StreamOptions.ThinkingLevel thinkingLevel;
    /** Sequential ("sequential") or concurrent ("parallel") tool execution. */
    public ToolExecution toolExecution = ToolExecution.PARALLEL;

    public enum ToolExecution { SEQUENTIAL, PARALLEL }

    /** Converts AgentMessages to LLM-compatible messages before each call. */
    public MessageConverter convertToLlm = messages ->
            java.util.concurrent.CompletableFuture.completedFuture(AgentMessage.convertToLlm(messages));
    /** Optional context transform applied before {@link #convertToLlm}. */
    public ContextTransformer transformContext;
    public BeforeToolCall beforeToolCall;
    public AfterToolCall afterToolCall;
    public ShouldStopAfterTurn shouldStopAfterTurn;
    /**
     * Returns steering messages to inject mid-run (port of getSteeringMessages).
     * Called after each turn's tool calls finish; returned messages join the
     * context before the next model call without skipping tool calls.
     */
    public MessageSource getSteeringMessages;
    /**
     * Returns follow-up messages to process once the agent would otherwise
     * stop (port of getFollowUpMessages). Non-empty results restart the loop.
     */
    public MessageSource getFollowUpMessages;
    /**
     * Called after {@code turn_end} before the loop decides whether another
     * request starts; may replace the context, model, or thinking level for
     * the next turn (port of prepareNextTurn). Null keeps current state.
     */
    public PrepareNextTurn prepareNextTurn;

    @FunctionalInterface
    public interface MessageSource {
        CompletableFuture<List<AgentMessage>> get();
    }

    @FunctionalInterface
    public interface PrepareNextTurn {
        CompletableFuture<TurnUpdate> prepare(TurnContext context);
    }

    /** Replacement runtime state for the next provider request. */
    public record TurnUpdate(AgentContext context, Model model, StreamOptions.ThinkingLevel thinkingLevel) {
    }

    @FunctionalInterface
    public interface MessageConverter {
        CompletableFuture<List<dev.pi.ai.Message>> convert(List<AgentMessage> messages);
    }

    @FunctionalInterface
    public interface ContextTransformer {
        CompletableFuture<List<AgentMessage>> transform(List<AgentMessage> messages);
    }

    /** Return a blocking result to prevent execution; null allows it. */
    @FunctionalInterface
    public interface BeforeToolCall {
        CompletableFuture<BeforeResult> before(ToolCallContext context);
    }

    /** Partial override of an executed tool result; null fields keep originals. */
    public record AfterResult(
            List<dev.pi.ai.ContentPart> content,
            Object details,
            Boolean isError,
            dev.pi.ai.Usage usage,
            Boolean terminate) {
    }

    @FunctionalInterface
    public interface AfterToolCall {
        CompletableFuture<AfterResult> after(ToolResultContext context);
    }

    @FunctionalInterface
    public interface ShouldStopAfterTurn {
        CompletableFuture<Boolean> shouldStop(TurnContext context);
    }

    public record BeforeResult(boolean block, String reason, boolean terminate) {

        public static BeforeResult allow() {
            return new BeforeResult(false, null, false);
        }

        public static BeforeResult block(String reason) {
            return new BeforeResult(true, reason, false);
        }
    }

    public record ToolCallContext(
            dev.pi.ai.AssistantMessage assistantMessage,
            dev.pi.ai.ToolCall toolCall,
            Object args,
            AgentContext context) {
    }

    public record ToolResultContext(
            dev.pi.ai.AssistantMessage assistantMessage,
            dev.pi.ai.ToolCall toolCall,
            Object args,
            AgentTool.AgentToolResult result,
            boolean isError,
            AgentContext context) {
    }

    public record TurnContext(
            dev.pi.ai.AssistantMessage message,
            List<dev.pi.ai.ToolResultMessage> toolResults,
            AgentContext context,
            List<AgentMessage> newMessages) {
    }
}
