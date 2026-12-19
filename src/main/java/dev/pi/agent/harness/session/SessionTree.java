package dev.pi.agent.harness.session;

import dev.pi.agent.AgentMessage;

import java.util.List;

/** Port of session/types.ts SessionTree. */
public interface SessionTree {

    String getLeafId();

    Entry getEntry(String id);

    SessionTypes.SessionStats getStats();

    String getName();

    void setName(String name);

    String getLabel(String targetId);

    void setLabel(String targetId, String label);

    List<Entry> findEntries(SessionTypes.EntryQuery query);

    Entry findEntry(SessionTypes.EntryQuery query);

    List<Entry> findEntriesOnBranch(SessionTypes.EntryQuery query, String start);

    Entry findEntryOnBranch(SessionTypes.EntryQuery query, String start);

    String appendMessage(AgentMessage message);

    String appendCustomEntry(String customType, Object data);
}
