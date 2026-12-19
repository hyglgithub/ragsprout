package dev.pi.agent.harness.session.jsonl;

import dev.pi.agent.harness.ExecutionEnv;
import dev.pi.agent.harness.Result;
import dev.pi.agent.harness.session.SessionError;
import dev.pi.agent.harness.session.SessionTypes;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Filesystem JSONL session repository (port of jsonl/repo.ts).
 *
 * <p>Stores sessions under {@code sessionsRoot/--encoded-cwd--/}, one
 * timestamped {@code .jsonl} file per session.</p>
 */
public class JsonlSessionRepo {

    private static final Pattern SESSION_ID_PATTERN =
            Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?$");

    private final ExecutionEnv fs;
    private final Path sessionsRoot;
    private final Set<String> activeCreateDestinations = new HashSet<>();

    public JsonlSessionRepo(ExecutionEnv fs, Path sessionsRoot) {
        this.fs = fs;
        this.sessionsRoot = sessionsRoot.toAbsolutePath().normalize();
    }

    public JsonlSessionStorage create(JsonlTypes.JsonlSessionCreateOptions options) {
        String id = options.id() != null ? options.id() : UUID.randomUUID().toString();
        validateSessionId(id);
        String cwd = Path.of(options.cwd()).toAbsolutePath().normalize().toString();
        String key = cwd + "\u0000" + id;
        synchronized (activeCreateDestinations) {
            if (activeCreateDestinations.contains(key)) {
                throw new SessionError("already_exists", "Session already exists: " + id);
            }
            activeCreateDestinations.add(key);
        }
        try {
            if (sessionIdExists(id, cwd)) {
                throw new SessionError("already_exists", "Session already exists: " + id);
            }
            long createdAt = System.currentTimeMillis();
            Path directory = sessionDirectory(cwd);
            fs.createDir(directory);
            Path path = directory.resolve(sessionFileName(createdAt, id));
            JsonlTypes.JsonlV4Header header = new JsonlTypes.JsonlV4Header(
                    "header", 4, id, createdAt, cwd,
                    options.parentSessionId(), null, options.metadata());
            return JsonlSessionStorage.create(fs, path, header);
        } finally {
            synchronized (activeCreateDestinations) {
                activeCreateDestinations.remove(cwd + "\u0000" + id);
            }
        }
    }

    public JsonlSessionStorage open(JsonlTypes.JsonlSessionMetadata metadata) {
        Path path = Path.of(metadata.path());
        if (!fs.exists(path).isOk() || !fs.exists(path).getOrThrow()) {
            throw new SessionError("not_found", "Session not found: " + metadata.id());
        }
        JsonlSessionStorage storage = JsonlSessionStorage.load(fs, path);
        if (!storage.getMetadata().id().equals(metadata.id())) {
            throw new SessionError("invalid_entry", "Session id does not match header: " + metadata.id());
        }
        return storage;
    }

    public JsonlSessionStorage fork(JsonlTypes.JsonlSessionMetadata source,
            SessionTypes.ForkOptions options, JsonlTypes.JsonlSessionCreateOptions createOptions) {
        JsonlSessionStorage sourceStorage = open(source);
        String id = createOptions.id() != null ? createOptions.id() : UUID.randomUUID().toString();
        validateSessionId(id);
        String cwd = Path.of(createOptions.cwd()).toAbsolutePath().normalize().toString();
        String key = cwd + "\u0000" + id;
        synchronized (activeCreateDestinations) {
            if (activeCreateDestinations.contains(key)) {
                throw new SessionError("already_exists", "Session already exists: " + id);
            }
            activeCreateDestinations.add(key);
        }
        try {
            if (sessionIdExists(id, cwd)) {
                throw new SessionError("already_exists", "Session already exists: " + id);
            }
            long createdAt = System.currentTimeMillis();
            Path directory = sessionDirectory(cwd);
            fs.createDir(directory);
            Path path = directory.resolve(sessionFileName(createdAt, id));
            JsonlTypes.JsonlV4Header header = new JsonlTypes.JsonlV4Header(
                    "header", 4, id, createdAt, cwd,
                    createOptions.parentSessionId() != null ? createOptions.parentSessionId() : source.id(),
                    null, createOptions.metadata());
            return sourceStorage.fork(path, header, options == null ? SessionTypes.ForkOptions.tree() : options);
        } finally {
            synchronized (activeCreateDestinations) {
                activeCreateDestinations.remove(cwd + "\u0000" + id);
            }
        }
    }

