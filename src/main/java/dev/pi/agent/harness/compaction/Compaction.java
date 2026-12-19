package dev.pi.agent.harness.compaction;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.BashExecutionMessage;
import dev.pi.agent.BranchSummaryMessage;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.CustomMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.ContentPart;
import dev.pi.ai.ImageContent;
import dev.pi.ai.StopReason;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.Usage;
import dev.pi.ai.UserMessage;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.SessionContexts;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Port of harness compaction/compaction.ts pure planning and estimation logic. */
public final class Compaction {

    private static final long ESTIMATED_IMAGE_CHARS = 4800;

    public static final String SUMMARIZATION_SYSTEM_PROMPT = """
            You are a context summarization assistant. Your task is to read a conversation between a user and an AI assistant, then produce a structured summary following the exact format specified.

            Do NOT continue the conversation. Do NOT respond to any questions in the conversation. ONLY output the structured summary.""";

    public static final String SUMMARIZATION_PROMPT = """
            The messages above are a conversation to summarize. Create a structured context checkpoint summary that another LLM will use to continue the work.

            Use this EXACT format:

            ## Goal
            [What is the user trying to accomplish? Can be multiple items if the session covers different tasks.]

            ## Constraints & Preferences
            - [Any constraints, preferences, or requirements mentioned by user]
            - [Or "(none)" if none were mentioned]

            ## Progress
            ### Done
            - [x] [Completed tasks/changes]

            ### In Progress
            - [ ] [Current work]

            ### Blocked
            - [Issues preventing progress, if any]

            ## Key Decisions
            - **[Decision]**: [Brief rationale]

            ## Next Steps
            1. [Ordered list of what should happen next]

            ## Critical Context
            - [Any data, examples, or references needed to continue]
            - [Or "(none)" if not applicable]

            Keep each section concise. Preserve exact file paths, function names, and error messages.""";

    public static final String UPDATE_SUMMARIZATION_PROMPT = """
            The messages above are NEW conversation messages to incorporate into the existing summary provided in <previous-summary> tags.

            Update the existing structured summary with new information. RULES:
            - PRESERVE all existing information from the previous summary
            - ADD new progress, decisions, and context from the new messages
            - UPDATE the Progress section: move items from "In Progress" to "Done" when completed
            - UPDATE "Next Steps" based on what was accomplished
            - PRESERVE exact file paths, function names, and error messages
            - If something is no longer relevant, you may remove it

            Use this EXACT format:

            ## Goal
            [Preserve existing goals, add new ones if the task expanded]

            ## Constraints & Preferences
            - [Preserve existing, add new ones discovered]

            ## Progress
            ### Done
            - [x] [Include previously done items AND newly completed items]

            ### In Progress
            - [ ] [Current work - update based on progress]

            ### Blocked
            - [Current blockers - remove if resolved]

            ## Key Decisions
            - **[Decision]**: [Brief rationale] (preserve all previous, add new)

            ## Next Steps
            1. [Update based on current state]

            ## Critical Context
            - [Preserve important context, add new if needed]

            Keep each section concise. Preserve exact file paths, function names, and error messages.""";

    private Compaction() {
    }

    public record CompactionSettings(boolean enabled, long reserveTokens, long keepRecentTokens) {
        public static CompactionSettings defaults() {
            return new CompactionSettings(true, 16_384, 20_000);
        }
    }

    public record BranchSummarySettings(long reserveTokens, boolean skipPrompt) {
        public static BranchSummarySettings defaults() {
            return new BranchSummarySettings(16_384, false);
        }
    }

    public record CompactionDetails(List<String> readFiles, List<String> modifiedFiles) {
    }

    public record ContextUsageEstimate(long tokens, long usageTokens, long trailingTokens,
            Integer lastUsageIndex) {
    }

    public record CutPointResult(int firstKeptEntryIndex, int turnStartIndex, boolean isSplitTurn) {
    }

    public record CompactionPreparation(
            List<AgentMessage> messagesToSummarize,
            List<AgentMessage> turnPrefixMessages,
            List<AgentMessage> retainedTail,
            boolean isSplitTurn,
            long tokensBefore,
            String previousSummary,
            CompactionUtils.FileOperations fileOps,
            CompactionSettings settings) {
    }

