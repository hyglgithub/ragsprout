package dev.pi.agent.harness.compaction;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.ContentPart;
import dev.pi.ai.ImageContent;
import dev.pi.ai.Message;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.UserMessage;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Port of harness compaction utils.ts. */
public final class CompactionUtils {

    private static final int TOOL_RESULT_MAX_CHARS = 2000;

    private CompactionUtils() {
    }

    public static final class FileOperations {
        public final Set<String> read = new LinkedHashSet<>();
        public final Set<String> written = new LinkedHashSet<>();
        public final Set<String> edited = new LinkedHashSet<>();
    }

    public record FileLists(List<String> readFiles, List<String> modifiedFiles) {
    }

    public static FileOperations createFileOps() {
        return new FileOperations();
    }

    public static void extractFileOpsFromMessage(AgentMessage message, FileOperations fileOps) {
        if (!(message instanceof LlmMessage llm) || !(llm.message() instanceof AssistantMessage assistant)) {
            return;
        }
        for (ContentPart block : assistant.content) {
            if (!(block instanceof ToolCall toolCall)) {
                continue;
            }
            Object pathValue = toolCall.arguments == null ? null : toolCall.arguments.get("path");
            if (!(pathValue instanceof String path) || path.isEmpty()) {
                continue;
            }
            switch (toolCall.name) {
                case "read" -> fileOps.read.add(path);
                case "write" -> fileOps.written.add(path);
                case "edit" -> fileOps.edited.add(path);
                default -> {
                }
            }
        }
    }

    public static FileLists computeFileLists(FileOperations fileOps) {
        Set<String> modified = new LinkedHashSet<>(fileOps.edited);
        modified.addAll(fileOps.written);
        List<String> readFiles = new ArrayList<>();
        for (String file : fileOps.read) {
            if (!modified.contains(file)) {
                readFiles.add(file);
            }
        }
        readFiles.sort(String::compareTo);
        List<String> modifiedFiles = new ArrayList<>(modified);
        modifiedFiles.sort(String::compareTo);
        return new FileLists(readFiles, modifiedFiles);
    }

    public static String formatFileOperations(List<String> readFiles, List<String> modifiedFiles) {
        List<String> sections = new ArrayList<>();
        if (!readFiles.isEmpty()) {
            sections.add("<read-files>\n" + String.join("\n", readFiles) + "\n</read-files>");
        }
        if (!modifiedFiles.isEmpty()) {
            sections.add("<modified-files>\n" + String.join("\n", modifiedFiles) + "\n</modified-files>");
        }
        if (sections.isEmpty()) {
            return "";
        }
        return "\n\n" + String.join("\n\n", sections);
    }

    public static String serializeConversation(List<Message> messages) {
        List<String> parts = new ArrayList<>();
        for (Message message : messages) {
            switch (message) {
                case UserMessage user -> {
                    String content = user.text();
                    if (!content.isEmpty()) {
                        parts.add("[User]: " + content);
                    }
                }
                case AssistantMessage assistant -> {
                    List<String> thinkingParts = new ArrayList<>();
                    List<String> toolCalls = new ArrayList<>();
                    boolean hasText = false;
                    StringBuilder text = new StringBuilder();
                    for (ContentPart block : assistant.content) {
                        if (block instanceof ThinkingContent thinking) {
                            thinkingParts.add(thinking.thinking());
                        } else if (block instanceof ToolCall toolCall) {
                            List<String> args = new ArrayList<>();
                            for (Map.Entry<String, Object> entry : toolCall.arguments.entrySet()) {
                                args.add(entry.getKey() + "=" + safeJsonStringify(entry.getValue()));
                            }
                            toolCalls.add(toolCall.name + "(" + String.join(", ", args) + ")");
                        } else if (block instanceof TextContent textContent) {
                            hasText = true;
                            text.append(textContent.text());
                        }
                    }
                    if (!thinkingParts.isEmpty()) {
                        parts.add("[Assistant thinking]: " + String.join("\n", thinkingParts));
                    }
                    if (hasText) {
                        parts.add("[Assistant]: " + text);
                    }
                    if (!toolCalls.isEmpty()) {
                        parts.add("[Assistant tool calls]: " + String.join("; ", toolCalls));
                    }
                }
                case ToolResultMessage tool -> {
                    String content = tool.text();
                    if (!content.isEmpty()) {
                        parts.add("[Tool result]: " + truncateForSummary(content, TOOL_RESULT_MAX_CHARS));
                    }
                }
                default -> {
                }
            }
        }
        return String.join("\n\n", parts);
    }

    public static String safeJsonStringify(Object value) {
        try {
            return value == null ? "undefined" : Json.write(value);
        } catch (RuntimeException e) {
            return "[unserializable]";
        }
    }

    private static String truncateForSummary(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int truncatedChars = text.length() - maxChars;
        return text.substring(0, maxChars) + "\n\n[... " + truncatedChars + " more characters truncated]";
    }
}
