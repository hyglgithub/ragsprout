package dev.pi.agent;

/**
 * Shell execution record for UI display; converted to a user message for the
 * LLM unless {@code excludeFromContext} is set (port of harness messages.ts
 * BashExecutionMessage).
 */
public record BashExecutionMessage(
        String command,
        String output,
        Integer exitCode,
        boolean cancelled,
        boolean truncated,
        String fullOutputPath,
        long timestamp,
        boolean excludeFromContext) implements AgentMessage {

    /** Rendered text sent to the model (port of bashExecutionToText). */
    public String toText() {
        StringBuilder text = new StringBuilder("Ran `" + command + "`\n");
        if (output != null && !output.isEmpty()) {
            text.append("```\n").append(output).append("\n```");
        } else {
            text.append("(no output)");
        }
        if (cancelled) {
            text.append("\n\n(command cancelled)");
        } else if (exitCode != null && exitCode != 0) {
            text.append("\n\nCommand exited with code ").append(exitCode);
        }
        if (truncated && fullOutputPath != null) {
            text.append("\n\n[Output truncated. Full output: ").append(fullOutputPath).append("]");
        }
        return text.toString();
    }
}
