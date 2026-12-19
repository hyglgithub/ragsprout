package dev.pi.agent;

import dev.pi.ai.ContentPart;
import dev.pi.ai.Tool;
import dev.pi.ai.Usage;

import java.util.List;
import java.util.Map;

/**
 * Tool definition used by the agent runtime (port of pi-agent AgentTool).
 *
 * <p>Extends the LLM-visible {@link Tool} with a Java {@code execute} callback.
 * Implementations throw on failure; the loop converts thrown errors into error
 * tool results.</p>
 */
public interface AgentTool {

    String name();

    String description();

    /** Human-readable label for display. */
    default String label() {
        return name();
    }

    Map<String, Object> parameters();

    /**
     * Optional compatibility shim applied to raw tool-call arguments before
     * schema validation (port of AgentTool.prepareArguments). Default is
     * identity.
     */
    default Map<String, Object> prepareArguments(Map<String, Object> args) {
        return args;
    }

    /**
     * Executes the tool call.
     *
     * @param toolCallId id of the requesting assistant tool-call block
     * @param args       validated arguments
     * @param signal     cooperative cancellation; tools should check it
     */
    AgentToolResult execute(String toolCallId, Map<String, Object> args, dev.pi.ai.AbortSignal signal)
            throws Exception;

    /** Result produced by a tool; content is what the model sees. */
    record AgentToolResult(
            List<ContentPart> content,
            Object details,
            Usage usage,
            List<String> addedToolNames,
            boolean terminate) {

        public static AgentToolResult text(String text) {
            return new AgentToolResult(List.of(new dev.pi.ai.TextContent(text)), Map.of(), null, null, false);
        }

        public static AgentToolResult error(String message) {
            return new AgentToolResult(List.of(new dev.pi.ai.TextContent(message)), Map.of(), null, null, false);
        }
    }

    /** Adapts an AgentTool to the LLM-visible shape. */
    static Tool toLlmTool(AgentTool tool) {
        return new Tool(tool.name(), tool.description(), tool.parameters());
    }
}
