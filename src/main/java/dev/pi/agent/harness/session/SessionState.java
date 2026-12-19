package dev.pi.agent.harness.session;

import dev.pi.agent.AgentMessage;
import dev.pi.agent.BashExecutionMessage;
import dev.pi.agent.BranchSummaryMessage;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.CustomMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.Message;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.Usage;
import dev.pi.ai.UserMessage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-memory session state with the same mutation/query semantics as
 * session/state.ts. Entries, records, lane pointers, and global facts share
 * one monotonically increasing sequence.
 */
public final class SessionState {

    private long sequence;
    private final Set<String> usedIds = new HashSet<>();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Entry> entriesById = new LinkedHashMap<>();
    private final List<LaneRecord> records = new ArrayList<>();
    private final Map<String, Map<String, LaneRecord.OperationStarted>> openOperationsByLane = new LinkedHashMap<>();
    private final Map<String, String> lanes = new LinkedHashMap<>();
    private final List<SessionTypes.LogItem> log = new ArrayList<>();
    private long messageCount;
    private long cachedTokens;
    private long uncachedTokens;
    private long totalTokens;
    private double costTotal;
    private String name;
    private final Map<String, String> labels = new LinkedHashMap<>();

    public SessionState() {
        lanes.put("main", null);
    }

    public long nextSequence() {
        return sequence + 1;
    }

    public List<SessionTypes.LanePointer> getLanes() {
        List<SessionTypes.LanePointer> result = new ArrayList<>();
        lanes.forEach((lane, leafId) -> result.add(new SessionTypes.LanePointer(lane, leafId)));
        return result;
    }

    public String requireLane(String lane) {
        String leafId = lanes.get(lane);
        if (leafId == null && !lanes.containsKey(lane)) {
            throw new SessionError("invalid_lane", "Lane not found: " + lane);
        }
        return leafId;
    }

    public void validateNewLane(String lane) {
        if (lanes.containsKey(lane)) {
            throw new SessionError("already_exists", "Lane already exists: " + lane);
        }
    }

    public void validateTarget(String targetId) {
        if (targetId != null && !entriesById.containsKey(targetId)) {
            throw new SessionError("not_found", "Entry not found: " + targetId);
        }
    }

    public void validateUnusedId(String id) {
        if (usedIds.contains(id)) {
            throw new SessionError("already_exists", "Session id already exists: " + id);
        }
    }

