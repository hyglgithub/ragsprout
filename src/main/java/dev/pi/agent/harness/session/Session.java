package dev.pi.agent.harness.session;

import dev.pi.agent.AgentMessage;

import java.util.List;
import java.util.UUID;

/**
 * High-level session facade over {@link SessionStorage} (port of
 * session/session.ts).
 */
public final class Session<M> implements SessionTree {

    private final SessionStorage<M> storage;
    private final SessionTypes.IdGenerator idGenerator;

    public Session(SessionStorage<M> storage) {
        this(storage, () -> UUID.randomUUID().toString());
    }

    public Session(SessionStorage<M> storage, SessionTypes.IdGenerator idGenerator) {
        this.storage = storage;
        this.idGenerator = idGenerator;
    }

    public M getMetadata() {
        return storage.getMetadata();
    }

    public SessionTree view(String lane) {
        if ("main".equals(lane)) {
            return this;
        }
        return new LaneView(lane);
    }

    @Override
    public String getLeafId() {
        return getLeafIdForLane("main");
    }

    @Override
    public Entry getEntry(String id) {
        return storage.getEntry(id);
    }

    @Override
    public SessionTypes.SessionStats getStats() {
        return storage.getStats();
    }

    @Override
    public String getName() {
        return storage.getName();
    }

    @Override
    public void setName(String name) {
        storage.setName(name);
    }

    @Override
    public String getLabel(String targetId) {
        return storage.getLabel(targetId);
    }

    @Override
    public void setLabel(String targetId, String label) {
        storage.setLabel(targetId, label);
    }

    @Override
    public List<Entry> findEntries(SessionTypes.EntryQuery query) {
        return queryEntries(query, null);
    }

    @Override
    public Entry findEntry(SessionTypes.EntryQuery query) {
        List<Entry> entries = queryEntries(query, 1);
        return entries.isEmpty() ? null : entries.get(0);
    }

    @Override
    public List<Entry> findEntriesOnBranch(SessionTypes.EntryQuery query, String start) {
        return queryBranchEntries("main", query, start, null);
    }

    @Override
    public Entry findEntryOnBranch(SessionTypes.EntryQuery query, String start) {
        List<Entry> entries = queryBranchEntries("main", query, start, 1);
        return entries.isEmpty() ? null : entries.get(0);
    }

    @Override
    public String appendMessage(AgentMessage message) {
        return appendMessageToLane("main", message);
    }

    @Override
    public String appendCustomEntry(String customType, Object data) {
        return appendCustomEntryToLane("main", customType, data);
    }

    public List<SessionTypes.LanePointer> getLanes() {
        return storage.getLanes();
    }

    public void createLane(String lane, String at) {
        storage.createLane(lane, at);
    }

    public void moveLane(String lane, String to) {
        storage.moveLane(lane, to);
    }

    public Entry appendEntry(Entry provisioned, String lane) {
        return storage.appendEntry(provisioned, lane);
    }

    public LaneRecord appendRecord(LaneRecord provisioned) {
        return storage.appendRecord(provisioned);
    }

    public List<LaneRecord> findRecords(SessionTypes.RecordQuery query) {
        return queryRecords(query);
    }

    public List<LaneRecord.OperationStarted> findOpenOperations(String lane, Integer limit) {
        assertValidLimit(limit);
        return storage.findOpenOperations(lane, limit);
    }

    public List<SessionTypes.LogItem> getLog(SessionTypes.LogOptions options) {
        return queryLog(options);
    }

    private String getLeafIdForLane(String lane) {
        for (SessionTypes.LanePointer pointer : getLanes()) {
            if (pointer.lane().equals(lane)) {
                return pointer.leafId();
            }
        }
        throw new SessionError("invalid_lane", "Lane not found: " + lane);
    }

    private List<Entry> queryEntries(SessionTypes.EntryQuery query, Integer resultLimit) {
        SessionTypes.EntryQuery effective = query == null ? SessionTypes.EntryQuery.defaults() : query;
        assertValidLimit(effective.limit());
        assertValidCursor(effective.cursor() == null ? null : effective.cursor().afterSeq());
        if (resultLimit == null || resultLimit.equals(effective.limit())) {
            return storage.findEntries(effective);
        }
        return storage.findEntries(withLimit(effective, resultLimit));
    }

