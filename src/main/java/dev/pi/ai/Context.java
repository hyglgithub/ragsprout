package dev.pi.ai;

import java.util.List;

/** LLM request context: system prompt, transcript, tools. */
public record Context(String systemPrompt, List<Message> messages, List<Tool> tools) {

    public Context {
        messages = List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }
}
