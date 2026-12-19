package dev.pi.agent.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Filesystem and shell capability used by the harness (port of harness
 * types.ts FileSystem + Shell, synchronous variant). Implementations must
 * encode failures in {@link Result} instead of throwing, so loaders can
 * degrade to diagnostics.
 */
public interface ExecutionEnv {

    /** Current working directory for relative paths. */
    Path cwd();

    Result<String, String> readTextFile(Path path);

    Result<Void, String> writeFile(Path path, String content);

    Result<Void, String> appendFile(Path path, String content);

    Result<Void, String> renameFile(Path source, Path destination);

    Result<FileInfo, String> fileInfo(Path path);

    Result<List<FileInfo>, String> listDir(Path path);

    Result<Path, String> canonicalPath(Path path);

    Result<Boolean, String> exists(Path path);

    Result<Void, String> createDir(Path path);

    Result<Void, String> remove(Path path, boolean recursive);

    Result<Path, String> createTempDir(String prefix);

    /** Executes a shell command in {@link #cwd()} and captures combined output. */
    Result<ExecResult, String> exec(String command, Long timeoutSeconds);

    /** Metadata for one filesystem object. */
    record FileInfo(String name, Path path, FileKind kind, long size, long mtimeMs) {
        public enum FileKind { FILE, DIRECTORY, SYMLINK, OTHER }
    }

    /** Shell execution outcome. */
    record ExecResult(String stdout, String stderr, int exitCode) {
    }

    /** Best-effort resource release; never throws. */
    default void cleanup() {
    }

    /**
     * Local-filesystem implementation (port of env/nodejs.ts essentials).
     * Shell commands run through {@code cmd /c} on Windows and {@code bash -c}
     * elsewhere, mirroring the coding-agent bash tool.
     */
    final class Local implements ExecutionEnv {

        private final Path cwd;

        public Local(Path cwd) {
            this.cwd = cwd.toAbsolutePath().normalize();
        }

        @Override
        public Path cwd() {
            return cwd;
        }

        @Override
        public Result<String, String> readTextFile(Path path) {
            try {
                return Result.ok(Files.readString(resolve(path), StandardCharsets.UTF_8));
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Void, String> writeFile(Path path, String content) {
            try {
                Path resolved = resolve(path);
                if (resolved.getParent() != null) {
                    Files.createDirectories(resolved.getParent());
                }
                Files.writeString(resolved, content, StandardCharsets.UTF_8);
                return Result.ok(null);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Void, String> appendFile(Path path, String content) {
            try {
                Path resolved = resolve(path);
                if (resolved.getParent() != null) {
                    Files.createDirectories(resolved.getParent());
                }
                Files.writeString(resolved, content, StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                return Result.ok(null);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Void, String> renameFile(Path source, Path destination) {
            try {
                Files.move(resolve(source), resolve(destination), StandardCopyOption.REPLACE_EXISTING);
                return Result.ok(null);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<FileInfo, String> fileInfo(Path path) {
            Path resolved = resolve(path);
            try {
                BasicFileAttributes attributes = Files.readAttributes(resolved, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                return Result.ok(toInfo(resolved, attributes));
            } catch (IOException e) {
                return Result.err("not_found: " + e.getMessage());
            }
        }

        @Override
        public Result<List<FileInfo>, String> listDir(Path path) {
            try {
                List<FileInfo> entries = new ArrayList<>(
                        Files.list(resolve(path)).map(this::infoOrNull).filter(java.util.Objects::nonNull).toList());
                entries.sort(Comparator.comparing(entry -> entry.name()));
                return Result.ok(entries);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Path, String> canonicalPath(Path path) {
            try {
                return Result.ok(resolve(path).toRealPath());
            } catch (IOException e) {
                return Result.err("not_found: " + e.getMessage());
            }
        }

        @Override
        public Result<Boolean, String> exists(Path path) {
            return Result.ok(Files.exists(resolve(path), LinkOption.NOFOLLOW_LINKS));
        }

        @Override
        public Result<Void, String> createDir(Path path) {
            try {
                Files.createDirectories(resolve(path));
                return Result.ok(null);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Void, String> remove(Path path, boolean recursive) {
            try {
                Path resolved = resolve(path);
                if (recursive) {
                    Files.walk(resolved)
                            .sorted(Comparator.reverseOrder())
                            .forEach(p -> {
                                try {
                                    Files.delete(p);
                                } catch (IOException ignored) {
                                    // Best-effort recursive removal.
                                }
                            });
                } else {
                    Files.delete(resolved);
                }
                return Result.ok(null);
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<Path, String> createTempDir(String prefix) {
            try {
                return Result.ok(Files.createTempDirectory(prefix == null ? "tmp-" : prefix));
            } catch (IOException e) {
                return Result.err(e.getMessage());
            }
        }

        @Override
        public Result<ExecResult, String> exec(String command, Long timeoutSeconds) {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            try {
                ProcessBuilder builder = new ProcessBuilder(windows
                        ? new String[] { "cmd", "/c", command }
                        : new String[] { "bash", "-c", command });
                builder.directory(cwd.toFile());
                builder.redirectErrorStream(false);
                Process process = builder.start();
                boolean finished;
                if (timeoutSeconds == null) {
                    process.waitFor();
                    finished = true;
                } else {
                    finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                }
                if (!finished) {
                    process.toHandle().destroyForcibly();
                    return Result.err("timeout");
                }
                String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                return Result.ok(new ExecResult(stdout, stderr, process.exitValue()));
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return Result.err(e.getMessage());
            }
        }

        private Path resolve(Path path) {
            return path.isAbsolute() ? path.normalize() : cwd.resolve(path).normalize();
        }

        private FileInfo infoOrNull(Path path) {
            try {
                return toInfo(path, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
            } catch (IOException e) {
                return null;
            }
        }

        private static FileInfo toInfo(Path path, BasicFileAttributes attributes) {
            FileInfo.FileKind kind = attributes.isSymbolicLink() ? FileInfo.FileKind.SYMLINK
                    : attributes.isDirectory() ? FileInfo.FileKind.DIRECTORY
                    : attributes.isRegularFile() ? FileInfo.FileKind.FILE
                    : FileInfo.FileKind.OTHER;
            return new FileInfo(path.getFileName().toString(), path, kind, attributes.size(),
                    attributes.lastModifiedTime().toMillis());
        }
    }
}
