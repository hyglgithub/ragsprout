package dev.pi.ai;

import java.util.List;

/**
 * Result of one executed tool call, sent back to the model.
 *
 * <p>Port of pi-ai ToolResultMessage. {@code details} is arbitrary structured
 * data for logs/UI and is not sent to the LLM.</p>
 */
public final class ToolResultMessage implements Message {

    public final String toolCallId;
    public final String toolName;
    public final List<ContentPart> content;
    public final Object details;
    public final Usage usage;
    public final List<String> addedToolNames;
    public final boolean isError;
    public final long timestamp;

    public ToolResultMessage(String toolCallId, String toolName, List<ContentPart> content, Object details,
            Usage usage, List<String> addedToolNames, boolean isError, long timestamp) {
        this.toolCallId = toolCallId;
        this.toolName = toolName;
        this.content = List.copyOf(content);
        this.details = details;
        this.usage = usage;
        this.addedToolNames = addedToolNames == null ? List.of() : List.copyOf(addedToolNames);
        this.isError = isError;
        this.timestamp = timestamp;
    }

    public static ToolResultMessage error(String toolCallId, String toolName, String message) {
        return new ToolResultMessage(toolCallId, toolName,
                List.of(new TextContent(message)), null, null, null, true, System.currentTimeMillis());
    }

    @Override
    public long timestamp() {
        return timestamp;
    }

    public String text() {
        StringBuilder sb = new StringBuilder();
        for (ContentPart part : content) {
            if (part instanceof TextContent text) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text.text());
            }
        }
        return sb.toString();
    }
}
