package dev.pi.agent.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Skill discovery and validation (port of harness skills.ts).
 *
 * <p>Traverses directories recursively, loads {@code SKILL.md} files, loads
 * direct root {@code .md} files carrying skill frontmatter, honors
 * {@code .gitignore}/{@code .ignore}/{@code .fdignore} files, and reports
 * invalid declared skills as warnings instead of failing the whole load.</p>
 */
public final class Skills {

    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_DESCRIPTION_LENGTH = 1024;
    private static final List<String> IGNORE_FILE_NAMES = List.of(".gitignore", ".ignore", ".fdignore");
    private static final Pattern VALID_NAME = Pattern.compile("^[a-z0-9-]+$");

    /** Warning produced while loading skills. */
    public record Diagnostic(String code, String message, String path) {
    }

    /** Loaded skills plus load-time warnings. */
    public record LoadResult(List<Skill> skills, List<Diagnostic> diagnostics) {
    }

    private Skills() {
    }

    /** Formats a skill invocation prompt with optional additional instructions. */
    public static String formatInvocation(Skill skill, String additionalInstructions) {
        String block = "<skill name=\"" + skill.name() + "\" location=\"" + skill.filePath() + "\">\n"
                + "References are relative to " + dirname(skill.filePath()) + ".\n\n"
                + skill.content() + "\n</skill>";
        return additionalInstructions != null && !additionalInstructions.isBlank()
                ? block + "\n\n" + additionalInstructions
                : block;
    }

