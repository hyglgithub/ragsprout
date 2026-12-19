package dev.pi.agent.harness.session;

import java.util.List;

/** Shared query, metadata, and stats types (port of session/types.ts tail). */
public final class SessionTypes {

    private SessionTypes() {
    }

    public enum EntryOrder { NEWEST_FIRST, OLDEST_FIRST }

    public record EntryCursor(long afterSeq) {
    }

    public record EntryQuery(String type, String customType, EntryOrder order,
            Integer limit, EntryCursor cursor) {
        public EntryQuery() {
            this(null, null, EntryOrder.NEWEST_FIRST, null, null);
        }

        public static EntryQuery defaults() {
            return new EntryQuery();
        }
    }

    public record BranchBounds(String start, String stopAtType, String stopAtId) {
    }

    public record RecordQuery(String lane, String type, String runId,
            LaneRecord.OperationKind operationKind, Long afterSeq,
            EntryOrder order, Integer limit) {
        public RecordQuery() {
            this(null, null, null, null, null, EntryOrder.NEWEST_FIRST, null);
        }

        public static RecordQuery defaults() {
            return new RecordQuery();
        }
    }

    public record SessionMetadata(String id, long createdAt, String parentSessionId) {
    }

    public record SessionCreateOptions(String id, String parentSessionId) {
        public SessionCreateOptions() {
            this(null, null);
        }
    }

    public record SessionStats(long messageCount, long cachedTokens, long uncachedTokens,
            long totalTokens, double costTotal) {
        public static SessionStats empty() {
            return new SessionStats(0, 0, 0, 0, 0);
        }
    }

    public record LanePointer(String lane, String leafId) {
    }

    public sealed interface LogItem {
        record EntryLog(long seq, Entry entry) implements LogItem {
        }

        record RecordLog(long seq, LaneRecord record) implements LogItem {
        }

        record LaneLog(long seq, String lane, String leafId) implements LogItem {
        }

        record NameFact(long seq, String name) implements LogItem {
        }

        record LabelFact(long seq, String targetId, String label) implements LogItem {
        }
    }

    public record LogOptions(Long afterSeq, Integer limit) {
    }

    public record ForkOptions(String scope, String entryId, String position) {
        public static ForkOptions tree() {
            return new ForkOptions("tree", null, null);
        }

        public static ForkOptions branch(String entryId, String position) {
            return new ForkOptions("branch", entryId, position);
        }
    }

    @FunctionalInterface
    public interface IdGenerator {
        String next();
    }

    /** Best-effort deep equality for JSON-ish values in maps/lists. */
    public static boolean deepEquals(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof List<?> leftList && right instanceof List<?> rightList) {
            if (leftList.size() != rightList.size()) {
                return false;
            }
            for (int i = 0; i < leftList.size(); i++) {
                if (!deepEquals(leftList.get(i), rightList.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof java.util.Map<?, ?> leftMap && right instanceof java.util.Map<?, ?> rightMap) {
            if (!leftMap.keySet().equals(rightMap.keySet())) {
                return false;
            }
            for (Object key : leftMap.keySet()) {
                if (!deepEquals(leftMap.get(key), rightMap.get(key))) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }
}
