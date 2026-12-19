package dev.pi.agent.harness;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.LaneRecord;
import dev.pi.agent.harness.session.SessionTypes;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.DeferredHandle;
import dev.pi.ai.StopReason;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure reducer from a bounded lane recovery slice to orchestration state
 * (port of harness/reducer.ts).
 */
public final class LaneReducer {

    private LaneReducer() {
    }

    public enum CorruptionReason {
        MULTIPLE_OPEN_OPERATIONS,
        UNKNOWN_OPERATION,
        RECORD_AFTER_FINISH,
        NON_CONSECUTIVE_ATTEMPT,
        INVALID_COMPACTION_REASON,
        QUEUE_AFTER_ABORT,
        INVALID_QUEUE_CANCELLATION,
        INCONSISTENT_STEP,
        TOOL_CALL_MISMATCH,
        DUPLICATE_TOOL_INVOCATION,
        PROVISIONED_ENTRY_MISMATCH,
        INVALID_DEFERRED_HANDLE
    }

    public static final class RecordLogCorruption extends RuntimeException {
        private final CorruptionReason reason;

        public RecordLogCorruption(CorruptionReason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public CorruptionReason reason() {
            return reason;
        }
    }

    public record RecordLogSlice(String lane, List<LaneRecord.OperationStarted> openOperations,
            List<LaneRecord> records, List<Entry> entries) {
    }

    public record EffectiveLaneConfiguration(String provider, String modelId,
            String thinkingLevel, List<String> activeToolNames) {
    }

    public record TerminalFailureState(String entryId, String source, AssistantMessage message) {
    }

    public record ToolCallState(int toolIndex, dev.pi.ai.ToolCall toolCall,
            LaneRecord.ToolStarted started, boolean resultExists, boolean terminate) {
    }

    public record ToolBatchState(String assistantEntryId, List<ToolCallState> calls,
            boolean truncated, boolean unresolved) {
    }

    public record StepState(String kind, int attempts, String resultEntryId,
            LaneRecord.CompactionReason compactionReason) {
    }

    public record OperationState(String id, LaneRecord.OperationKind kind,
            LaneRecord.OperationIntent intent, boolean aborting, StepState step,
            ToolBatchState toolBatch, List<Entry> missingInitialMessages,
            List<Entry> pendingSteer, List<Entry> pendingFollowUp,
            List<Entry> pendingWrites, DeferredHandle deferred,
            boolean overflowRecoveryUsed, NewestOwn newestOwn,
            boolean resultTarget, boolean summaryTarget) {
    }

    public record NewestOwn(String entryId, String type, String role, StopReason stopReason) {
    }

    public record LaneState(String lane, String leafId, OperationState operation,
            List<Entry> pendingNextRun) {
    }

    public record LaneReductionInput(RecordLogSlice slice, String leafId,
            List<Entry> ownEntries, List<Entry> configurationEntries,
            EffectiveLaneConfiguration defaults) {
    }

    public record LaneReductionResult(LaneState laneState,
            EffectiveLaneConfiguration effectiveConfiguration,
            TerminalFailureState terminalFailure) {
    }

