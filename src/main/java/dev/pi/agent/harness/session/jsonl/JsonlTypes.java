package dev.pi.agent.harness.session.jsonl;

import dev.pi.agent.harness.session.SessionTypes;

/** JSONL session metadata, create options, and v4 header. */
public final class JsonlTypes {

    private JsonlTypes() {
    }

    public record JsonlSessionMetadata(
            String id,
            long createdAt,
            String cwd,
            String path,
            long modifiedAt,
            int sourceFormat,
            String parentSessionId,
            String legacyParentSessionPath,
            Object metadata) {

        public static JsonlSessionMetadata of(String id, long createdAt, String cwd, String path, long modifiedAt) {
            return new JsonlSessionMetadata(id, createdAt, cwd, path, modifiedAt, 4, null, null, null);
        }
    }

    public record JsonlSessionCreateOptions(String cwd, String id, String parentSessionId, Object metadata) {
        public JsonlSessionCreateOptions(String cwd) {
            this(cwd, null, null, null);
        }
    }

    public record JsonlSessionListOptions(String cwd) {
        public JsonlSessionListOptions() {
            this(null);
        }
    }

    public record JsonlV4Header(String kind, int version, String id, long createdAt, String cwd,
            String parentSessionId, String legacyParentSessionPath, Object metadata) {

        public static JsonlV4Header of(String id, long createdAt, String cwd) {
            return new JsonlV4Header("header", 4, id, createdAt, cwd, null, null, null);
        }
    }

    public record JsonlSessionRepoOptions(dev.pi.agent.harness.ExecutionEnv fs, java.nio.file.Path sessionsRoot) {
    }
}
