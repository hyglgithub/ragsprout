package dev.pi.ai;

import java.util.List;

/**
 * User message; the TS original allows a bare string or content blocks.
 * This port normalizes to a content list, with {@link #of(String)} for the
 * common text-only case.
 */
public final class UserMessage implements Message {

    public final List<ContentPart> content;
    public final long timestamp;

    public UserMessage(List<ContentPart> content, long timestamp) {
        this.content = List.copyOf(content);
        this.timestamp = timestamp;
    }

    @Override
    public long timestamp() {
        return timestamp;
    }

    public static UserMessage of(String text) {
        return new UserMessage(List.of(new TextContent(text)), System.currentTimeMillis());
    }

    public static UserMessage of(List<ContentPart> content) {
        return new UserMessage(content, System.currentTimeMillis());
    }

    /** Convenience accessor for single-text-block messages. */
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
