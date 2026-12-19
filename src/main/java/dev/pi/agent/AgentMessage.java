package dev.pi.agent;

import dev.pi.ai.ImageContent;
import dev.pi.ai.Message;
import dev.pi.ai.TextContent;
import dev.pi.ai.ToolResultMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * Agent transcript message (port of pi-agent AgentMessage).
 *
 * <p>{@code AgentMessage = Message | BashExecutionMessage | CustomMessage |
 * BranchSummaryMessage | CompactionSummaryMessage}. The TS original models the
 * custom roles via declaration merging; this port uses a sealed union with
 * {@link LlmMessage} carrying the three LLM roles. Use {@link #convertToLlm}
 * at the provider boundary (port of harness messages.ts).</p>
 */
public sealed interface AgentMessage permits LlmMessage, BashExecutionMessage, CustomMessage,
        BranchSummaryMessage, CompactionSummaryMessage {

    long timestamp();

    static AgentMessage user(String text) {
        return new LlmMessage(dev.pi.ai.UserMessage.of(text));
    }

    static AgentMessage llm(Message message) {
        return new LlmMessage(message);
    }

    static AgentMessage toolResult(ToolResultMessage result) {
        return new LlmMessage(result);
    }

    // ---------------------------------------------------- provider boundary

    String COMPACTION_SUMMARY_PREFIX = """
            The conversation history before this point was compacted into the following summary:

            <summary>
            """;

    String COMPACTION_SUMMARY_SUFFIX = "\n</summary>";

    String BRANCH_SUMMARY_PREFIX = """
            The following is a summary of a branch that this conversation came back from:

            <summary>
            """;

    String BRANCH_SUMMARY_SUFFIX = "</summary>";

    /**
     * Converts agent messages to LLM-compatible messages, dropping UI-only
     * entries (port of harness messages.ts convertToLlm).
     */
    static List<Message> convertToLlm(List<AgentMessage> messages) {
        List<Message> converted = new ArrayList<>();
        for (AgentMessage agentMessage : messages) {
            switch (agentMessage) {
                case LlmMessage llm -> converted.add(llm.message());
                case BashExecutionMessage bash -> {
                    if (!bash.excludeFromContext()) {
                        converted.add(dev.pi.ai.UserMessage.of(bash.toText()));
                    }
                }
                case CustomMessage custom -> {
                    if (custom.content() instanceof String text) {
                        converted.add(dev.pi.ai.UserMessage.of(text));
                    } else if (custom.content() instanceof List<?> parts) {
                        List<dev.pi.ai.ContentPart> content = new ArrayList<>();
                        for (Object part : parts) {
                            if (part instanceof TextContent textPart) {
                                content.add(textPart);
                            } else if (part instanceof ImageContent image) {
                                content.add(image);
                            }
                        }
                        converted.add(dev.pi.ai.UserMessage.of(content));
                    }
                }
                case BranchSummaryMessage branch -> converted.add(dev.pi.ai.UserMessage.of(
                        BRANCH_SUMMARY_PREFIX + branch.summary() + BRANCH_SUMMARY_SUFFIX));
                case CompactionSummaryMessage compaction -> converted.add(dev.pi.ai.UserMessage.of(
                        COMPACTION_SUMMARY_PREFIX + compaction.summary() + COMPACTION_SUMMARY_SUFFIX));
            }
        }
        return converted;
    }
}
