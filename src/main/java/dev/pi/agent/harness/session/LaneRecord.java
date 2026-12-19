package dev.pi.agent.harness.session;

import dev.pi.ai.Usage;
import dev.pi.agent.AgentMessage;

import java.util.List;
import java.util.Map;

/**
 * Single-writer lane record log (port of session/types.ts LaneRecord).
 *
 * <p>Records describe operations, attempts, tool starts, queue operations,
 * deferred writes, and usage. They are sequenced together with
 * {@link Entry} instances and lane/fact mutations in {@link SessionState}.</p>
 */
public sealed interface LaneRecord {

    String id();

    long seq();

    String lane();

    long timestamp();

    String type();

    enum OperationKind { RUN, COMPACTION, NAVIGATION }

    enum StepKind { ASSISTANT, COMPACTION, BRANCH_SUMMARY }

    enum QueueKind { STEER, FOLLOW_UP, NEXT_RUN }

    enum Replay { NEVER, SAFE }

    enum UsageCause { ASSISTANT, COMPACTION, BRANCH_SUMMARY, DEFERRED_FETCH, TOOL, HOOK, ADJUSTMENT }

    enum CompactionReason { MANUAL, THRESHOLD, OVERFLOW }

    record OperationError(String code, String message) {
    }

    sealed interface OperationIntent {
        record Run(List<AgentMessage> originalPrompt, List<Entry> initialMessages,
                String systemPromptOverride, Map<String, Object> resumeData) implements OperationIntent {
        }

        record Compaction(String customInstructions, String resultEntryId) implements OperationIntent {
        }

        record Navigation(String targetId, boolean summarize, String customInstructions,
                String label, String summaryEntryId) implements OperationIntent {
        }
    }

    record OperationStarted(String id, long seq, String lane, long timestamp,
            String sourceLeafId, OperationIntent intent) implements LaneRecord {
        @Override
        public String type() {
            return "operation_started";
        }
    }

    record AbortRequested(String id, long seq, String lane, long timestamp,
            String runId) implements LaneRecord {
        @Override
        public String type() {
            return "abort_requested";
        }
    }

    record OperationFinished(String id, long seq, String lane, long timestamp,
            String runId, String outcome, OperationError error) implements LaneRecord {
        @Override
        public String type() {
            return "operation_finished";
        }
    }

    record StepAttempt(String id, long seq, String lane, long timestamp,
            String runId, StepKind step, int attempt, String resultEntryId,
            CompactionReason compactionReason) implements LaneRecord {
        @Override
        public String type() {
            return "step_attempt";
        }
    }

    record ToolStarted(String id, long seq, String lane, long timestamp,
            String runId, String assistantEntryId, int toolIndex, String toolCallId,
            String toolName, Map<String, Object> effectiveArgs, String resultEntryId,
            Replay replay) implements LaneRecord {
        @Override
        public String type() {
            return "tool_started";
        }
    }

    record QueueEnqueued(String id, long seq, String lane, long timestamp,
            QueueKind queue, String runId, Entry target) implements LaneRecord {
        @Override
        public String type() {
            return "queue_enqueued";
        }
    }

    record QueueCancelled(String id, long seq, String lane, long timestamp,
            String runId, String entryId) implements LaneRecord {
        @Override
        public String type() {
            return "queue_cancelled";
        }
    }

    record WriteDeferred(String id, long seq, String lane, long timestamp,
            String runId, Entry target) implements LaneRecord {
        @Override
        public String type() {
            return "write_deferred";
        }
    }

    record UsageRecord(String id, long seq, String lane, long timestamp,
            Usage usage, UsageCause cause, String runId, String entryId,
            String toolCallId, int attempt, String stopReason, Object details) implements LaneRecord {
        @Override
        public String type() {
            return "usage";
        }
    }
}
