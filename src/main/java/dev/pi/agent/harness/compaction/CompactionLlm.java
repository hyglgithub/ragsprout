package dev.pi.agent.harness.compaction;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.harness.Result;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.Models;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.Usage;
import dev.pi.ai.UserMessage;

import java.util.List;
import java.util.Map;

/** Synchronous LLM generation for compaction summaries (port of compaction.ts async call layer). */
public final class CompactionLlm {

    private CompactionLlm() {
    }

    public record SummaryText(String text, Usage usage) {
    }

    public record CompactResult(String summary, long tokensBefore, Usage usage,
            List<AgentMessage> retainedTail, Compaction.CompactionDetails details) {
    }

    public static Result<SummaryText, CompactionError> generateSummaryWithUsage(
            List<AgentMessage> currentMessages, Model model, long reserveTokens, AbortSignal signal,
            String customInstructions, String previousSummary, StreamOptions.ThinkingLevel thinkingLevel) {
        return generateSummaryWithUsage(currentMessages, model, reserveTokens, signal, customInstructions,
                previousSummary, thinkingLevel, null, Map.of());
    }

    public static Result<SummaryText, CompactionError> generateSummaryWithUsage(
            List<AgentMessage> currentMessages, Model model, long reserveTokens, AbortSignal signal,
            String customInstructions, String previousSummary, StreamOptions.ThinkingLevel thinkingLevel,
            String apiKey, Map<String, String> headers) {
        long maxTokens = Math.min((long) Math.floor(0.8 * reserveTokens),
                model.maxTokens() > 0 ? model.maxTokens() : Long.MAX_VALUE);
        String basePrompt = previousSummary == null
                ? Compaction.SUMMARIZATION_PROMPT
                : Compaction.UPDATE_SUMMARIZATION_PROMPT;
        if (customInstructions != null) {
            basePrompt = basePrompt + "\n\nAdditional focus: " + customInstructions;
        }

        String conversationText = CompactionUtils.serializeConversation(AgentMessage.convertToLlm(currentMessages));
        StringBuilder promptText = new StringBuilder("<conversation>\n")
                .append(conversationText).append("\n</conversation>\n\n");
        if (previousSummary != null) {
            promptText.append("<previous-summary>\n").append(previousSummary)
                    .append("\n</previous-summary>\n\n");
        }
        promptText.append(basePrompt);

        AssistantMessage response = completeSimple(model, Compaction.SUMMARIZATION_SYSTEM_PROMPT,
                promptText.toString(), maxTokens, signal, thinkingLevel, apiKey, headers);
        if (response.stopReason == StopReason.ABORTED) {
            return Result.err(new CompactionError("aborted",
                    response.errorMessage == null ? "Summarization aborted" : response.errorMessage));
        }
        if (response.stopReason == StopReason.ERROR) {
            return Result.err(new CompactionError("summarization_failed",
                    "Summarization failed: " + (response.errorMessage == null ? "Unknown error" : response.errorMessage)));
        }
        return Result.ok(new SummaryText(response.text(), response.usage));
    }

    public static Result<CompactResult, CompactionError> compact(Compaction.CompactionPreparation preparation,
            Model model, String customInstructions, AbortSignal signal, StreamOptions.ThinkingLevel thinkingLevel) {
        String summary;
        Usage summaryUsage;

        if (preparation.isSplitTurn() && !preparation.turnPrefixMessages().isEmpty()) {
            String historyText = "No prior history.";
            Usage historyUsage = null;
            if (!preparation.messagesToSummarize().isEmpty()) {
                Result<SummaryText, CompactionError> historyResult = generateSummaryWithUsage(
                        preparation.messagesToSummarize(), model, preparation.settings().reserveTokens(), signal,
                        customInstructions, preparation.previousSummary(), thinkingLevel);
                if (historyResult instanceof Result.Err<SummaryText, CompactionError> error) {
                    return Result.err(error.error());
                }
                historyText = ((Result.Ok<SummaryText, CompactionError>) historyResult).value().text();
                historyUsage = ((Result.Ok<SummaryText, CompactionError>) historyResult).value().usage();
            }

            Result<SummaryText, CompactionError> turnPrefixResult = generateTurnPrefixSummary(
                    preparation.turnPrefixMessages(), model, preparation.settings().reserveTokens(), signal,
                    thinkingLevel);
            if (turnPrefixResult instanceof Result.Err<SummaryText, CompactionError> error) {
                return Result.err(error.error());
            }
            SummaryText turnPrefix = ((Result.Ok<SummaryText, CompactionError>) turnPrefixResult).value();
            summary = historyText + "\n\n---\n\n**Turn Context (split turn):**\n\n" + turnPrefix.text();
            summaryUsage = historyUsage == null ? turnPrefix.usage() : combineUsage(historyUsage, turnPrefix.usage());
        } else {
            Result<SummaryText, CompactionError> summaryResult = generateSummaryWithUsage(
                    preparation.messagesToSummarize(), model, preparation.settings().reserveTokens(), signal,
                    customInstructions, preparation.previousSummary(), thinkingLevel);
            if (summaryResult instanceof Result.Err<SummaryText, CompactionError> error) {
                return Result.err(error.error());
            }
            SummaryText text = ((Result.Ok<SummaryText, CompactionError>) summaryResult).value();
            summary = text.text();
            summaryUsage = text.usage();
        }

        CompactionUtils.FileLists lists = CompactionUtils.computeFileLists(preparation.fileOps());
        summary += CompactionUtils.formatFileOperations(lists.readFiles(), lists.modifiedFiles());
        return Result.ok(new CompactResult(summary, preparation.tokensBefore(), summaryUsage,
                preparation.retainedTail(), new Compaction.CompactionDetails(lists.readFiles(), lists.modifiedFiles())));
    }