    public static LaneReductionResult reduceLaneState(LaneReductionInput input) {
        List<Entry> allEntries = new ArrayList<>(input.slice().entries());
        allEntries.addAll(input.ownEntries());
        validateRecordLog(new RecordLogSlice(input.slice().lane(), input.slice().openOperations(),
                input.slice().records(), allEntries));

        List<LaneRecord> records = byRecordSequence(input.slice().records());
        List<Entry> ownEntries = byEntrySequence(input.ownEntries());
        Map<String, Entry> entriesById = new LinkedHashMap<>();
        for (Entry entry : allEntries) {
            entriesById.put(entry.id(), entry);
        }

        Set<String> cancelledQueueIds = new HashSet<>();
        for (LaneRecord record : records) {
            if (record instanceof LaneRecord.QueueCancelled cancelled) {
                cancelledQueueIds.add(cancelled.entryId());
            }
        }

        List<LaneRecord.QueueEnqueued> pendingQueueRecords = new ArrayList<>();
        for (LaneRecord record : records) {
            if (record instanceof LaneRecord.QueueEnqueued enqueued
                    && !entriesById.containsKey(enqueued.target().id())
                    && !cancelledQueueIds.contains(enqueued.target().id())) {
                pendingQueueRecords.add(enqueued);
            }
        }

        LaneRecord.OperationStarted started = input.slice().openOperations().isEmpty()
                ? null
                : input.slice().openOperations().get(0);
        Set<String> capturedInitialMessageIds = new HashSet<>();
        if (started != null && started.intent() instanceof LaneRecord.OperationIntent.Run run) {
            for (Entry target : run.initialMessages()) {
                capturedInitialMessageIds.add(target.id());
            }
        }

        List<Entry> pendingNextRun = new ArrayList<>();
        for (LaneRecord.QueueEnqueued record : pendingQueueRecords) {
            if (record.queue() == LaneRecord.QueueKind.NEXT_RUN
                    && !capturedInitialMessageIds.contains(record.target().id())) {
                pendingNextRun.add(record.target());
            }
        }

        EffectiveLaneConfiguration effectiveConfiguration = deriveEffectiveConfiguration(input);
        if (started == null) {
            return new LaneReductionResult(
                    new LaneState(input.slice().lane(), input.leafId(), null, pendingNextRun),
                    effectiveConfiguration,
                    null);
        }

        List<LaneRecord> operationRecords = new ArrayList<>();
        for (LaneRecord record : records) {
            if (record instanceof LaneRecord.OperationStarted operationStarted) {
                if (operationStarted.id().equals(started.id())) {
                    operationRecords.add(record);
                }
            } else if (runId(record) != null && runId(record).equals(started.id())) {
                operationRecords.add(record);
            }
        }

        boolean aborting = false;
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.AbortRequested) {
                aborting = true;
                break;
            }
        }

        List<Entry> pendingSteer = new ArrayList<>();
        List<Entry> pendingFollowUp = new ArrayList<>();
        if (!aborting) {
            for (LaneRecord.QueueEnqueued record : pendingQueueRecords) {
                if (!started.id().equals(record.runId())) {
                    continue;
                }
                if (record.queue() == LaneRecord.QueueKind.STEER) {
                    pendingSteer.add(record.target());
                } else if (record.queue() == LaneRecord.QueueKind.FOLLOW_UP) {
                    pendingFollowUp.add(record.target());
                }
            }
        }

