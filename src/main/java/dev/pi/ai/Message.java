package dev.pi.ai;

import java.util.ArrayList;
import java.util.List;

/**
 * LLM conversation message.
 *
 * <p>Port of pi-ai Message = UserMessage | AssistantMessage | ToolResultMessage.</p>
 */
public sealed interface Message permits UserMessage, AssistantMessage, ToolResultMessage {

    long timestamp();

    default String role() {
        if (this instanceof UserMessage) {
            return "user";
        }
        if (this instanceof AssistantMessage) {
            return "assistant";
        }
        return "toolResult";
    }
}
