package dev.pi.agent.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prompt-template loading and argument substitution (port of harness
 * prompt-templates.ts). Directory inputs load direct {@code .md} children
 * non-recursively; file inputs load explicit markdown files.
 */
public final class PromptTemplates {

    /** Warning produced while loading templates. */
    public record Diagnostic(String code, String message, String path) {
    }

    /** Loaded templates plus load-time warnings. */
    public record LoadResult(List<PromptTemplate> promptTemplates, List<Diagnostic> diagnostics) {
    }

    private static final Pattern POSITIONAL = Pattern.compile("\\$(\\d+)");
    private static final Pattern SLICE = Pattern.compile("\\$\\{@:(\\d+)(?::(\\d+))?}");
    private static final Pattern FIRST_LINE_HINT = Pattern.compile("^.{0,60}");

    private PromptTemplates() {
    }

    public static LoadResult load(Path... paths) {
        List<PromptTemplate> templates = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (Path path : paths) {
            if (!Files.exists(path)) {
                continue;
            }
            if (Files.isDirectory(path)) {
                loadDir(path, templates, diagnostics);
            } else if (Files.isRegularFile(path) && path.getFileName().toString().endsWith(".md")) {
                loadFromFile(path, templates, diagnostics);
            }
        }
        return new LoadResult(templates, diagnostics);
    }

    private static void loadDir(Path dir, List<PromptTemplate> templates, List<Diagnostic> diagnostics) {
        List<Path> entries;
        try {
            entries = new ArrayList<>(Files.list(dir).toList());
        } catch (IOException e) {
            diagnostics.add(new Diagnostic("list_failed", e.getMessage(), dir.toString()));
            return;
        }
        entries.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path entry : entries) {
            if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".md")) {
                loadFromFile(entry, templates, diagnostics);
            }
        }
    }

    private static void loadFromFile(Path file, List<PromptTemplate> templates, List<Diagnostic> diagnostics) {
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            diagnostics.add(new Diagnostic("read_failed", e.getMessage(), file.toString()));
            return;
        }
        Frontmatter.Document parsed = Frontmatter.parse(raw);
        Map<String, Object> frontmatter = parsed.frontmatter();
        String description = frontmatter.get("description") instanceof String text ? text : "";
        if (description.isEmpty()) {
            // Fall back to the first non-empty body line, capped at 60 chars.
            for (String line : parsed.body().split("\n")) {
                if (!line.isBlank()) {
                    description = line.length() > 60 ? line.substring(0, 60) + "..." : line;
                    break;
                }
            }
        }
        String name = file.getFileName().toString().replaceFirst("\\.md$", "");
        templates.add(new PromptTemplate(name, description, parsed.body()));
    }

    /** Parses shell-style single/double-quoted arguments (port of parseCommandArgs). */
    public static List<String> parseCommandArgs(String argsString) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Character inQuote = null;
        for (char c : argsString.toCharArray()) {
            if (inQuote != null) {
                if (c == inQuote) {
                    inQuote = null;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                inQuote = c;
            } else if (c == ' ' || c == '\t') {
                if (current.length() > 0) {
                    args.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            args.add(current.toString());
        }
        return args;
    }

    /** Substitutes {@code $1}, {@code ${@:N}}, {@code ${@:N:L}}, {@code $ARGUMENTS}, {@code $@}. */
    public static String substituteArgs(String content, List<String> args) {
        String result = POSITIONAL.matcher(content).replaceAll(match ->
                argOrNull(args, Integer.parseInt(match.group(1)) - 1));

        result = SLICE.matcher(result).replaceAll(match -> {
            int start = Math.max(0, Integer.parseInt(match.group(1)) - 1);
            if (match.group(2) != null) {
                int length = Integer.parseInt(match.group(2));
                return start < args.size()
                        ? String.join(" ", args.subList(start, Math.min(args.size(), start + length)))
                        : "";
            }
            return start < args.size() ? String.join(" ", args.subList(start, args.size())) : "";
        });

        String allArgs = String.join(" ", args);
        result = result.replace("$ARGUMENTS", allArgs);
        result = result.replace("$@", allArgs);
        return result;
    }

    private static String argOrNull(List<String> args, int index) {
        return index >= 0 && index < args.size() ? Matcher.quoteReplacement(args.get(index)) : "";
    }

    /** Formats a template invocation with positional arguments. */
    public static String formatInvocation(PromptTemplate template, List<String> args) {
        return substituteArgs(template.content(), args == null ? List.of() : args);
    }
}