        List<Entry> pendingWrites = new ArrayList<>();
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.WriteDeferred write
                    && !entriesById.containsKey(write.target().id())) {
                pendingWrites.add(write.target());
            }
        }

        List<Entry> missingInitialMessages = new ArrayList<>();
        if (started.intent() instanceof LaneRecord.OperationIntent.Run run) {
            for (Entry target : run.initialMessages()) {
                if (!entriesById.containsKey(target.id())) {
                    missingInitialMessages.add(target);
                }
            }
        }

        LaneRecord.StepAttempt newestAttempt = null;
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.StepAttempt attempt) {
                newestAttempt = attempt;
            }
        }
        StepState step = null;
        if (newestAttempt != null && !entriesById.containsKey(newestAttempt.resultEntryId())) {
            step = new StepState(
                    newestAttempt.step().name().toLowerCase(),
                    newestAttempt.attempt(),
                    newestAttempt.resultEntryId(),
                    newestAttempt.compactionReason());
        }

        Set<String> consumedInputIds = new HashSet<>();
        if (started.intent() instanceof LaneRecord.OperationIntent.Run run) {
            for (Entry target : run.initialMessages()) {
                consumedInputIds.add(target.id());
            }
        }
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.QueueEnqueued enqueued
                    && enqueued.queue() != LaneRecord.QueueKind.NEXT_RUN) {
                consumedInputIds.add(enqueued.target().id());
            }
        }
        long newestConsumedInputSequence = Long.MIN_VALUE;
        for (String id : consumedInputIds) {
            Entry entry = entriesById.get(id);
            if (entry != null && entry.type().equals("message")) {
                newestConsumedInputSequence = Math.max(newestConsumedInputSequence, entry.seq());
            }
        }
        boolean overflowRecoveryUsed = false;
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.StepAttempt attempt
                    && attempt.step() == LaneRecord.StepKind.COMPACTION
                    && attempt.compactionReason() == LaneRecord.CompactionReason.OVERFLOW
                    && record.seq() > newestConsumedInputSequence) {
                overflowRecoveryUsed = true;
                break;
            }
        }

        Entry newestOwnEntry = ownEntries.isEmpty() ? null : ownEntries.get(ownEntries.size() - 1);
        NewestOwn newestOwn = deriveNewestOwn(newestOwnEntry);
        DeferredHandle deferred = deferredHandle(newestOwnEntry);

        boolean resultTarget = false;
        boolean summaryTarget = false;
        if (started.intent() instanceof LaneRecord.OperationIntent.Compaction compaction) {
            resultTarget = entriesById.containsKey(compaction.resultEntryId());
        } else if (started.intent() instanceof LaneRecord.OperationIntent.Navigation navigation
                && navigation.summaryEntryId() != null) {
            summaryTarget = entriesById.containsKey(navigation.summaryEntryId());
        }

        Set<String> deferredWriteIds = new HashSet<>();
        for (LaneRecord record : operationRecords) {
            if (record instanceof LaneRecord.WriteDeferred write) {
                deferredWriteIds.add(write.target().id());
            }
        }

        TerminalFailureState terminalFailure = null;
        if (isErrorMessage(newestOwnEntry) && !deferredWriteIds.contains(newestOwnEntry.id())) {
            boolean producedByStep = false;
            for (LaneRecord record : operationRecords) {
                if (record instanceof LaneRecord.StepAttempt attempt
                        && attempt.resultEntryId().equals(newestOwnEntry.id())) {
                    producedByStep = true;
                    break;
                }
            }
            Entry previousOwnEntry = ownEntries.size() >= 2 ? ownEntries.get(ownEntries.size() - 2) : null;
            boolean producedByDeferredFetch = false;
            for (LaneRecord record : operationRecords) {
                if (record instanceof LaneRecord.UsageRecord usage
                        && usage.cause() == LaneRecord.UsageCause.DEFERRED_FETCH
                        && usage.entryId().equals(newestOwnEntry.id())) {
                    producedByDeferredFetch = true;
                    break;
                }
            }
            if (!producedByDeferredFetch && previousOwnEntry instanceof Entry.MessageEntry previous
                    && previous.message() instanceof LlmMessage previousLlm
                    && previousLlm.message() instanceof AssistantMessage previousAssistant
                    && previousAssistant.stopReason == StopReason.DEFERRED) {
                producedByDeferredFetch = true;
            }
            if (producedByStep || producedByDeferredFetch) {
                terminalFailure = new TerminalFailureState(
                        newestOwnEntry.id(),
                        producedByStep ? "step" : "deferred_fetch",
                        (AssistantMessage) ((LlmMessage) ((Entry.MessageEntry) newestOwnEntry).message()).message());
            }
        }

        ToolBatchState toolBatch = deriveToolBatch(started.id(), operationRecords, ownEntries, entriesById, deferredWriteIds);
        OperationState operation = new OperationState(
                started.id(),
                intentKind(started.intent()),
                started.intent(),
                aborting,
                step,
                toolBatch,
                missingInitialMessages,
                pendingSteer,
                pendingFollowUp,
                pendingWrites,
                deferred,
                overflowRecoveryUsed,
                newestOwn,
                resultTarget,
                summaryTarget);

        return new LaneReductionResult(
                new LaneState(input.slice().lane(), input.leafId(), operation, pendingNextRun),
                effectiveConfiguration,
                terminalFailure);
    }

    public static void validateRecordLog(RecordLogSlice input) {
        if (input.openOperations().size() > 1) {
            corrupt(CorruptionReason.MULTIPLE_OPEN_OPERATIONS,
                    "Lane " + input.lane() + " has at least two open operations");
        }

        Map<String, Entry> entriesById = new LinkedHashMap<>();
        for (Entry entry : input.entries()) {
            entriesById.put(entry.id(), entry);
        }
        validateDeferredHandles(entriesById.values());

        Map<String, LaneRecord.OperationStarted> starts = new LinkedHashMap<>();
        Map<String, Long> finishedAt = new LinkedHashMap<>();
        Map<String, Long> abortedAt = new LinkedHashMap<>();
        Map<String, LaneRecord.QueueEnqueued> queueEnqueues = new LinkedHashMap<>();
        Map<String, LaneRecord.StepAttempt> latestAttempt = new LinkedHashMap<>();
        Set<String> toolInvocations = new HashSet<>();
        List<LaneRecord> records = byRecordSequence(input.records());

        for (LaneRecord record : records) {
            if (record instanceof LaneRecord.OperationStarted started) {
                starts.put(started.id(), started);
                validateOperationResult(entriesById, started);
                continue;
            }

            String recordRunId = runId(record);
            if (recordRunId != null) {
                if (!starts.containsKey(recordRunId)) {
                    corrupt(CorruptionReason.UNKNOWN_OPERATION,
                            "Record " + record.id() + " references unknown operation " + recordRunId);
                }
                Long finishSeq = finishedAt.get(recordRunId);
                if (finishSeq != null && record.seq() > finishSeq) {
                    corrupt(CorruptionReason.RECORD_AFTER_FINISH,
                            "Record " + record.id() + " follows the finish of operation " + recordRunId);
                }
            }

            switch (record) {
                case LaneRecord.OperationFinished finished -> finishedAt.put(finished.runId(), finished.seq());
                case LaneRecord.AbortRequested abort -> abortedAt.put(abort.runId(), abort.seq());
                case LaneRecord.StepAttempt attempt -> {
                    validateAttemptReason(attempt);
                    validateAttemptSequence(attempt, latestAttempt.get(attempt.runId()), entriesById);
                    validateAttemptResult(entriesById, attempt);
                    latestAttempt.put(attempt.runId(), attempt);
                }
                case LaneRecord.ToolStarted started -> validateToolStart(started, entriesById, toolInvocations);
                case LaneRecord.QueueEnqueued enqueued -> {
                    Long aborted = abortedAt.get(enqueued.runId());
                    if (enqueued.queue() != LaneRecord.QueueKind.NEXT_RUN
                            && aborted != null && enqueued.seq() > aborted) {
                        corrupt(CorruptionReason.QUEUE_AFTER_ABORT,
                                enqueued.queue() + " item " + enqueued.target().id() + " was enqueued after abort");
                    }
                    queueEnqueues.put(enqueued.target().id(), enqueued);
                    validateExactProvisionedEntry(entriesById, enqueued.target());
                }
                case LaneRecord.QueueCancelled cancelled -> {
                    LaneRecord.QueueEnqueued enqueue = queueEnqueues.get(cancelled.entryId());
                    if (enqueue == null
                            || enqueue.seq() >= cancelled.seq()
                            || !java.util.Objects.equals(enqueue.runId(), cancelled.runId())
                            || entriesById.containsKey(cancelled.entryId())) {
                        corrupt(CorruptionReason.INVALID_QUEUE_CANCELLATION,
                                "Queue cancellation " + cancelled.id() + " has no pending matching enqueue");
                    }
                }
                case LaneRecord.WriteDeferred write -> validateExactProvisionedEntry(entriesById, write.target());
                case LaneRecord.UsageRecord ignored -> {
                }
                default -> {
                }
            }
        }
    }

    private static void validateAttemptReason(LaneRecord.StepAttempt record) {
        if (record.step() == LaneRecord.StepKind.COMPACTION) {
            if (record.compactionReason() == null) {
                corrupt(CorruptionReason.INVALID_COMPACTION_REASON,
                        "Compaction attempt " + record.id() + " has no valid compaction reason");
            }
        } else if (record.compactionReason() != null) {
            corrupt(CorruptionReason.INVALID_COMPACTION_REASON,
                    record.step() + " attempt " + record.id() + " has a compaction reason");
        }
    }

    private static void validateAttemptSequence(LaneRecord.StepAttempt record,
            LaneRecord.StepAttempt previous, Map<String, Entry> entriesById) {
        Entry previousResult = previous == null ? null : entriesById.get(previous.resultEntryId());
        boolean continuesSeries = previous != null
                && previous.step() == record.step()
                && (previousResult == null || previousResult.seq() >= record.seq());
        int expectedAttempt = continuesSeries ? previous.attempt() + 1 : 1;
        if (record.attempt() != expectedAttempt) {
            corrupt(CorruptionReason.NON_CONSECUTIVE_ATTEMPT,
                    record.step() + " attempt " + record.id() + " is " + record.attempt()
                            + "; expected " + expectedAttempt);
        }
        if (!continuesSeries || record.step() == LaneRecord.StepKind.ASSISTANT || previous == null) {
            return;
        }
        if (!java.util.Objects.equals(record.resultEntryId(), previous.resultEntryId())) {
            corrupt(CorruptionReason.INCONSISTENT_STEP,
                    record.step() + " attempts disagree on their result entry id");
        }
        if (record.compactionReason() != previous.compactionReason()) {
            corrupt(CorruptionReason.INCONSISTENT_STEP,
                    record.step() + " attempts disagree on their compaction reason");
        }
    }

    private static void validateAttemptResult(Map<String, Entry> entriesById, LaneRecord.StepAttempt record) {
        switch (record.step()) {
            case ASSISTANT -> validateResultEntry(entriesById, record.resultEntryId(),
                    entry -> entry instanceof Entry.MessageEntry message
                            && message.message() instanceof LlmMessage llm
                            && llm.message() instanceof AssistantMessage,
                    "assistant result");
            case COMPACTION -> validateResultEntry(entriesById, record.resultEntryId(),
                    entry -> entry.type().equals("compaction"), "compaction result");
            case BRANCH_SUMMARY -> validateResultEntry(entriesById, record.resultEntryId(),
                    entry -> entry.type().equals("branch_summary"), "branch-summary result");
        }
    }

    private static void validateToolStart(LaneRecord.ToolStarted record,
            Map<String, Entry> entriesById, Set<String> invocations) {
        String invocation = record.assistantEntryId() + "\u0000" + record.toolIndex();
        if (invocations.contains(invocation)) {
            corrupt(CorruptionReason.DUPLICATE_TOOL_INVOCATION,
                    "Tool invocation " + record.assistantEntryId() + ":" + record.toolIndex() + " is duplicated");
        }
        invocations.add(invocation);

        Entry assistantEntry = entriesById.get(record.assistantEntryId());
        if (!(assistantEntry instanceof Entry.MessageEntry message)
                || !(message.message() instanceof LlmMessage llm)
                || !(llm.message() instanceof AssistantMessage assistant)) {
            corrupt(CorruptionReason.TOOL_CALL_MISMATCH,
                    "Tool start " + record.id() + " does not reference an assistant entry");
            return;
        }
        List<dev.pi.ai.ToolCall> toolCalls = assistant.toolCalls();
        if (record.toolIndex() < 0 || record.toolIndex() >= toolCalls.size()) {
            corrupt(CorruptionReason.TOOL_CALL_MISMATCH,
                    "Tool start " + record.id() + " does not match its assistant tool-call ordinal");
        }
        dev.pi.ai.ToolCall toolCall = toolCalls.get(record.toolIndex());
        if (!toolCall.id.equals(record.toolCallId()) || !toolCall.name.equals(record.toolName())) {
            corrupt(CorruptionReason.TOOL_CALL_MISMATCH,
                    "Tool start " + record.id() + " does not match its assistant tool-call ordinal");
        }

        validateResultEntry(entriesById, record.resultEntryId(),
                entry -> entry instanceof Entry.MessageEntry messageEntry
                        && messageEntry.message() instanceof LlmMessage resultLlm
                        && resultLlm.message() instanceof dev.pi.ai.ToolResultMessage result
                        && result.toolCallId.equals(record.toolCallId())
                        && result.toolName.equals(record.toolName()),
                "tool result");
    }

    private static void validateDeferredHandles(Iterable<Entry> entries) {
        for (Entry entry : entries) {
            if (isDeferredAssistantEntry(entry)) {
                corrupt(CorruptionReason.INVALID_DEFERRED_HANDLE,
                        "Deferred assistant entry " + entry.id() + " does not carry a handle");
            }
        }
    }

    private static void validateOperationResult(Map<String, Entry> entriesById,
            LaneRecord.OperationStarted record) {
        if (record.intent() instanceof LaneRecord.OperationIntent.Run run) {
            for (Entry target : run.initialMessages()) {
                validateExactProvisionedEntry(entriesById, target);
            }
        } else if (record.intent() instanceof LaneRecord.OperationIntent.Compaction compaction) {
            validateResultEntry(entriesById, compaction.resultEntryId(),
                    entry -> entry.type().equals("compaction"), "manual compaction");
        } else if (record.intent() instanceof LaneRecord.OperationIntent.Navigation navigation) {
            if (navigation.summaryEntryId() != null) {
                validateResultEntry(entriesById, navigation.summaryEntryId(),
                        entry -> entry.type().equals("branch_summary"), "navigation summary");
            }
        }
    }

    private static void validateExactProvisionedEntry(Map<String, Entry> entriesById, Entry target) {
        Entry entry = entriesById.get(target.id());
        if (entry != null && !matchesProvisionedEntry(entry, target)) {
            corrupt(CorruptionReason.PROVISIONED_ENTRY_MISMATCH,
                    "Provisioned entry " + target.id() + " exists with content different from its intent");
        }
    }

    private static void validateResultEntry(Map<String, Entry> entriesById, String resultEntryId,
            java.util.function.Predicate<Entry> matches, String description) {
        Entry entry = entriesById.get(resultEntryId);
        if (entry != null && !matches.test(entry)) {
            corrupt(CorruptionReason.PROVISIONED_ENTRY_MISMATCH,
                    "Provisioned " + description + " entry " + resultEntryId + " exists with different content");
        }
    }

    public static boolean matchesProvisionedEntry(Entry entry, Entry target) {
        return payload(entry).equals(payload(target));
    }

    private static com.fasterxml.jackson.databind.JsonNode payload(Entry entry) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", entry.type());
        switch (entry) {
            case Entry.MessageEntry message -> payload.put("message", message.message());
            case Entry.ModelChangeEntry model -> {
                payload.put("provider", model.provider());
                payload.put("modelId", model.modelId());
            }
            case Entry.ThinkingLevelEntry thinking -> payload.put("thinkingLevel", thinking.thinkingLevel());
            case Entry.ActiveToolsEntry tools -> payload.put("activeToolNames", tools.activeToolNames());
            case Entry.CompactionEntry compaction -> {
                payload.put("summary", compaction.summary());
                payload.put("retainedTail", compaction.retainedTail());
                payload.put("tokensBefore", compaction.tokensBefore());
                payload.put("details", compaction.details());
                payload.put("usage", compaction.usage());
            }
            case Entry.BranchSummaryEntry summary -> {
                payload.put("fromId", summary.fromId());
                payload.put("summary", summary.summary());
                payload.put("details", summary.details());
                payload.put("usage", summary.usage());
            }
            case Entry.CustomEntry custom -> {
                payload.put("customType", custom.customType());
                payload.put("data", custom.data());
            }
        }
        return Json.MAPPER.valueToTree(payload);
    }

    private static EffectiveLaneConfiguration deriveEffectiveConfiguration(LaneReductionInput input) {
        String provider = input.defaults().provider();
        String modelId = input.defaults().modelId();
        String thinkingLevel = input.defaults().thinkingLevel();
        List<String> activeToolNames = new ArrayList<>(input.defaults().activeToolNames());

        Map<String, Entry> entriesById = new LinkedHashMap<>();
        for (Entry entry : input.configurationEntries()) {
            entriesById.put(entry.id(), entry);
        }
        for (Entry entry : input.ownEntries()) {
            entriesById.put(entry.id(), entry);
        }
        List<Entry> all = new ArrayList<>(entriesById.values());
        all.sort(Comparator.comparingLong(Entry::seq));
        for (Entry entry : all) {
            switch (entry) {
                case Entry.ModelChangeEntry model -> {
                    provider = model.provider();
                    modelId = model.modelId();
                }
                case Entry.ThinkingLevelEntry thinking -> thinkingLevel = thinking.thinkingLevel();
                case Entry.ActiveToolsEntry tools -> activeToolNames = new ArrayList<>(tools.activeToolNames());
                case Entry.MessageEntry message -> {
                    if (message.message() instanceof LlmMessage llm
                            && llm.message() instanceof AssistantMessage assistant) {
                        provider = assistant.provider;
                        modelId = assistant.model;
                    }
                }
                default -> {
                }
            }
        }
        return new EffectiveLaneConfiguration(provider, modelId, thinkingLevel, activeToolNames);
    }

    private static NewestOwn deriveNewestOwn(Entry entry) {
        if (entry == null) {
            return null;
        }
        if (!(entry instanceof Entry.MessageEntry message)) {
            return new NewestOwn(entry.id(), entry.type(), null, null);
        }
        if (!(message.message() instanceof LlmMessage llm)
                || !(llm.message() instanceof AssistantMessage assistant)) {
            return new NewestOwn(entry.id(), entry.type(), roleOf(message.message()), null);
        }
        return new NewestOwn(entry.id(), entry.type(), "assistant", assistant.stopReason);
    }

    private static String roleOf(AgentMessage message) {
        if (message instanceof LlmMessage llm) {
            return llm.message().role();
        }
        return message.getClass().getSimpleName();
    }

    private static ToolBatchState deriveToolBatch(String operationId, List<LaneRecord> records,
            List<Entry> ownEntries, Map<String, Entry> entriesById, Set<String> deferredWriteIds) {
        Entry assistantEntry = null;
        for (int i = ownEntries.size() - 1; i >= 0; i--) {
            Entry entry = ownEntries.get(i);
            if (entry instanceof Entry.MessageEntry message
                    && message.message() instanceof LlmMessage llm
                    && llm.message() instanceof AssistantMessage assistant
                    && !assistant.toolCalls().isEmpty()) {
                assistantEntry = entry;
                break;
            }
        }
        if (assistantEntry == null) {
            return null;
        }
        AssistantMessage assistant = (AssistantMessage) ((LlmMessage) ((Entry.MessageEntry) assistantEntry).message()).message();
        List<dev.pi.ai.ToolCall> toolCalls = assistant.toolCalls();
        Map<Integer, LaneRecord.ToolStarted> starts = new LinkedHashMap<>();
        for (LaneRecord record : records) {
            if (record instanceof LaneRecord.ToolStarted started
                    && operationId.equals(started.runId())
                    && assistantEntry.id().equals(started.assistantEntryId())) {
                starts.put(started.toolIndex(), started);
            }
        }

        List<ToolCallState> calls = new ArrayList<>();
        for (int toolIndex = 0; toolIndex < toolCalls.size(); toolIndex++) {
            dev.pi.ai.ToolCall toolCall = toolCalls.get(toolIndex);
            LaneRecord.ToolStarted started = starts.get(toolIndex);
            Entry startedResult = started == null ? null : entriesById.get(started.resultEntryId());
            Entry blockedResult = null;
            for (Entry entry : ownEntries) {
                if (entry.seq() > assistantEntry.seq()
                        && !deferredWriteIds.contains(entry.id())
                        && entry instanceof Entry.MessageEntry message
                        && message.message() instanceof LlmMessage llm
                        && llm.message() instanceof dev.pi.ai.ToolResultMessage result
                        && result.toolCallId.equals(toolCall.id)) {
                    blockedResult = entry;
                }
            }
            Entry result = startedResult != null ? startedResult : blockedResult;
            boolean terminate = result instanceof Entry.MessageEntry resultMessage
                    && resultMessage.terminate();
            calls.add(new ToolCallState(toolIndex, toolCall, started, result != null, terminate));
        }

        boolean unresolved = calls.stream().anyMatch(call -> !call.resultExists());
        return new ToolBatchState(assistantEntry.id(), calls,
                assistant.stopReason == StopReason.LENGTH, unresolved);
    }

    private static boolean isDeferredAssistantEntry(Entry entry) {
        if (!(entry instanceof Entry.MessageEntry message)
                || !(message.message() instanceof LlmMessage llm)
                || !(llm.message() instanceof AssistantMessage assistant)) {
            return false;
        }
        return assistant.stopReason == StopReason.DEFERRED && assistant.deferred == null;
    }

    private static DeferredHandle deferredHandle(Entry entry) {
        if (!(entry instanceof Entry.MessageEntry message)
                || !(message.message() instanceof LlmMessage llm)
                || !(llm.message() instanceof AssistantMessage assistant)) {
            return null;
        }
        if (assistant.stopReason == StopReason.DEFERRED && assistant.deferred != null) {
            return assistant.deferred;
        }
        return null;
    }

    private static boolean isErrorMessage(Entry entry) {
        return entry instanceof Entry.MessageEntry message
                && message.message() instanceof LlmMessage llm
                && llm.message() instanceof AssistantMessage assistant
                && assistant.stopReason == StopReason.ERROR;
    }

    private static String runId(LaneRecord record) {
        return switch (record) {
            case LaneRecord.AbortRequested abort -> abort.runId();
            case LaneRecord.OperationFinished finished -> finished.runId();
            case LaneRecord.StepAttempt attempt -> attempt.runId();
            case LaneRecord.ToolStarted started -> started.runId();
            case LaneRecord.QueueEnqueued enqueued -> enqueued.runId();
            case LaneRecord.QueueCancelled cancelled -> cancelled.runId();
            case LaneRecord.WriteDeferred write -> write.runId();
            case LaneRecord.UsageRecord usage -> usage.runId();
            case LaneRecord.OperationStarted ignored -> null;
        };
    }

    private static LaneRecord.OperationKind intentKind(LaneRecord.OperationIntent intent) {
        return switch (intent) {
            case LaneRecord.OperationIntent.Run ignored -> LaneRecord.OperationKind.RUN;
            case LaneRecord.OperationIntent.Compaction ignored -> LaneRecord.OperationKind.COMPACTION;
            case LaneRecord.OperationIntent.Navigation ignored -> LaneRecord.OperationKind.NAVIGATION;
        };
    }

    private static List<LaneRecord> byRecordSequence(List<LaneRecord> records) {
        List<LaneRecord> sorted = new ArrayList<>(records);
        sorted.sort(Comparator.comparingLong(LaneRecord::seq));
        return sorted;
    }

    private static List<Entry> byEntrySequence(List<Entry> entries) {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparingLong(Entry::seq));
        return sorted;
    }

    private static void corrupt(CorruptionReason reason, String message) {
        throw new RecordLogCorruption(reason, message);
    }
}