    public void applyMutation(SessionMutation mutation) {
        long seq = switch (mutation) {
            case SessionMutation.EntryMutation entry -> entry.entry().seq();
            case SessionMutation.RecordMutation record -> record.record().seq();
            case SessionMutation.LaneMutation lane -> lane.seq();
            case SessionMutation.NameFact fact -> fact.seq();
            case SessionMutation.LabelFact fact -> fact.seq();
        };
        if (seq != sequence + 1) {
            invalid("has non-consecutive seq " + seq);
        }

        switch (mutation) {
            case SessionMutation.EntryMutation entryMutation -> {
                Entry entry = entryMutation.entry();
                if (usedIds.contains(entry.id())) {
                    invalid("contains duplicate id " + entry.id());
                }
                String lane = entryMutation.lane();
                if (lane != null) {
                    String leafId = lanes.get(lane);
                    if (leafId == null && !lanes.containsKey(lane)) {
                        invalid("references missing lane " + lane);
                    }
                    if (!java.util.Objects.equals(entry.parentId(), leafId)) {
                        invalid("does not chain to the lane leaf");
                    }
                }
                if (entry.parentId() != null && !entriesById.containsKey(entry.parentId())) {
                    invalid("references missing parent " + entry.parentId());
                }
                sequence = seq;
                usedIds.add(entry.id());
                entries.add(entry);
                entriesById.put(entry.id(), entry);
                if (lane != null) {
                    lanes.put(lane, entry.id());
                }
                log.add(new SessionTypes.LogItem.EntryLog(seq, entry));
                if (entry.type().equals("message")) {
                    messageCount++;
                }
            }
            case SessionMutation.RecordMutation recordMutation -> {
                LaneRecord record = recordMutation.record();
                if (!lanes.containsKey(record.lane())) {
                    invalid("references missing lane " + record.lane());
                }
                if (usedIds.contains(record.id())) {
                    invalid("contains duplicate id " + record.id());
                }
                sequence = seq;
                usedIds.add(record.id());
                records.add(record);
                if (record instanceof LaneRecord.OperationStarted started) {
                    Map<String, LaneRecord.OperationStarted> open = openOperationsByLane
                            .computeIfAbsent(record.lane(), ignored -> new LinkedHashMap<>());
                    open.put(started.id(), started);
                } else if (record instanceof LaneRecord.OperationFinished finished) {
                    Map<String, LaneRecord.OperationStarted> open = openOperationsByLane.get(record.lane());
                    if (open != null) {
                        open.remove(finished.runId());
                    }
                }
                log.add(new SessionTypes.LogItem.RecordLog(seq, record));
                if (record instanceof LaneRecord.UsageRecord usageRecord) {
                    Usage usage = usageRecord.usage();
                    cachedTokens += usage.cacheRead;
                    uncachedTokens += usage.input + usage.cacheWrite;
                    totalTokens += usage.totalTokens;
                    costTotal += usage.cost.total;
                }
            }
            case SessionMutation.LaneMutation laneMutation -> {
                if (laneMutation.leafId() != null && !entriesById.containsKey(laneMutation.leafId())) {
                    invalid("references missing lane target " + laneMutation.leafId());
                }
                sequence = seq;
                lanes.put(laneMutation.lane(), laneMutation.leafId());
                log.add(new SessionTypes.LogItem.LaneLog(seq, laneMutation.lane(), laneMutation.leafId()));
            }
            case SessionMutation.NameFact fact -> {
                sequence = seq;
                name = fact.name();
                log.add(new SessionTypes.LogItem.NameFact(seq, fact.name()));
            }
            case SessionMutation.LabelFact fact -> {
                if (!entriesById.containsKey(fact.targetId())) {
                    invalid("references missing label target " + fact.targetId());
                }
                sequence = seq;
                if (fact.label() == null) {
                    labels.remove(fact.targetId());
                } else {
                    labels.put(fact.targetId(), fact.label());
                }
                log.add(new SessionTypes.LogItem.LabelFact(seq, fact.targetId(), fact.label()));
            }
        }
    }

    public Entry getEntry(String id) {
        return entriesById.get(id);
    }

    public List<Entry> findEntries(SessionTypes.EntryQuery query) {
        assertValidLimit(query == null ? null : query.limit());
        assertValidCursor(query == null || query.cursor() == null ? null : query.cursor().afterSeq());
        SessionTypes.EntryQuery effective = query == null ? SessionTypes.EntryQuery.defaults() : query;
        List<Entry> results = new ArrayList<>();
        for (Entry entry : ordered(entries, effective.order())) {
            if (!matchesEntryQuery(entry, effective)) {
                continue;
            }
            results.add(entry);
            if (effective.limit() != null && results.size() == effective.limit()) {
                break;
            }
        }
        return results;
    }

    public List<Entry> findEntriesOnBranch(String start, SessionTypes.EntryQuery query) {
        SessionTypes.EntryQuery effective = query == null ? SessionTypes.EntryQuery.defaults() : query;
        List<Entry> walked = new ArrayList<>();
        for (Entry entry : walkToRoot(start, null, null)) {
            walked.add(entry);
        }
        List<Entry> results = new ArrayList<>();
        Iterable<Entry> source = effective.order() == SessionTypes.EntryOrder.OLDEST_FIRST
                ? reversed(walked)
                : walked;
        for (Entry entry : source) {
            if (!matchesEntryQuery(entry, effective)) {
                continue;
            }
            results.add(entry);
            if (effective.limit() != null && results.size() == effective.limit()) {
                break;
            }
        }
        return results;
    }

