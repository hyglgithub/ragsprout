package dev.pi.ai;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Assistant message produced by a provider stream.
 *
 * <p>Mutable: adapters build the final message incrementally and emit partial
 * snapshots through the event stream. Consumers must treat instances received
 * from streaming events as immutable snapshots (adapters emit copies).</p>
 *
 * <p><b>Threading:</b> a streaming adapter mutates this instance on the
 * provider I/O thread — {@code content} is appended/replaced per delta — while
 * the consumer thread walks it through {@link #copy()}. {@code content} is
 * therefore a copy-on-write list so that iteration during streaming can never
 * throw {@link java.util.ConcurrentModificationException}.</p>
 */
public final class AssistantMessage implements Message {

    public final String api;
    public final String provider;
    public String model;
    public String responseModel;
    public String responseId;
    public final List<ContentPart> content = new CopyOnWriteArrayList<>();
    public Usage usage = new Usage();
    public StopReason stopReason = StopReason.PENDING;
    public String errorMessage;
    public String rawStopReason;
    public Boolean endTurn;
    public DeferredHandle deferred;
    public final long timestamp;

    public AssistantMessage(String api, String provider, String model, long timestamp) {
        this.api = api;
        this.provider = provider;
        this.model = model;
        this.timestamp = timestamp;
    }

    public static AssistantMessage pending(String api, String provider, String model) {
        return new AssistantMessage(api, provider, model, System.currentTimeMillis());
    }

    @Override
    public long timestamp() {
        return timestamp;
    }

    /** Deep-enough copy for emitting snapshots while streaming mutates this instance. */
    public AssistantMessage copy() {
        AssistantMessage copy = new AssistantMessage(api, provider, model, timestamp);
        for (ContentPart part : content) {
            if (part instanceof ToolCall toolCall) {
                copy.content.add(toolCall.copy());
            } else {
                copy.content.add(part);
            }
        }
        copy.responseModel = responseModel;
        copy.responseId = responseId;
        copy.usage = usage.copy();
        copy.stopReason = stopReason;
        copy.errorMessage = errorMessage;
        copy.rawStopReason = rawStopReason;
        copy.endTurn = endTurn;
        copy.deferred = deferred;
        return copy;
    }

    public List<ToolCall> toolCalls() {
        return content.stream()
                .filter(part -> part instanceof ToolCall)
                .map(part -> (ToolCall) part)
                .toList();
    }

    /** Concatenated text blocks, for display. */
    public String text() {
        StringBuilder sb = new StringBuilder();
        for (ContentPart part : content) {
            if (part instanceof TextContent text) {
                sb.append(text.text());
            }
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "AssistantMessage{model=" + model + ", stopReason=" + stopReason.wireName()
                + ", content=" + content.size() + " blocks, " + usage + "}";
    }
}
