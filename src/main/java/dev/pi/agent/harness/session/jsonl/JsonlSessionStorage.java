package dev.pi.agent.harness.session.jsonl;

import dev.pi.agent.harness.ExecutionEnv;
import dev.pi.agent.harness.Result;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.LaneRecord;
import dev.pi.agent.harness.session.SessionError;
import dev.pi.agent.harness.session.SessionMutation;
import dev.pi.agent.harness.session.SessionState;
import dev.pi.agent.harness.session.SessionTypes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Durable JSONL session storage over {@link ExecutionEnv} (port of
 * jsonl/storage.ts). Mutations append to the file before the in-memory
 * {@link SessionState} is updated, so a failed append never advances state.
 */
public class JsonlSessionStorage implements dev.pi.agent.harness.session.SessionStorage<JsonlTypes.JsonlSessionMetadata> {

    private final ExecutionEnv fs;
    private final Path path;
    private final JsonlTypes.JsonlSessionMetadata metadata;
    private final SessionState state = new SessionState();
    private final Object tail = new Object();

    private JsonlSessionStorage(ExecutionEnv fs, Path path, JsonlTypes.JsonlSessionMetadata metadata) {
        this.fs = fs;
        this.path = path;
        this.metadata = metadata;
    }

    public static JsonlSessionStorage create(ExecutionEnv fs, Path path, JsonlTypes.JsonlV4Header header) {
        fileResult(fs.writeFile(path, JsonlCodec.encodeHeader(header)), "Failed to initialize session " + path);
        long modifiedAt = fileResult(fs.fileInfo(path), "Failed to read session metadata " + path).mtimeMs();
        return new JsonlSessionStorage(fs, path, JsonlCodec.metadataFromHeader(header, path.toString(), modifiedAt));
    }