    public List<LaneRecord> findRecords(SessionTypes.RecordQuery query) {
        assertValidLimit(query == null ? null : query.limit());
        assertValidCursor(query == null ? null : query.afterSeq());
        SessionTypes.RecordQuery effective = query == null ? SessionTypes.RecordQuery.defaults() : query;
        List<LaneRecord> results = new ArrayList<>();
        for (LaneRecord record : ordered(records, effective.order())) {
            if (!matchesRecordQuery(record, effective)) {
                continue;
            }
            results.add(record);
            if (effective.limit() != null && results.size() == effective.limit()) {
                break;
            }
        }
        return results;
    }

    public List<LaneRecord.OperationStarted> findOpenOperations(String lane, Integer limit) {
        assertValidLimit(limit);
        Map<String, LaneRecord.OperationStarted> open = openOperationsByLane.get(lane);
        List<LaneRecord.OperationStarted> result = new ArrayList<>();
        if (open != null) {
            result.addAll(open.values());
            java.util.Collections.reverse(result);
        }
        return limit == null ? result : result.subList(0, Math.min(limit, result.size()));
    }

    public List<SessionTypes.LogItem> getLog(SessionTypes.LogOptions options) {
        assertValidLimit(options == null ? null : options.limit());
        assertValidCursor(options == null ? null : options.afterSeq());
        List<SessionTypes.LogItem> results = new ArrayList<>();
        for (SessionTypes.LogItem item : log) {
            if (options != null && options.afterSeq() != null && itemSeq(item) <= options.afterSeq()) {
                continue;
            }
            results.add(item);
            if (options != null && options.limit() != null && results.size() == options.limit()) {
                break;
            }
        }
        return results;
    }

    public String getName() {
        return name;
    }

    public String getLabel(String id) {
        return labels.get(id);
    }

    public SessionTypes.SessionStats getStats() {
        return new SessionTypes.SessionStats(messageCount, cachedTokens, uncachedTokens, totalTokens, costTotal);
    }

    public List<SessionMutation> createForkMutations(SessionTypes.ForkOptions options) {
        List<Entry> copiedEntries;
        List<SessionTypes.LanePointer> forkLanes;
        if ("tree".equals(options.scope())) {
            copiedEntries = findEntries(new SessionTypes.EntryQuery(null, null,
                    SessionTypes.EntryOrder.OLDEST_FIRST, null, null));
            forkLanes = getLanes();
        } else {
            String selectedEntryId = options.entryId() != null ? options.entryId() : requireLane("main");
            String targetId = null;
            if (selectedEntryId != null) {
                Entry entry = entriesById.get(selectedEntryId);
                if (entry == null || !"message".equals(entry.type())) {
                    throw new SessionError("invalid_fork_target",
                            "Fork target is not a message entry: " + selectedEntryId);
                }
                String position = options.position() != null
                        ? options.position()
                        : (options.entryId() == null ? "at" : "before");
                targetId = "at".equals(position) ? entry.id() : entry.parentId();
            }
            copiedEntries = targetId == null ? List.of()
                    : findEntriesOnBranch(targetId, new SessionTypes.EntryQuery(null, null,
                            SessionTypes.EntryOrder.OLDEST_FIRST, null, null));
            forkLanes = List.of(new SessionTypes.LanePointer("main", targetId));
        }

        List<SessionMutation> mutations = new ArrayList<>();
        long sequence = 1;
        for (Entry sourceEntry : copiedEntries) {
            mutations.add(new SessionMutation.EntryMutation(null, copyEntryWithSeq(sourceEntry, sequence++)));
        }
        for (SessionTypes.LanePointer pointer : forkLanes) {
            mutations.add(new SessionMutation.LaneMutation(sequence++, pointer.lane(), pointer.leafId()));
        }
        if (name != null) {
            mutations.add(new SessionMutation.NameFact(sequence++, name));
        }
        for (Entry entry : copiedEntries) {
            String label = labels.get(entry.id());
            if (label != null) {
                mutations.add(new SessionMutation.LabelFact(sequence++, entry.id(), label));
            }
        }
        return mutations;
    }

