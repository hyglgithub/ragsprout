package dev.pi.ai.util;

import dev.pi.ai.AssistantMessage;
import dev.pi.ai.ContentPart;
import dev.pi.ai.Context;
import dev.pi.ai.Message;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.Usage;
import dev.pi.ai.UserMessage;

/**
 * Token estimation (port of pi-ai utils/estimate.ts core).
 *
 * <p>Character-based heuristic (4 chars/token) used before the first real
 * usage block arrives and for trailing messages after it.</p>
 */
public final class Tokens {

    private static final int CHARS_PER_TOKEN = 4;
    private static final int ESTIMATED_IMAGE_CHARS = 4800;

    private Tokens() {
    }

    /** Estimated total context tokens, anchored at the latest applicable usage block. */
    public static long estimateContextTokens(Context context) {
        long tokens = 0;
        int lastUsageIndex = -1;
        Usage lastUsage = null;
        long latestPrefixTimestamp = Long.MIN_VALUE;

        for (int i = 0; i < context.messages().size(); i++) {
            Message message = context.messages().get(i);
            if (message instanceof AssistantMessage assistant
                    && assistant.timestamp() >= latestPrefixTimestamp
                    && assistant.stopReason != dev.pi.ai.StopReason.ABORTED
                    && assistant.stopReason != dev.pi.ai.StopReason.ERROR
                    && contextTokens(assistant.usage) > 0) {
                lastUsage = assistant.usage;
                lastUsageIndex = i;
            }
            latestPrefixTimestamp = Math.max(latestPrefixTimestamp, message.timestamp());
        }

        if (lastUsage != null) {
            tokens = contextTokens(lastUsage);
            for (int i = lastUsageIndex + 1; i < context.messages().size(); i++) {
                tokens += estimateMessageTokens(context.messages().get(i));
            }
            return tokens;
        }

        for (Message message : context.messages()) {
            tokens += estimateMessageTokens(message);
        }
        if (context.systemPrompt() != null) {
            tokens += estimateTextTokens(context.systemPrompt());
        }
        tokens += estimateToolsTokens(context.tools());
        return tokens;
    }

    public static long contextTokens(Usage usage) {
        long total = usage.totalTokens;
        return total != 0 ? total : usage.input + usage.output + usage.cacheRead + usage.cacheWrite;
    }

    public static long estimateTextTokens(String text) {
        return (long) Math.ceil(text.length() / (double) CHARS_PER_TOKEN);
    }

    public static long estimateMessageTokens(Message message) {
        long chars = 0;
        if (message instanceof UserMessage user) {
            chars = contentChars(user.content);
        } else if (message instanceof ToolResultMessage toolResult) {
            chars = contentChars(toolResult.content);
        } else if (message instanceof AssistantMessage assistant) {
            for (ContentPart part : assistant.content) {
                if (part instanceof TextContent text) {
                    chars += text.text().length();
                } else if (part instanceof ThinkingContent thinking) {
                    chars += thinking.thinking().length();
                } else if (part instanceof dev.pi.ai.ToolCall toolCall) {
                    chars += toolCall.name.length() + Json.write(toolCall.arguments).length();
                }
            }
            return (long) Math.ceil(chars / (double) CHARS_PER_TOKEN);
        }
        return (long) Math.ceil(chars / (double) CHARS_PER_TOKEN);
    }

    public static long estimateToolsTokens(java.util.List<Tool> tools) {
        if (tools == null || tools.isEmpty()) {
            return 0;
        }
        return estimateTextTokens(Json.write(tools.stream()
                .map(tool -> java.util.Map.of("name", tool.name(), "description", tool.description(),
                        "parameters", tool.parameters()))
                .toList()));
    }

    private static long contentChars(java.util.List<ContentPart> content) {
        long chars = 0;
        for (ContentPart part : content) {
            chars += part instanceof TextContent text ? text.text().length() : ESTIMATED_IMAGE_CHARS;
        }
        return chars;
    }
}
