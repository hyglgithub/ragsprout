package dev.pi.agent;

import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.ToolResultMessage;

import java.util.List;

/**
 * Events emitted by the agent loop (port of pi-agent AgentEvent).
 */
public sealed interface AgentEvent {

    record AgentStart() implements AgentEvent {
    }

    record AgentEnd(List<AgentMessage> messages) implements AgentEvent {
    }

    record TurnStart() implements AgentEvent {
    }

    record TurnEnd(AgentMessage message, List<ToolResultMessage> toolResults) implements AgentEvent {
    }

    record MessageStart(AgentMessage message) implements AgentEvent {
    }

    /** Only emitted for assistant messages during streaming. */
    record MessageUpdate(AgentMessage message, AssistantMessageEvent assistantMessageEvent) implements AgentEvent {
    }

    record MessageEnd(AgentMessage message) implements AgentEvent {
    }

    record ToolExecutionStart(String toolCallId, String toolName, Object args) implements AgentEvent {
    }

    record ToolExecutionUpdate(String toolCallId, String toolName, Object args, Object partialResult)
            implements AgentEvent {
    }

    record ToolExecutionEnd(String toolCallId, String toolName,
            AgentTool.AgentToolResult result, boolean isError) implements AgentEvent {
    }
}