    private record UsageInfo(Usage usage, int index) {
    }

    public static long calculateContextTokens(Usage usage) {
        return usage.totalTokens != 0
                ? usage.totalTokens
                : usage.input + usage.output + usage.cacheRead + usage.cacheWrite;
    }

    public static Usage getLastAssistantUsage(List<Entry> entries) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            if (entry instanceof Entry.MessageEntry message) {
                Usage usage = getAssistantUsage(message.message());
                if (usage != null) {
                    return usage;
                }
            }
        }
        return null;
    }

    public static long estimateTokens(AgentMessage message) {
        long chars = switch (message) {
            case LlmMessage llm when llm.message() instanceof UserMessage user ->
                    estimateContentChars(user.content);
            case LlmMessage llm when llm.message() instanceof AssistantMessage assistant -> {
                long count = 0;
                for (ContentPart block : assistant.content) {
                    if (block instanceof TextContent text) {
                        count += text.text().length();
                    } else if (block instanceof ThinkingContent thinking) {
                        count += thinking.thinking().length();
                    } else if (block instanceof ToolCall toolCall) {
                        count += toolCall.name.length() + CompactionUtils.safeJsonStringify(toolCall.arguments).length();
                    }
                }
                yield count;
            }
            case LlmMessage llm when llm.message() instanceof ToolResultMessage tool ->
                    estimateContentChars(tool.content);
            case BashExecutionMessage bash -> (long) (bash.command().length()
                    + (bash.output() == null ? 0 : bash.output().length()));
            case CustomMessage custom -> estimateContentChars(custom.content());
            case BranchSummaryMessage branch -> branch.summary().length();
            case CompactionSummaryMessage compaction -> compaction.summary().length();
            default -> 0L;
        };
        return (chars + 3) / 4;
    }

    public static ContextUsageEstimate estimateContextTokens(List<AgentMessage> messages) {
        UsageInfo usageInfo = getLastAssistantUsageInfo(messages);
        if (usageInfo == null) {
            long estimated = 0;
            for (AgentMessage message : messages) {
                estimated += estimateTokens(message);
            }
            return new ContextUsageEstimate(estimated, 0, estimated, null);
        }

        long usageTokens = calculateContextTokens(usageInfo.usage());
        long trailingTokens = 0;
        for (int i = usageInfo.index() + 1; i < messages.size(); i++) {
            trailingTokens += estimateTokens(messages.get(i));
        }
        return new ContextUsageEstimate(usageTokens + trailingTokens, usageTokens, trailingTokens,
                usageInfo.index());
    }

    public static boolean shouldCompact(long contextTokens, long contextWindow, CompactionSettings settings) {
        if (!settings.enabled()) {
            return false;
        }
        return contextTokens > contextWindow - settings.reserveTokens();
    }

    public static int findTurnStartIndex(List<Entry> entries, int entryIndex, int startIndex) {
        for (int i = entryIndex; i >= startIndex; i--) {
            Entry entry = entries.get(i);
            if (entry instanceof Entry.BranchSummaryEntry) {
                return i;
            }
            if (entry instanceof Entry.MessageEntry message) {
                String role = agentRole(message.message());
                if ("user".equals(role) || "bashExecution".equals(role)) {
                    return i;
                }
            }
        }
        return -1;
    }

    public static CutPointResult findCutPoint(List<Entry> entries, int startIndex, int endIndex,
            long keepRecentTokens) {
        List<Integer> cutPoints = findValidCutPoints(entries, startIndex, endIndex);
        if (cutPoints.isEmpty()) {
            return new CutPointResult(startIndex, -1, false);
        }

        long accumulatedTokens = 0;
        int cutIndex = cutPoints.get(0);
        for (int i = endIndex - 1; i >= startIndex; i--) {
            Entry entry = entries.get(i);
            if (!(entry instanceof Entry.MessageEntry message)) {
                continue;
            }
            accumulatedTokens += estimateTokens(message.message());
            if (accumulatedTokens >= keepRecentTokens) {
                for (int c = 0; c < cutPoints.size(); c++) {
                    if (cutPoints.get(c) >= i) {
                        cutIndex = cutPoints.get(c);
                        break;
                    }
                }
                break;
            }
        }

        while (cutIndex > startIndex) {
            Entry previous = entries.get(cutIndex - 1);
            if (previous.type().equals("compaction") || previous.type().equals("message")) {
                break;
            }
            cutIndex--;
        }

        Entry cutEntry = entries.get(cutIndex);
        boolean isUserMessage = cutEntry instanceof Entry.MessageEntry message
                && "user".equals(agentRole(message.message()));
        int turnStartIndex = isUserMessage ? -1 : findTurnStartIndex(entries, cutIndex, startIndex);
        return new CutPointResult(cutIndex, turnStartIndex, !isUserMessage && turnStartIndex != -1);
    }

    public static CompactionPreparation prepareCompaction(List<Entry> pathEntries, CompactionSettings settings) {
        if (pathEntries.isEmpty() || "compaction".equals(pathEntries.get(pathEntries.size() - 1).type())) {
            return null;
        }

        int prevCompactionIndex = -1;
        for (int i = pathEntries.size() - 1; i >= 0; i--) {
            if ("compaction".equals(pathEntries.get(i).type())) {
                prevCompactionIndex = i;
                break;
            }
        }

        String previousSummary = null;
        List<Entry> compactableEntries = new ArrayList<>(pathEntries);
        if (prevCompactionIndex >= 0) {
            Entry.CompactionEntry prevCompaction = (Entry.CompactionEntry) pathEntries.get(prevCompactionIndex);
            previousSummary = prevCompaction.summary();
            List<Entry> virtual = new ArrayList<>();
            for (int index = 0; index < prevCompaction.retainedTail().size(); index++) {
                AgentMessage message = prevCompaction.retainedTail().get(index);
                String id = prevCompaction.id() + ":retained:" + index;
                String parentId = index == 0 ? prevCompaction.id() : prevCompaction.id() + ":retained:" + (index - 1);
                virtual.add(new Entry.MessageEntry(id, prevCompaction.seq(), parentId, message.timestamp(),
                        message, false));
            }
            compactableEntries = new ArrayList<>();
            compactableEntries.addAll(virtual);
            compactableEntries.addAll(pathEntries.subList(prevCompactionIndex + 1, pathEntries.size()));
        }
        int boundaryEnd = compactableEntries.size();

        long tokensBefore = estimateContextTokens(
                SessionContexts.buildSessionContext(pathEntries, null).messages()).tokens();

        CutPointResult cutPoint = findCutPoint(compactableEntries, 0, boundaryEnd, settings.keepRecentTokens());
        int historyEnd = cutPoint.isSplitTurn() ? cutPoint.turnStartIndex() : cutPoint.firstKeptEntryIndex();

        List<AgentMessage> messagesToSummarize = new ArrayList<>();
        for (int i = 0; i < historyEnd; i++) {
            AgentMessage message = getMessageFromEntryForCompaction(compactableEntries.get(i));
            if (message != null) {
                messagesToSummarize.add(message);
            }
        }

        List<AgentMessage> turnPrefixMessages = new ArrayList<>();
        if (cutPoint.isSplitTurn()) {
            for (int i = cutPoint.turnStartIndex(); i < cutPoint.firstKeptEntryIndex(); i++) {
                AgentMessage message = getMessageFromEntryForCompaction(compactableEntries.get(i));
                if (message != null) {
                    turnPrefixMessages.add(message);
                }
            }
        }

        List<AgentMessage> retainedTail = new ArrayList<>();
        for (int i = cutPoint.firstKeptEntryIndex(); i < boundaryEnd; i++) {
            AgentMessage message = getMessageFromEntryForCompaction(compactableEntries.get(i));
            if (message != null) {
                retainedTail.add(message);
            }
        }

        CompactionUtils.FileOperations fileOps = extractFileOperations(messagesToSummarize, pathEntries,
                prevCompactionIndex);
        if (cutPoint.isSplitTurn()) {
            for (AgentMessage message : turnPrefixMessages) {
                CompactionUtils.extractFileOpsFromMessage(message, fileOps);
            }
        }

        return new CompactionPreparation(messagesToSummarize, turnPrefixMessages, retainedTail,
                cutPoint.isSplitTurn(), tokensBefore, previousSummary, fileOps, settings);
    }

    private static Usage getAssistantUsage(AgentMessage message) {
        if (!(message instanceof LlmMessage llm) || !(llm.message() instanceof AssistantMessage assistant)) {
            return null;
        }
        if (assistant.stopReason != StopReason.ABORTED && assistant.stopReason != StopReason.ERROR
                && assistant.usage != null && calculateContextTokens(assistant.usage) > 0) {
            return assistant.usage;
        }
        return null;
    }

    private static UsageInfo getLastAssistantUsageInfo(List<AgentMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Usage usage = getAssistantUsage(messages.get(i));
            if (usage != null) {
                return new UsageInfo(usage, i);
            }
        }
        return null;
    }

    private static List<Integer> findValidCutPoints(List<Entry> entries, int startIndex, int endIndex) {
        List<Integer> cutPoints = new ArrayList<>();
        for (int i = startIndex; i < endIndex; i++) {
            Entry entry = entries.get(i);
            if (entry instanceof Entry.BranchSummaryEntry) {
                cutPoints.add(i);
                continue;
            }
            if (entry instanceof Entry.MessageEntry message) {
                String role = agentRole(message.message());
                if (!"toolResult".equals(role)) {
                    cutPoints.add(i);
                }
            }
        }
        return cutPoints;
    }

    private static AgentMessage getMessageFromEntry(Entry entry) {
        if (entry instanceof Entry.MessageEntry message) {
            return message.message();
        }
        if (entry instanceof Entry.BranchSummaryEntry summary) {
            return new BranchSummaryMessage(summary.summary(), summary.fromId(), summary.timestamp());
        }
        if (entry instanceof Entry.CompactionEntry compaction) {
            return new CompactionSummaryMessage(compaction.summary(), compaction.tokensBefore(),
                    compaction.timestamp());
        }
        return null;
    }

    private static AgentMessage getMessageFromEntryForCompaction(Entry entry) {
        if (entry instanceof Entry.CompactionEntry) {
            return null;
        }
        return getMessageFromEntry(entry);
    }

    private static CompactionUtils.FileOperations extractFileOperations(List<AgentMessage> messages,
            List<Entry> entries, int prevCompactionIndex) {
        CompactionUtils.FileOperations fileOps = CompactionUtils.createFileOps();
        if (prevCompactionIndex >= 0) {
            Entry.CompactionEntry prevCompaction = (Entry.CompactionEntry) entries.get(prevCompactionIndex);
            addDetails(fileOps, prevCompaction.details());
        }
        for (AgentMessage message : messages) {
            CompactionUtils.extractFileOpsFromMessage(message, fileOps);
        }
        return fileOps;
    }

    private static void addDetails(CompactionUtils.FileOperations fileOps, Object details) {
        if (!(details instanceof Map<?, ?> map)) {
            return;
        }
        addStrings(fileOps.read, map.get("readFiles"));
        addStrings(fileOps.edited, map.get("modifiedFiles"));
    }

    private static void addStrings(java.util.Set<String> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String string) {
                    target.add(string);
                }
            }
        }
    }

    private static String agentRole(AgentMessage message) {
        if (message instanceof LlmMessage llm) {
            return llm.message().role();
        }
        if (message instanceof BashExecutionMessage) {
            return "bashExecution";
        }
        if (message instanceof CustomMessage) {
            return "custom";
        }
        if (message instanceof BranchSummaryMessage) {
            return "branchSummary";
        }
        if (message instanceof CompactionSummaryMessage) {
            return "compactionSummary";
        }
        return "unknown";
    }

    private static long estimateContentChars(Object content) {
        if (content instanceof String string) {
            return string.length();
        }
        if (content instanceof List<?> blocks) {
            long chars = 0;
            for (Object block : blocks) {
                if (block instanceof TextContent text) {
                    chars += text.text().length();
                } else if (block instanceof ImageContent) {
                    chars += ESTIMATED_IMAGE_CHARS;
                }
            }
            return chars;
        }
        return 0;
    }
}
