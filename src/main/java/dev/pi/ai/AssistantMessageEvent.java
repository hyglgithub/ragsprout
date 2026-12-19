package dev.pi.ai;

/**
 * Event protocol for {@link AssistantMessageEventStream}.
 *
 * <p>Port of pi-ai AssistantMessageEvent. Streams emit {@code start} before
 * partial updates, then terminate with either {@code done} (success) or
 * {@code error} (stopReason "error" or "aborted" plus errorMessage).</p>
 */
public sealed interface AssistantMessageEvent {

    AssistantMessage partial();

    record Start(AssistantMessage partial) implements AssistantMessageEvent {
    }

    record TextStart(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record TextDelta(int contentIndex, String delta, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record TextEnd(int contentIndex, String content, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ThinkingStart(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ThinkingDelta(int contentIndex, String delta, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ThinkingEnd(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ToolCallStart(int contentIndex, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ToolCallDelta(int contentIndex, String delta, AssistantMessage partial) implements AssistantMessageEvent {
    }

    record ToolCallEnd(int contentIndex, ToolCall toolCall, AssistantMessage partial)
            implements AssistantMessageEvent {
    }

    record Done(StopReason reason, AssistantMessage message) implements AssistantMessageEvent {
        @Override
        public AssistantMessage partial() {
            return message;
        }
    }

    record ErrorEvent(StopReason reason, AssistantMessage error) implements AssistantMessageEvent {
        @Override
        public AssistantMessage partial() {
            return error;
        }
    }
}