    public static LoadResult load(Path... dirs) {
        List<Skill> skills = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) {
                continue; // Missing input directories are skipped.
            }
            loadDir(dir.toAbsolutePath().normalize(), true, new IgnoreMatcher(),
                    dir.toAbsolutePath().normalize(), skills, diagnostics);
        }
        return new LoadResult(skills, diagnostics);
    }

    private static void loadDir(Path dir, boolean includeRootFiles, IgnoreMatcher ignore, Path root,
            List<Skill> skills, List<Diagnostic> diagnostics) {
        List<Path> entries;
        try {
            entries = new ArrayList<>(Files.list(dir).toList());
        } catch (IOException e) {
            diagnostics.add(new Diagnostic("list_failed", e.getMessage(), dir.toString()));
            return;
        }

        addIgnoreRules(dir, root, ignore, diagnostics);

        // Declared SKILL.md wins per directory and stops its traversal.
        for (Path entry : entries) {
            if (!entry.getFileName().toString().equals("SKILL.md") || !Files.isRegularFile(entry)) {
                continue;
            }
            if (ignore.ignores(relative(root, entry), false)) {
                continue;
            }
            loadFromFile(entry, dir.getFileName().toString(), true, skills, diagnostics);
            return;
        }

        entries.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (name.startsWith(".") || name.equals("node_modules")) {
                continue;
            }
            boolean isDirectory = Files.isDirectory(entry);
            String relative = relative(root, entry);
            if (ignore.ignores(relative, isDirectory)) {
                continue;
            }
            if (isDirectory) {
                loadDir(entry, false, ignore, root, skills, diagnostics);
            } else if (includeRootFiles && name.endsWith(".md")) {
                loadFromFile(entry, dir.getFileName().toString(), false, skills, diagnostics);
            }
        }
    }

    private static void loadFromFile(Path file, String parentDirName, boolean isDeclaredSkill,
            List<Skill> skills, List<Diagnostic> diagnostics) {
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            diagnostics.add(new Diagnostic("read_failed", e.getMessage(), file.toString()));
            return;
        }

        Frontmatter.Document parsed = Frontmatter.parse(raw);
        Map<String, Object> frontmatter = parsed.frontmatter();
        String description = frontmatter.get("description") instanceof String text ? text : null;

        // Root .md files only count as skills when they declare a description.
        if (!isDeclaredSkill && (description == null || description.isBlank())) {
            return;
        }

        if (description == null || description.isBlank()) {
            diagnostics.add(new Diagnostic("invalid_metadata", "description is required", file.toString()));
            return;
        }
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            diagnostics.add(new Diagnostic("invalid_metadata",
                    "description exceeds " + MAX_DESCRIPTION_LENGTH + " characters (" + description.length() + ")",
                    file.toString()));
        }

        String frontmatterName = frontmatter.get("name") instanceof String text ? text : null;
        String name = frontmatterName != null ? frontmatterName : parentDirName;
        List<String> nameErrors = validateName(name, parentDirName);
        for (String error : nameErrors) {
            diagnostics.add(new Diagnostic("invalid_metadata", error, file.toString()));
        }

        skills.add(new Skill(
                name,
                description,
                parsed.body(),
                file.toString(),
                Boolean.TRUE.equals(frontmatter.get("disable-model-invocation"))));
    }

    private static List<String> validateName(String name, String parentDirName) {
        List<String> errors = new ArrayList<>();
        if (!name.equals(parentDirName)) {
            errors.add("name \"" + name + "\" does not match parent directory \"" + parentDirName + "\"");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            errors.add("name exceeds " + MAX_NAME_LENGTH + " characters (" + name.length() + ")");
        }
        if (!VALID_NAME.matcher(name).matches()) {
            errors.add("name contains invalid characters (must be lowercase a-z, 0-9, hyphens only)");
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            errors.add("name must not start or end with a hyphen");
        }
        if (name.contains("--")) {
            errors.add("name must not contain consecutive hyphens");
        }
        return errors;
    }

    private static void addIgnoreRules(Path dir, Path root, IgnoreMatcher ignore, List<Diagnostic> diagnostics) {
        String relativeDir = relative(root, dir);
        String prefix = relativeDir.isEmpty() ? "" : relativeDir + "/";
        for (String filename : IGNORE_FILE_NAMES) {
            Path ignoreFile = dir.resolve(filename);
            if (!Files.isRegularFile(ignoreFile)) {
                continue;
            }
            try {
                List<String> patterns = new ArrayList<>();
                for (String line : Files.readAllLines(ignoreFile, StandardCharsets.UTF_8)) {
                    String prefixed = prefixIgnorePattern(line, prefix);
                    if (prefixed != null) {
                        patterns.add(prefixed);
                    }
                }
                ignore.add(patterns);
            } catch (IOException e) {
                diagnostics.add(new Diagnostic("read_failed", e.getMessage(), ignoreFile.toString()));
            }
        }
    }

    /** Port of prefixIgnorePattern: comments dropped, negation kept, root anchored. */
    private static String prefixIgnorePattern(String line, String prefix) {
        String trimmed = line.strip();
        if (trimmed.isEmpty() || (trimmed.startsWith("#") && !trimmed.startsWith("\\#"))) {
            return null;
        }
        String pattern = line;
        boolean negated = false;
        if (pattern.startsWith("!")) {
            negated = true;
            pattern = pattern.substring(1);
        } else if (pattern.startsWith("\\!")) {
            pattern = pattern.substring(1);
        }
        if (pattern.startsWith("/")) {
            pattern = pattern.substring(1);
        }
        String prefixed = prefix.isEmpty() ? pattern : prefix + pattern;
        return negated ? "!" + prefixed : prefixed;
    }

    private static String relative(Path root, Path path) {
        String normalizedRoot = root.toString().replace('\\', '/');
        String normalizedPath = path.toString().replace('\\', '/');
        if (normalizedPath.equals(normalizedRoot)) {
            return "";
        }
        return normalizedPath.startsWith(normalizedRoot + "/")
                ? normalizedPath.substring(normalizedRoot.length() + 1)
                : normalizedPath.replaceFirst("^/+", "");
    }

    private static String dirname(String path) {
        String normalized = path.replaceAll("[\\\\/]+$", "");
        int separatorIndex = Math.max(normalized.lastIndexOf('/'), normalized.lastIndexOf('\\'));
        if (separatorIndex == 2 && normalized.charAt(1) == ':') {
            return normalized.substring(0, 3);
        }
        return separatorIndex <= 0 ? "/" : normalized.substring(0, separatorIndex);
    }
}
