package dev.pi.agent.harness.session;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.BranchSummaryMessage;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.ai.AssistantMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Projection from durable session entries to the LLM-facing context
 * (port of session/context.ts).
 */
public final class SessionContexts {

    private SessionContexts() {
    }

    public record ModelRef(String provider, String modelId) {
    }

    public record SessionContext(List<AgentMessage> messages, String thinkingLevel,
            ModelRef model, List<String> activeToolNames) {
    }

    @FunctionalInterface
    public interface ContextEntryTransform {
        List<Entry> transform(List<Entry> entries);
    }

    @FunctionalInterface
    public interface CustomEntryContextMessageProjector {
        List<AgentMessage> project(Entry.CustomEntry entry, int index, List<Entry> entries);
    }

    public record SessionContextBuildOptions(List<ContextEntryTransform> entryTransforms,
            Map<String, CustomEntryContextMessageProjector> entryProjectors) {
        public SessionContextBuildOptions() {
            this(List.of(), Map.of());
        }
    }

    public static SessionContext buildSessionContext(List<Entry> pathEntries,
            SessionContextBuildOptions options) {
        SessionContextBuildOptions effective = options == null ? new SessionContextBuildOptions() : options;
        State state = deriveSessionContextState(pathEntries);
        List<Entry> contextEntries = buildContextEntries(pathEntries, effective);
        List<AgentMessage> messages = new ArrayList<>();
        for (int index = 0; index < contextEntries.size(); index++) {
            messages.addAll(sessionEntryToContextMessages(contextEntries.get(index), index, contextEntries, effective));
        }
        return new SessionContext(messages, state.thinkingLevel(), state.model(), state.activeToolNames());
    }

    public static List<Entry> buildContextEntries(List<Entry> pathEntries, SessionContextBuildOptions options) {
        List<Entry> entries = defaultContextEntryTransform(pathEntries);
        for (ContextEntryTransform transform : options.entryTransforms()) {
            entries = transform.transform(entries);
        }
        return entries;
    }

    public static List<Entry> defaultContextEntryTransform(List<Entry> pathEntries) {
        Entry.CompactionEntry compaction = null;
        int compactionIndex = -1;
        for (int index = pathEntries.size() - 1; index >= 0; index--) {
            Entry entry = pathEntries.get(index);
            if (entry instanceof Entry.CompactionEntry compactionEntry) {
                compaction = compactionEntry;
                compactionIndex = index;
                break;
            }
        }
        if (compaction == null) {
            return new ArrayList<>(pathEntries);
        }
        List<Entry> result = new ArrayList<>();
        result.add(compaction);
        result.addAll(pathEntries.subList(compactionIndex + 1, pathEntries.size()));
        return result;
    }

    public static List<AgentMessage> sessionEntryToContextMessages(Entry entry, int index,
            List<Entry> entries, SessionContextBuildOptions options) {
        if (entry instanceof Entry.MessageEntry message) {
            if (message.message() instanceof LlmMessage llm
                    && llm.message() instanceof AssistantMessage assistant
                    && assistant.stopReason == dev.pi.ai.StopReason.DEFERRED) {
                return List.of();
            }
            return List.of(message.message());
        }
        if (entry instanceof Entry.CompactionEntry compaction) {
            List<AgentMessage> result = new ArrayList<>();
            result.add(new CompactionSummaryMessage(compaction.summary(), compaction.tokensBefore(), compaction.timestamp()));
            result.addAll(compaction.retainedTail());
            return result;
        }
        if (entry instanceof Entry.BranchSummaryEntry summary && summary.summary() != null
                && !summary.summary().isEmpty()) {
            return List.of(new BranchSummaryMessage(summary.summary(), summary.fromId(), summary.timestamp()));
        }
        if (entry instanceof Entry.CustomEntry custom) {
            CustomEntryContextMessageProjector projector = options.entryProjectors().get(custom.customType());
            return projector == null ? List.of() : projector.project(custom, index, entries);
        }
        return List.of();
    }

    private static State deriveSessionContextState(List<Entry> pathEntries) {
        String thinkingLevel = "off";
        ModelRef model = null;
        List<String> activeToolNames = null;
        for (Entry entry : pathEntries) {
            if (entry instanceof Entry.ThinkingLevelEntry thinking) {
                thinkingLevel = thinking.thinkingLevel();
            } else if (entry instanceof Entry.ModelChangeEntry modelChange) {
                model = new ModelRef(modelChange.provider(), modelChange.modelId());
            } else if (entry instanceof Entry.MessageEntry message
                    && message.message() instanceof LlmMessage llm
                    && llm.message() instanceof AssistantMessage assistant) {
                model = new ModelRef(assistant.provider, assistant.model);
            } else if (entry instanceof Entry.ActiveToolsEntry tools) {
                activeToolNames = new ArrayList<>(tools.activeToolNames());
            }
        }
        return new State(thinkingLevel, model, activeToolNames);
    }

    private record State(String thinkingLevel, ModelRef model, List<String> activeToolNames) {
    }
}