    public static JsonlSessionStorage load(ExecutionEnv fs, Path path) {
        String content = fileResult(fs.readTextFile(path), "Failed to read session " + path);
        String normalized = content.replace("\r\n", "\n");
        String[] physicalLines = normalized.split("\n", -1);
        int end = physicalLines.length;
        if (end > 0 && physicalLines[end - 1].isEmpty()) {
            end--;
        }
        if (end == 0 || physicalLines[0].isEmpty()) {
            throw invalidFile(path, 1, new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "is missing a header"));
        }
        JsonlTypes.JsonlV4Header header;
        try {
            header = JsonlCodec.parseHeader(physicalLines[0]);
        } catch (JsonlDecodeError error) {
            throw invalidFile(path, 1, error);
        }
        long modifiedAt = fileResult(fs.fileInfo(path), "Failed to read session metadata " + path).mtimeMs();
        JsonlSessionStorage storage = new JsonlSessionStorage(fs, path,
                JsonlCodec.metadataFromHeader(header, path.toString(), modifiedAt));
        for (int index = 1; index < end; index++) {
            String line = physicalLines[index];
            try {
                SessionMutation mutation = JsonlCodec.parseMutation(line);
                storage.applyMutation(mutation);
            } catch (JsonlDecodeError error) {
                if (index == end - 1 && error.kind() == JsonlDecodeError.Kind.SYNTAX) {
                    repairTornTail(fs, path, normalized, index);
                    return storage;
                }
                throw invalidFile(path, index + 1, error);
            } catch (SessionError error) {
                if ("invalid_entry".equals(error.code())) {
                    throw invalidFile(path, index + 1, error);
                }
                throw error;
            }
        }
        if (!content.endsWith("\n")) {
            fileResult(fs.appendFile(path, "\n"), "Failed to repair unterminated session tail " + path);
        }
        return storage;
    }

    public JsonlTypes.JsonlSessionMetadata getMetadata() {
        return metadata;
    }

    public JsonlSessionStorage fork(Path path, JsonlTypes.JsonlV4Header header, SessionTypes.ForkOptions options) {
        JsonlSessionStorage target = JsonlSessionStorage.create(fs, path, header);
        for (SessionMutation mutation : state.createForkMutations(options)) {
            target.appendAndApply(mutation);
        }
        return JsonlSessionStorage.load(fs, path);
    }

    public List<SessionTypes.LanePointer> getLanes() {
        return state.getLanes();
    }

    public synchronized void createLane(String lane, String at) {
        state.validateNewLane(lane);
        state.validateTarget(at);
        appendAndApply(new SessionMutation.LaneMutation(state.nextSequence(), lane, at));
    }

    public synchronized void moveLane(String lane, String to) {
        state.requireLane(lane);
        state.validateTarget(to);
        appendAndApply(new SessionMutation.LaneMutation(state.nextSequence(), lane, to));
    }

    public synchronized Entry appendEntry(Entry provisioned, String lane) {
        String parentId = state.requireLane(lane);
        state.validateUnusedId(provisioned.id());
        Entry entry = withBase(provisioned, parentId, state.nextSequence(), System.currentTimeMillis());
        appendAndApply(new SessionMutation.EntryMutation(lane, entry));
        return entry;
    }

    public synchronized LaneRecord appendRecord(LaneRecord provisioned) {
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
        appendAndApply(new SessionMutation.RecordMutation(record));
        return record;
    }

    public Entry getEntry(String id) {
        return state.getEntry(id);
    }

    public List<Entry> findEntries(SessionTypes.EntryQuery query) {
        return state.findEntries(query);
    }

    public List<Entry> findEntriesOnBranch(String start, SessionTypes.EntryQuery query) {
        return state.findEntriesOnBranch(start, query);
    }

    public List<LaneRecord> findRecords(SessionTypes.RecordQuery query) {
        return state.findRecords(query);
    }

    public List<LaneRecord.OperationStarted> findOpenOperations(String lane, Integer limit) {
        return state.findOpenOperations(lane, limit);
    }

    public List<SessionTypes.LogItem> getLog(SessionTypes.LogOptions options) {
        return state.getLog(options);
    }

    public String getName() {
        return state.getName();
    }

    public synchronized void setName(String name) {
        appendAndApply(new SessionMutation.NameFact(state.nextSequence(), name));
    }

    public String getLabel(String id) {
        return state.getLabel(id);
    }

    public synchronized void setLabel(String id, String label) {
        state.validateTarget(id);
        appendAndApply(new SessionMutation.LabelFact(state.nextSequence(), id, label));
    }

    public SessionTypes.SessionStats getStats() {
        return state.getStats();
    }

    private void appendAndApply(SessionMutation mutation) {
        synchronized (tail) {
            fileResult(fs.appendFile(path, JsonlCodec.encodeMutation(mutation)),
                    "Failed to append session " + path);
            applyMutation(mutation);
        }
    }

    private void applyMutation(SessionMutation mutation) {
        state.applyMutation(mutation);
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

    private static void repairTornTail(ExecutionEnv fs, Path path, String content, int validLineCount) {
        String prefix = validLineCount == 0 ? "" : content.lines().limit(validLineCount)
                .collect(java.util.stream.Collectors.joining("\n")) + "\n";
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        fileResult(fs.writeFile(temp, prefix), "Failed to stage torn-tail repair " + path);
        fileResult(fs.renameFile(temp, path), "Failed to publish torn-tail repair " + path);
    }

    private static SessionError invalidFile(Path path, int line, RuntimeException cause) {
        return new SessionError("invalid_entry",
                "Invalid JSONL v4 session " + path + ": line " + line + " " + cause.getMessage(), cause);
    }

    private static <T> T fileResult(Result<T, String> result, String message) {
        if (result instanceof Result.Err<T, String> error) {
            throw new SessionError(error.error().startsWith("not_found") ? "not_found" : "storage",
                    message + ": " + error.error(), new RuntimeException(error.error()));
        }
        return ((Result.Ok<T, String>) result).value();
    }
}
