package dev.pi.agent;

import dev.pi.ai.Message;

/** Wrapper for the LLM roles (user, assistant, toolResult). */
public record LlmMessage(Message message) implements AgentMessage {
    @Override
    public long timestamp() {
        return message.timestamp();
    }
}