    private static Entry copyEntryWithSeq(Entry entry, long seq) {
        return switch (entry) {
            case Entry.MessageEntry message -> new Entry.MessageEntry(message.id(), seq, message.parentId(),
                    message.timestamp(), copyAgentMessage(message.message()), message.terminate());
            case Entry.ModelChangeEntry model -> new Entry.ModelChangeEntry(model.id(), seq, model.parentId(),
                    model.timestamp(), model.provider(), model.modelId());
            case Entry.ThinkingLevelEntry thinking -> new Entry.ThinkingLevelEntry(thinking.id(), seq,
                    thinking.parentId(), thinking.timestamp(), thinking.thinkingLevel());
            case Entry.ActiveToolsEntry tools -> new Entry.ActiveToolsEntry(tools.id(), seq, tools.parentId(),
                    tools.timestamp(), new ArrayList<>(tools.activeToolNames()));
            case Entry.CompactionEntry compaction -> new Entry.CompactionEntry(compaction.id(), seq,
                    compaction.parentId(), compaction.timestamp(), compaction.summary(),
                    copyAgentMessages(compaction.retainedTail()), compaction.tokensBefore(),
                    deepCopyJsonValue(compaction.details()), compaction.usage() == null ? null : compaction.usage().copy());
            case Entry.BranchSummaryEntry summary -> new Entry.BranchSummaryEntry(summary.id(), seq,
                    summary.parentId(), summary.timestamp(), summary.fromId(), summary.summary(),
                    deepCopyJsonValue(summary.details()), summary.usage() == null ? null : summary.usage().copy());
            case Entry.CustomEntry custom -> new Entry.CustomEntry(custom.id(), seq, custom.parentId(),
                    custom.timestamp(), custom.customType(), deepCopyJsonValue(custom.data()));
        };
    }

    private static List<AgentMessage> copyAgentMessages(List<AgentMessage> messages) {
        List<AgentMessage> copied = new ArrayList<>(messages.size());
        for (AgentMessage message : messages) {
            copied.add(copyAgentMessage(message));
        }
        return copied;
    }

    private static AgentMessage copyAgentMessage(AgentMessage message) {
        return switch (message) {
            case LlmMessage llm -> new LlmMessage(copyMessage(llm.message()));
            case BashExecutionMessage bash -> bash;
            case CustomMessage custom -> new CustomMessage(custom.customType(),
                    deepCopyJsonValue(custom.content()), custom.display(), deepCopyJsonValue(custom.details()),
                    custom.timestamp());
            case BranchSummaryMessage branch -> new BranchSummaryMessage(branch.summary(), branch.fromId(),
                    branch.timestamp());
            case CompactionSummaryMessage compaction -> new CompactionSummaryMessage(compaction.summary(),
                    compaction.tokensBefore(), compaction.timestamp());
        };
    }

    private static Message copyMessage(Message message) {
        return switch (message) {
            case UserMessage user -> new UserMessage(new ArrayList<>(user.content), user.timestamp());
            case AssistantMessage assistant -> assistant.copy();
            case ToolResultMessage tool -> new ToolResultMessage(tool.toolCallId, tool.toolName,
                    List.copyOf(tool.content), deepCopyJsonValue(tool.details),
                    tool.usage == null ? null : tool.usage.copy(), List.copyOf(tool.addedToolNames),
                    tool.isError, tool.timestamp);
        };
    }

