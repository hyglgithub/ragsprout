package dev.pi.agent;

/**
 * Application-defined message; becomes a user message for the LLM
 * (port of harness messages.ts CustomMessage).
 *
 * @param customType application-defined type tag
 * @param content    plain string or a list of text/image content parts
 * @param display    whether UI layers should render it
 */
public record CustomMessage(
        String customType,
        Object content,
        boolean display,
        Object details,
        long timestamp) implements AgentMessage {

    public static CustomMessage of(String customType, String content) {
        return new CustomMessage(customType, content, true, null, System.currentTimeMillis());
    }
}
