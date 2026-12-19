package dev.pi.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * Context snapshot passed into the low-level agent loop (port of pi-agent
 * AgentContext). Messages are mutable by design: the loop appends assistant
 * partials and tool results in place, matching the TS original.
 */
public final class AgentContext {

    public String systemPrompt;
    public final List<AgentMessage> messages = new ArrayList<>();
    public final List<AgentTool> tools = new ArrayList<>();

    public AgentContext(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public AgentContext copy() {
        AgentContext copy = new AgentContext(systemPrompt);
        copy.messages.addAll(messages);
        copy.tools.addAll(tools);
        return copy;
    }
}