    private static Object deepCopyJsonValue(Object value) {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof List<?> list) {
            List<Object> copied = new ArrayList<>(list.size());
            for (Object item : list) {
                copied.add(deepCopyJsonValue(item));
            }
            return copied;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copied = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copied.put(deepCopyJsonValue(entry.getKey()), deepCopyJsonValue(entry.getValue()));
            }
            return copied;
        }
        return value;
    }

    private static void invalid(String message) {
        throw new SessionError("invalid_entry", "Invalid session mutation: " + message);
    }

    private static void assertValidLimit(Integer limit) {
        if (limit != null && limit <= 0) {
            throw new SessionError("invalid_query", "limit must be a positive integer");
        }
    }

    private static void assertValidCursor(Long afterSeq) {
        if (afterSeq != null && afterSeq < 0) {
            throw new SessionError("invalid_query", "cursor sequence must be a non-negative integer");
        }
    }

    private static long itemSeq(SessionTypes.LogItem item) {
        return switch (item) {
            case SessionTypes.LogItem.EntryLog entry -> entry.seq();
            case SessionTypes.LogItem.RecordLog record -> record.seq();
            case SessionTypes.LogItem.LaneLog lane -> lane.seq();
            case SessionTypes.LogItem.NameFact fact -> fact.seq();
            case SessionTypes.LogItem.LabelFact fact -> fact.seq();
        };
    }

    private static <T> List<T> ordered(List<T> items, SessionTypes.EntryOrder order) {
        return order == SessionTypes.EntryOrder.OLDEST_FIRST ? items : reversed(items);
    }

    private static <T> List<T> reversed(List<T> items) {
        List<T> result = new ArrayList<>(items);
        java.util.Collections.reverse(result);
        return result;
    }

    private Iterable<Entry> walkToRoot(String start, String stopAtId, String stopAtType) {
        if (start == null) {
            return List.of();
        }
        List<Entry> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        Entry current = entriesById.get(start);
        if (current == null) {
            throw new SessionError("not_found", "Entry not found: " + start);
        }
        while (current != null) {
            if (visited.contains(current.id())) {
                throw new SessionError("invalid_entry", "Session branch contains a cycle at " + current.id());
            }
            visited.add(current.id());
            result.add(current);
            if (current.id().equals(stopAtId) || current.type().equals(stopAtType) || current.parentId() == null) {
                break;
            }
            String parentId = current.parentId();
            current = entriesById.get(parentId);
            if (current == null) {
                throw new SessionError("invalid_entry", "Entry not found: " + parentId);
            }
        }
        return result;
    }

    private boolean matchesEntryQuery(Entry entry, SessionTypes.EntryQuery query) {
        if (query.type() != null && !entry.type().equals(query.type())) {
            return false;
        }
        if (query.customType() != null && !(entry instanceof Entry.CustomEntry custom
                && custom.customType().equals(query.customType()))) {
            return false;
        }
        if (query.cursor() != null) {
            long seq = entry.seq();
            if (query.order() == SessionTypes.EntryOrder.OLDEST_FIRST) {
                if (seq <= query.cursor().afterSeq()) {
                    return false;
                }
            } else if (seq >= query.cursor().afterSeq()) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesRecordQuery(LaneRecord record, SessionTypes.RecordQuery query) {
        if (query.lane() != null && !record.lane().equals(query.lane())) {
            return false;
        }
        if (query.type() != null && !record.type().equals(query.type())) {
            return false;
        }
        if (query.runId() != null) {
            boolean matches = record instanceof LaneRecord.OperationStarted started
                    ? started.id().equals(query.runId())
                    : recordRunId(record) != null && recordRunId(record).equals(query.runId());
            if (!matches) {
                return false;
            }
        }
        if (query.operationKind() != null && (!(record instanceof LaneRecord.OperationStarted started)
                || started.intent() == null
                || intentKind(started.intent()) != query.operationKind())) {
            return false;
        }
        if (query.afterSeq() != null && record.seq() <= query.afterSeq()) {
            return false;
        }
        return true;
    }

    private static String recordRunId(LaneRecord record) {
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
}
