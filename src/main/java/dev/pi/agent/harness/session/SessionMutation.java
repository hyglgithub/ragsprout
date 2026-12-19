package dev.pi.agent.harness.session;

/** Port of session/state.ts SessionMutation. */
public sealed interface SessionMutation {

    record EntryMutation(String lane, Entry entry) implements SessionMutation {
    }

    record RecordMutation(LaneRecord record) implements SessionMutation {
    }

    record LaneMutation(long seq, String lane, String leafId) implements SessionMutation {
    }

    record NameFact(long seq, String name) implements SessionMutation {
    }

    record LabelFact(long seq, String targetId, String label) implements SessionMutation {
    }
}