    private List<Entry> queryBranchEntries(String defaultLane, SessionTypes.EntryQuery query, String start,
            Integer resultLimit) {
        SessionTypes.EntryQuery effective = query == null ? SessionTypes.EntryQuery.defaults() : query;
        assertValidLimit(effective.limit());
        assertValidCursor(effective.cursor() == null ? null : effective.cursor().afterSeq());
        String actualStart = start == null ? getLeafIdForLane(defaultLane) : start;
        if (actualStart == null) {
            return List.of();
        }
        if (resultLimit == null || resultLimit.equals(effective.limit())) {
            return storage.findEntriesOnBranch(actualStart, effective);
        }
        return storage.findEntriesOnBranch(actualStart, withLimit(effective, resultLimit));
    }

    private List<LaneRecord> queryRecords(SessionTypes.RecordQuery query) {
        SessionTypes.RecordQuery effective = query == null ? SessionTypes.RecordQuery.defaults() : query;
        assertValidLimit(effective.limit());
        assertValidCursor(effective.afterSeq());
        if (effective.operationKind() != null && !"operation_started".equals(effective.type())) {
            throw new SessionError("invalid_query", "operationKind requires type \"operation_started\"");
        }
        return storage.findRecords(effective);
    }

    private List<SessionTypes.LogItem> queryLog(SessionTypes.LogOptions options) {
        assertValidLimit(options == null ? null : options.limit());
        assertValidCursor(options == null ? null : options.afterSeq());
        return storage.getLog(options);
    }

    private String appendMessageToLane(String lane, AgentMessage message) {
        Entry entry = storage.appendEntry(
                new Entry.MessageEntry(idGenerator.next(), 0, null, 0, message, false), lane);
        return entry.id();
    }

    private String appendCustomEntryToLane(String lane, String customType, Object data) {
        Entry entry = storage.appendEntry(
                new Entry.CustomEntry(idGenerator.next(), 0, null, 0, customType, data), lane);
        return entry.id();
    }

    private static SessionTypes.EntryQuery withLimit(SessionTypes.EntryQuery query, int limit) {
        return new SessionTypes.EntryQuery(query.type(), query.customType(), query.order(), limit, query.cursor());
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

    private final class LaneView implements SessionTree {
        private final String lane;

        private LaneView(String lane) {
            this.lane = lane;
        }

        @Override
        public String getLeafId() {
            return getLeafIdForLane(lane);
        }

        @Override
        public Entry getEntry(String id) {
            return Session.this.getEntry(id);
        }

        @Override
        public SessionTypes.SessionStats getStats() {
            return Session.this.getStats();
        }

        @Override
        public String getName() {
            return Session.this.getName();
        }

        @Override
        public void setName(String name) {
            Session.this.setName(name);
        }

        @Override
        public String getLabel(String targetId) {
            return Session.this.getLabel(targetId);
        }

        @Override
        public void setLabel(String targetId, String label) {
            Session.this.setLabel(targetId, label);
        }

        @Override
        public List<Entry> findEntries(SessionTypes.EntryQuery query) {
            return queryEntries(query, null);
        }

        @Override
        public Entry findEntry(SessionTypes.EntryQuery query) {
            List<Entry> entries = queryEntries(query, 1);
            return entries.isEmpty() ? null : entries.get(0);
        }

        @Override
        public List<Entry> findEntriesOnBranch(SessionTypes.EntryQuery query, String start) {
            return queryBranchEntries(lane, query, start, null);
        }

        @Override
        public Entry findEntryOnBranch(SessionTypes.EntryQuery query, String start) {
            List<Entry> entries = queryBranchEntries(lane, query, start, 1);
            return entries.isEmpty() ? null : entries.get(0);
        }

        @Override
        public String appendMessage(AgentMessage message) {
            return appendMessageToLane(lane, message);
        }

        @Override
        public String appendCustomEntry(String customType, Object data) {
            return appendCustomEntryToLane(lane, customType, data);
        }
    }
}