    public List<JsonlTypes.JsonlSessionMetadata> list(JsonlTypes.JsonlSessionListOptions options) {
        List<JsonlTypes.JsonlSessionMetadata> metadata = new ArrayList<>();
        List<Path> directories = new ArrayList<>();
        if (options.cwd() != null) {
            Path directory = sessionDirectory(Path.of(options.cwd()).toAbsolutePath().normalize().toString());
            if (exists(directory)) {
                directories.add(directory);
            }
        } else if (exists(sessionsRoot)) {
            for (ExecutionEnv.FileInfo info : listDir(sessionsRoot)) {
                if (info.kind() != ExecutionEnv.FileInfo.FileKind.FILE) {
                    directories.add(info.path());
                }
            }
        }

        for (Path directory : directories) {
            for (ExecutionEnv.FileInfo info : listDir(directory)) {
                if (info.kind() == ExecutionEnv.FileInfo.FileKind.DIRECTORY || !info.name().endsWith(".jsonl")) {
                    continue;
                }
                String content = fs.readTextFile(info.path()).getOrThrow();
                String firstLine = content.lines().findFirst().orElse("");
                if (firstLine.isEmpty()) {
                    continue;
                }
                try {
                    JsonlTypes.JsonlV4Header header = JsonlCodec.parseHeader(firstLine);
                    metadata.add(JsonlCodec.metadataFromHeader(header, info.path().toString(), info.mtimeMs()));
                } catch (JsonlDecodeError ignored) {
                    // Invalid header lines are skipped during listing.
                }
            }
        }
        metadata.sort(Comparator.comparingLong(JsonlTypes.JsonlSessionMetadata::modifiedAt).reversed());
        return metadata;
    }

    public void delete(JsonlTypes.JsonlSessionMetadata metadata) {
        Path path = Path.of(metadata.path());
        fileResult(fs.remove(path, false), "Failed to delete session " + path);
    }

    private boolean sessionIdExists(String id, String cwd) {
        Path directory = sessionDirectory(cwd);
        if (!exists(directory)) {
            return false;
        }
        String suffix = "_" + id + ".jsonl";
        for (ExecutionEnv.FileInfo info : listDir(directory)) {
            if (info.kind() != ExecutionEnv.FileInfo.FileKind.DIRECTORY && info.name().endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private Path sessionDirectory(String cwd) {
        return sessionsRoot.resolve(jsonlSessionDirectoryName(cwd));
    }

    private static String jsonlSessionDirectoryName(String cwd) {
        return "--" + cwd.replaceAll("^[/\\\\]+", "").replaceAll("[/\\\\:]", "-") + "--";
    }

    private static String sessionFileName(long createdAt, String id) {
        String timestamp = Instant.ofEpochMilli(createdAt).toString().replace(":", "-").replace(".", "-");
        return timestamp + "_" + id + ".jsonl";
    }

    private static void validateSessionId(String id) {
        if (id == null || id.isEmpty() || !SESSION_ID_PATTERN.matcher(id).matches()) {
            throw new SessionError("invalid_payload",
                    "Session id must be non-empty, contain only alphanumeric characters, '-', '_', and '.', and start and end with an alphanumeric character");
        }
    }

    private boolean exists(Path path) {
        return fs.exists(path).getOrThrow();
    }

    private List<ExecutionEnv.FileInfo> listDir(Path path) {
        return fs.listDir(path).getOrThrow();
    }

    private static void fileResult(Result<Void, String> result, String message) {
        if (result instanceof Result.Err<?, ?> error) {
            throw new SessionError("storage", message + ": " + error.error());
        }
    }
}
