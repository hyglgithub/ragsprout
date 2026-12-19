package dev.pi.agent.harness.session;

import java.util.List;

/**
 * Non-durable in-memory session storage (port of session/memory.ts
 * InMemorySessionStorage).
 */
public class InMemorySessionStorage implements SessionStorage<SessionTypes.SessionMetadata> {

    private final SessionTypes.SessionMetadata metadata;
    private final SessionState state = new SessionState();

    public InMemorySessionStorage(SessionTypes.SessionMetadata metadata) {
        this.metadata = metadata;
    }

    public InMemorySessionStorage fork(SessionTypes.SessionMetadata metadata, SessionTypes.ForkOptions options) {
        InMemorySessionStorage fork = new InMemorySessionStorage(metadata);
        for (SessionMutation mutation : state.createForkMutations(options)) {
            fork.state.applyMutation(mutation);
        }
        return fork;
    }

    @Override
    public SessionTypes.SessionMetadata getMetadata() {
        return metadata;
    }

    @Override
    public List<SessionTypes.LanePointer> getLanes() {
        return state.getLanes();
    }

    @Override
    public void createLane(String lane, String at) {
        state.validateNewLane(lane);
        state.validateTarget(at);
        state.applyMutation(new SessionMutation.LaneMutation(state.nextSequence(), lane, at));
    }

    @Override
    public void moveLane(String lane, String to) {
        state.requireLane(lane);
        state.validateTarget(to);
        state.applyMutation(new SessionMutation.LaneMutation(state.nextSequence(), lane, to));
    }

    @Override
    public Entry appendEntry(Entry provisioned, String lane) {
        String parentId = state.requireLane(lane);
        state.validateUnusedId(provisioned.id());
        Entry entry = withBase(provisioned, parentId, state.nextSequence(), System.currentTimeMillis());
        state.applyMutation(new SessionMutation.EntryMutation(lane, entry));
        return entry;
    }

    @Override
    public LaneRecord appendRecord(LaneRecord provisioned) {
        state.requireLane(provisioned.lane());
        state.validateUnusedId(provisioned.id());
        if (provisioned instanceof LaneRecord.OperationStarted) {
            List<LaneRecord.OperationStarted> open = state.findOpenOperations(provisioned.lane(), 1);
            if (!open.isEmpty()) {
                throw new SessionError("storage",
                        "Lane " + provisioned.lane() + " already has an open operation " + open.get(0).id());
            }
        }
        LaneRecord record = withBase(provisioned, state.nextSequence(), System.currentTimeMillis());
        state.applyMutation(new SessionMutation.RecordMutation(record));
        return record;
    }

    @Override
    public Entry getEntry(String id) {
        return state.getEntry(id);
    }

    @Override
    public List<Entry> findEntries(SessionTypes.EntryQuery query) {
        return state.findEntries(query);
    }

    @Override
    public List<Entry> findEntriesOnBranch(String start, SessionTypes.EntryQuery query) {
        return state.findEntriesOnBranch(start, query);
    }

    @Override
    public List<LaneRecord> findRecords(SessionTypes.RecordQuery query) {
        return state.findRecords(query);
    }

    @Override
    public List<LaneRecord.OperationStarted> findOpenOperations(String lane, Integer limit) {
        return state.findOpenOperations(lane, limit);
    }

    @Override
    public List<SessionTypes.LogItem> getLog(SessionTypes.LogOptions options) {
        return state.getLog(options);
    }

    @Override
    public String getName() {
        return state.getName();
    }

    @Override
    public void setName(String name) {
        state.applyMutation(new SessionMutation.NameFact(state.nextSequence(), name));
    }

    @Override
    public String getLabel(String id) {
        return state.getLabel(id);
    }

    @Override
    public void setLabel(String id, String label) {
        state.validateTarget(id);
        state.applyMutation(new SessionMutation.LabelFact(state.nextSequence(), id, label));
    }

    @Override
    public SessionTypes.SessionStats getStats() {
        return state.getStats();
    }

    private static Entry withBase(Entry entry, String parentId, long seq, long timestamp) {
        return switch (entry) {
            case Entry.MessageEntry message -> new Entry.MessageEntry(message.id(), seq, parentId, timestamp,
                    message.message(), message.terminate());
            case Entry.ModelChangeEntry model -> new Entry.ModelChangeEntry(model.id(), seq, parentId, timestamp,
                    model.provider(), model.modelId());
            case Entry.ThinkingLevelEntry thinking -> new Entry.ThinkingLevelEntry(thinking.id(), seq, parentId,
                    timestamp, thinking.thinkingLevel());
            case Entry.ActiveToolsEntry tools -> new Entry.ActiveToolsEntry(tools.id(), seq, parentId, timestamp,
                    tools.activeToolNames());
            case Entry.CompactionEntry compaction -> new Entry.CompactionEntry(compaction.id(), seq, parentId,
                    timestamp, compaction.summary(), compaction.retainedTail(), compaction.tokensBefore(),
                    compaction.details(), compaction.usage());
            case Entry.BranchSummaryEntry summary -> new Entry.BranchSummaryEntry(summary.id(), seq, parentId,
                    timestamp, summary.fromId(), summary.summary(), summary.details(), summary.usage());
            case Entry.CustomEntry custom -> new Entry.CustomEntry(custom.id(), seq, parentId, timestamp,
                    custom.customType(), custom.data());
        };
    }

    private static LaneRecord withBase(LaneRecord record, long seq, long timestamp) {
        return switch (record) {
            case LaneRecord.OperationStarted operation -> new LaneRecord.OperationStarted(operation.id(), seq,
                    operation.lane(), timestamp, operation.sourceLeafId(), operation.intent());
            case LaneRecord.AbortRequested abort -> new LaneRecord.AbortRequested(abort.id(), seq, abort.lane(),
                    timestamp, abort.runId());
            case LaneRecord.OperationFinished finished -> new LaneRecord.OperationFinished(finished.id(), seq,
                    finished.lane(), timestamp, finished.runId(), finished.outcome(), finished.error());
            case LaneRecord.StepAttempt attempt -> new LaneRecord.StepAttempt(attempt.id(), seq, attempt.lane(),
                    timestamp, attempt.runId(), attempt.step(), attempt.attempt(), attempt.resultEntryId(),
                    attempt.compactionReason());
            case LaneRecord.ToolStarted tool -> new LaneRecord.ToolStarted(tool.id(), seq, tool.lane(), timestamp,
                    tool.runId(), tool.assistantEntryId(), tool.toolIndex(), tool.toolCallId(), tool.toolName(),
                    tool.effectiveArgs(), tool.resultEntryId(), tool.replay());
            case LaneRecord.QueueEnqueued queue -> new LaneRecord.QueueEnqueued(queue.id(), seq, queue.lane(),
                    timestamp, queue.queue(), queue.runId(), queue.target());
            case LaneRecord.QueueCancelled cancelled -> new LaneRecord.QueueCancelled(cancelled.id(), seq,
                    cancelled.lane(), timestamp, cancelled.runId(), cancelled.entryId());
            case LaneRecord.WriteDeferred write -> new LaneRecord.WriteDeferred(write.id(), seq, write.lane(),
                    timestamp, write.runId(), write.target());
            case LaneRecord.UsageRecord usage -> new LaneRecord.UsageRecord(usage.id(), seq, usage.lane(),
                    timestamp, usage.usage(), usage.cause(), usage.runId(), usage.entryId(), usage.toolCallId(),
                    usage.attempt(), usage.stopReason(), usage.details());
        };
    }
}
