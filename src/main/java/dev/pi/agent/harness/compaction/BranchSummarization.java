package dev.pi.agent.harness.compaction;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.BranchSummaryMessage;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.agent.harness.Result;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.Session;
import dev.pi.agent.harness.session.SessionError;
import dev.pi.agent.harness.session.SessionTypes;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.Model;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.Usage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Port of harness compaction/branch-summarization.ts pure logic. */
public final class BranchSummarization {

    public static final String BRANCH_SUMMARY_PREAMBLE = """
            The user explored a different conversation branch before returning here.
            Summary of that exploration:

            """;

    public static final String BRANCH_SUMMARY_PROMPT = """
            Create a structured summary of this conversation branch for context when returning later.

            Use this EXACT format:

            ## Goal
            [What was the user trying to accomplish in this branch?]

            ## Constraints & Preferences
            - [Any constraints, preferences, or requirements mentioned]
            - [Or "(none)" if none were mentioned]

            ## Progress
            ### Done
            - [x] [Completed tasks/changes]

            ### In Progress
            - [ ] [Work that was started but not finished]

            ### Blocked
            - [Issues preventing progress, if any]

            ## Key Decisions
            - **[Decision]**: [Brief rationale]

            ## Next Steps
            1. [What should happen next to continue this work]

            Keep each section concise. Preserve exact file paths, function names, and error messages.""";

    private BranchSummarization() {
    }

    public record CollectEntriesResult(List<Entry> entries, String commonAncestorId) {
    }

    public record BranchPreparation(List<AgentMessage> messages,
            CompactionUtils.FileOperations fileOps, long totalTokens) {
    }

    public record BranchSummaryDetails(List<String> readFiles, List<String> modifiedFiles) {
    }

    public record BranchSummaryResult(String summary, Usage usage,
            List<String> readFiles, List<String> modifiedFiles) {
    }

    public static CollectEntriesResult collectEntriesForBranchSummary(Session<?> session,
            String oldLeafId, String targetId) {
        if (oldLeafId == null) {
            return new CollectEntriesResult(List.of(), null);
        }
        SessionTypes.EntryQuery query = new SessionTypes.EntryQuery(null, null,
                SessionTypes.EntryOrder.NEWEST_FIRST, null, null);
        Set<String> oldPath = new HashSet<>();
        for (Entry entry : session.findEntriesOnBranch(query, oldLeafId)) {
            oldPath.add(entry.id());
        }
        String commonAncestorId = null;
        for (Entry entry : session.findEntriesOnBranch(query, targetId)) {
            if (oldPath.contains(entry.id())) {
                commonAncestorId = entry.id();
                break;
            }
        }

        List<Entry> entries = new ArrayList<>();
        String current = oldLeafId;
        while (current != null && !current.equals(commonAncestorId)) {
            Entry entry = session.getEntry(current);
            if (entry == null) {
                throw new SessionError("invalid_entry", "Entry " + current + " not found");
            }
            entries.add(entry);
            current = entry.parentId();
        }
        java.util.Collections.reverse(entries);
        return new CollectEntriesResult(entries, commonAncestorId);
    }

    public static BranchPreparation prepareBranchEntries(List<Entry> entries, long tokenBudget) {
        List<AgentMessage> messages = new ArrayList<>();
        CompactionUtils.FileOperations fileOps = CompactionUtils.createFileOps();
        long totalTokens = 0;

        for (Entry entry : entries) {
            if (entry instanceof Entry.BranchSummaryEntry summary) {
                addDetails(fileOps, summary.details());
            }
        }

        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            AgentMessage message = getMessageFromEntry(entry);
            if (message == null) {
                continue;
            }
            CompactionUtils.extractFileOpsFromMessage(message, fileOps);
            long tokens = Compaction.estimateTokens(message);
            if (tokenBudget > 0 && totalTokens + tokens > tokenBudget) {
                if ((entry instanceof Entry.CompactionEntry || entry instanceof Entry.BranchSummaryEntry)
                        && totalTokens < tokenBudget * 0.9) {
                    messages.add(0, message);
                    totalTokens += tokens;
                }
                break;
            }
            messages.add(0, message);
            totalTokens += tokens;
        }
        return new BranchPreparation(messages, fileOps, totalTokens);
    }

    public static Result<BranchSummaryResult, BranchSummaryError> generateBranchSummary(List<Entry> entries,
            Model model, AbortSignal signal, String customInstructions, boolean replaceInstructions,
            long reserveTokens, StreamOptions.ThinkingLevel thinkingLevel) {
        long contextWindow = model.contextWindow() > 0 ? model.contextWindow() : 128_000;
        long tokenBudget = contextWindow - reserveTokens;
        BranchPreparation preparation = prepareBranchEntries(entries, tokenBudget);
        if (preparation.messages().isEmpty()) {
            return Result.ok(new BranchSummaryResult("No content to summarize", null, List.of(), List.of()));
        }

        String conversationText = CompactionUtils.serializeConversation(
                AgentMessage.convertToLlm(preparation.messages()));
        String instructions;
        if (replaceInstructions && customInstructions != null) {
            instructions = customInstructions;
        } else if (customInstructions != null) {
            instructions = BRANCH_SUMMARY_PROMPT + "\n\nAdditional focus: " + customInstructions;
        } else {
            instructions = BRANCH_SUMMARY_PROMPT;
        }
        String promptText = "<conversation>\n" + conversationText + "\n</conversation>\n\n" + instructions;

        AssistantMessage response = CompactionLlm.completeSimple(model, Compaction.SUMMARIZATION_SYSTEM_PROMPT,
                promptText, 2048, signal, thinkingLevel);
        if (response.stopReason == StopReason.ABORTED) {
            return Result.err(new BranchSummaryError("aborted",
                    response.errorMessage == null ? "Branch summary aborted" : response.errorMessage));
        }
        if (response.stopReason == StopReason.ERROR) {
            return Result.err(new BranchSummaryError("summarization_failed",
                    "Branch summary failed: "
                            + (response.errorMessage == null ? "Unknown error" : response.errorMessage)));
        }

        String summary = BRANCH_SUMMARY_PREAMBLE + response.text();
        CompactionUtils.FileLists lists = CompactionUtils.computeFileLists(preparation.fileOps());
        summary += CompactionUtils.formatFileOperations(lists.readFiles(), lists.modifiedFiles());
        return Result.ok(new BranchSummaryResult(summary == null || summary.isEmpty()
                ? "No summary generated" : summary, response.usage, lists.readFiles(), lists.modifiedFiles()));
    }

    private static AgentMessage getMessageFromEntry(Entry entry) {
        if (entry instanceof Entry.MessageEntry message) {
            AgentMessage agentMessage = message.message();
            if (agentMessage instanceof LlmMessage llm && "toolResult".equals(llm.message().role())) {
                return null;
            }
            return agentMessage;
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

    private static void addDetails(CompactionUtils.FileOperations fileOps, Object details) {
        if (!(details instanceof java.util.Map<?, ?> map)) {
            return;
        }
        addStrings(fileOps.read, map.get("readFiles"));
        addStrings(fileOps.edited, map.get("modifiedFiles"));
    }

    private static void addStrings(Set<String> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String string) {
                    target.add(string);
                }
            }
        }
    }
}
