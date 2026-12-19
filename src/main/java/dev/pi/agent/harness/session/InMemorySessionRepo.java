package dev.pi.agent.harness.session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Port of session/memory.ts InMemorySessionRepo. */
public final class InMemorySessionRepo {

    private final Map<String, InMemorySessionStorage> sessions = new LinkedHashMap<>();

    public Session<SessionTypes.SessionMetadata> create(SessionTypes.SessionCreateOptions options) {
        SessionTypes.SessionCreateOptions effective = options == null ? new SessionTypes.SessionCreateOptions() : options;
        String id = effective.id() == null ? UUID.randomUUID().toString() : effective.id();
        if (sessions.containsKey(id)) {
            throw new SessionError("already_exists", "Session already exists: " + id);
        }
        SessionTypes.SessionMetadata metadata = new SessionTypes.SessionMetadata(id, System.currentTimeMillis(),
                effective.parentSessionId());
        InMemorySessionStorage storage = new InMemorySessionStorage(metadata);
        sessions.put(id, storage);
        return new Session<>(storage);
    }

    public Session<SessionTypes.SessionMetadata> open(SessionTypes.SessionMetadata metadata) {
        return new Session<>(requireStorage(metadata.id()));
    }

    public List<SessionTypes.SessionMetadata> list() {
        List<SessionTypes.SessionMetadata> result = new ArrayList<>();
        for (InMemorySessionStorage storage : sessions.values()) {
            result.add(storage.getMetadata());
        }
        return result;
    }

    public void delete(SessionTypes.SessionMetadata metadata) {
        sessions.remove(metadata.id());
    }

    public Session<SessionTypes.SessionMetadata> fork(SessionTypes.SessionMetadata source,
            SessionTypes.ForkOptions options) {
        return fork(source, options, new SessionTypes.SessionCreateOptions());
    }

    public Session<SessionTypes.SessionMetadata> fork(SessionTypes.SessionMetadata source,
            SessionTypes.ForkOptions options, SessionTypes.SessionCreateOptions createOptions) {
        InMemorySessionStorage sourceStorage = requireStorage(source.id());
        SessionTypes.ForkOptions effective = options == null ? SessionTypes.ForkOptions.tree() : options;
        SessionTypes.SessionCreateOptions effectiveCreate = createOptions == null
                ? new SessionTypes.SessionCreateOptions()
                : createOptions;
        String id = effectiveCreate.id() == null ? UUID.randomUUID().toString() : effectiveCreate.id();
        if (sessions.containsKey(id)) {
            throw new SessionError("already_exists", "Session already exists: " + id);
        }
        String parentSessionId = effectiveCreate.parentSessionId() == null
                ? source.id()
                : effectiveCreate.parentSessionId();
        SessionTypes.SessionMetadata metadata = new SessionTypes.SessionMetadata(id, System.currentTimeMillis(),
                parentSessionId);
        InMemorySessionStorage storage = sourceStorage.fork(metadata, effective);
        sessions.put(id, storage);
        return new Session<>(storage);
    }

    private InMemorySessionStorage requireStorage(String id) {
        InMemorySessionStorage storage = sessions.get(id);
        if (storage == null) {
            throw new SessionError("not_found", "Session not found: " + id);
        }
        return storage;
    }
}
