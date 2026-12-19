package dev.pi.agent.harness.session;

import java.util.List;

/** Port of session/types.ts SessionStorage. */
public interface SessionStorage<M> {

    M getMetadata();

    List<SessionTypes.LanePointer> getLanes();

    void createLane(String lane, String at);

    void moveLane(String lane, String to);

    Entry appendEntry(Entry provisioned, String lane);

    LaneRecord appendRecord(LaneRecord provisioned);

    Entry getEntry(String id);

    List<Entry> findEntries(SessionTypes.EntryQuery query);

    List<Entry> findEntriesOnBranch(String start, SessionTypes.EntryQuery query);

    List<LaneRecord> findRecords(SessionTypes.RecordQuery query);

    List<LaneRecord.OperationStarted> findOpenOperations(String lane, Integer limit);

    List<SessionTypes.LogItem> getLog(SessionTypes.LogOptions options);

    String getName();

    void setName(String name);

    String getLabel(String id);

    void setLabel(String id, String label);

    SessionTypes.SessionStats getStats();
}