    private static Result<SummaryText, CompactionError> generateTurnPrefixSummary(List<AgentMessage> messages,
            Model model, long reserveTokens, AbortSignal signal, StreamOptions.ThinkingLevel thinkingLevel) {
        long maxTokens = Math.min((long) Math.floor(0.5 * reserveTokens),
                model.maxTokens() > 0 ? model.maxTokens() : Long.MAX_VALUE);
        String conversationText = CompactionUtils.serializeConversation(AgentMessage.convertToLlm(messages));
        String promptText = "<conversation>\n" + conversationText + "\n</conversation>\n\n"
                + """
                This is the PREFIX of a turn that was too large to keep. The SUFFIX (recent work) is retained.

                Summarize the prefix to provide context for the retained suffix:

                ## Original Request
                [What did the user ask for in this turn?]

                ## Early Progress
                - [Key decisions and work done in the prefix]

                ## Context for Suffix
                - [Information needed to understand the retained recent work]

                Be concise. Focus on what's needed to understand the kept suffix.""";

        AssistantMessage response = completeSimple(model, Compaction.SUMMARIZATION_SYSTEM_PROMPT, promptText,
                maxTokens, signal, thinkingLevel);
        if (response.stopReason == StopReason.ABORTED) {
            return Result.err(new CompactionError("aborted",
                    response.errorMessage == null ? "Turn prefix summarization aborted" : response.errorMessage));
        }
        if (response.stopReason == StopReason.ERROR) {
            return Result.err(new CompactionError("summarization_failed",
                    "Turn prefix summarization failed: "
                            + (response.errorMessage == null ? "Unknown error" : response.errorMessage)));
        }
        return Result.ok(new SummaryText(response.text(), response.usage));
    }

    static AssistantMessage completeSimple(Model model, String systemPrompt, String userPrompt,
            long maxTokens, AbortSignal signal, StreamOptions.ThinkingLevel thinkingLevel) {
        return completeSimple(model, systemPrompt, userPrompt, maxTokens, signal, thinkingLevel, null, Map.of());
    }

    static AssistantMessage completeSimple(Model model, String systemPrompt, String userPrompt,
            long maxTokens, AbortSignal signal, StreamOptions.ThinkingLevel thinkingLevel,
            String apiKey, Map<String, String> headers) {
        UserMessage user = UserMessage.of(userPrompt);
        Context context = new Context(systemPrompt, List.of(user), List.of());
        StreamOptions options = new StreamOptions()
                .maxTokens(maxTokens)
                .signal(signal)
                .apiKey(apiKey)
                .headers(headers == null ? Map.of() : headers)
                .cacheRetention(StreamOptions.CacheRetention.NONE);
        if (model.reasoning() && thinkingLevel != null && thinkingLevel != StreamOptions.ThinkingLevel.OFF) {
            options.reasoning(thinkingLevel);
        }
        AssistantMessageEventStream stream = Models.streamSimple(model, context, options);
        for (AssistantMessageEvent event : stream) {
            if (event instanceof AssistantMessageEvent.Done done) {
                return done.message();
            }
            if (event instanceof AssistantMessageEvent.ErrorEvent error) {
                return error.error();
            }
        }
        return stream.result().join();
    }

    private static Usage combineUsage(Usage first, Usage second) {
        Usage combined = new Usage();
        combined.input = first.input + second.input;
        combined.output = first.output + second.output;
        combined.cacheRead = first.cacheRead + second.cacheRead;
        combined.cacheWrite = first.cacheWrite + second.cacheWrite;
        combined.cacheWrite1h = addNullable(first.cacheWrite1h, second.cacheWrite1h);
        combined.reasoning = addNullable(first.reasoning, second.reasoning);
        combined.totalTokens = first.totalTokens + second.totalTokens;
        combined.cost.input = first.cost.input + second.cost.input;
        combined.cost.output = first.cost.output + second.cost.output;
        combined.cost.cacheRead = first.cost.cacheRead + second.cost.cacheRead;
        combined.cost.cacheWrite = first.cost.cacheWrite + second.cost.cacheWrite;
        combined.cost.total = first.cost.total + second.cost.total;
        return combined;
    }

    private static Long addNullable(Long left, Long right) {
        if (left == null && right == null) {
            return null;
        }
        return (left == null ? 0 : left) + (right == null ? 0 : right);
    }
}
