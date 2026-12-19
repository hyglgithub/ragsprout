package dev.pi.agent.harness;

import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal gitignore-style matcher (stands in for the npm {@code ignore}
 * package used by harness skills.ts). Supports {@code *} glob segments,
 * directory-anchored patterns (leading {@code /} or trailing {@code /}), and
 * {@code !} negation. Complex gitignore corner cases are out of scope.
 */
public final class IgnoreMatcher {

    private record Rule(boolean negated, boolean dirOnly, boolean anchored, PathMatcher matcher, String raw) {
    }

    private final List<Rule> rules = new ArrayList<>();

    public void add(List<String> patterns) {
        for (String pattern : patterns) {
            add(pattern);
        }
    }

    public void add(String line) {
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            return;
        }
        boolean negated = false;
        String pattern = trimmed;
        if (pattern.startsWith("!")) {
            negated = true;
            pattern = pattern.substring(1);
        } else if (pattern.startsWith("\\!")) {
            pattern = pattern.substring(1);
        }
        boolean dirOnly = false;
        if (pattern.endsWith("/")) {
            dirOnly = true;
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        boolean anchored = pattern.startsWith("/") || pattern.contains("/");
        if (pattern.startsWith("/")) {
            pattern = pattern.substring(1);
        }
        if (pattern.isEmpty()) {
            return;
        }
        String glob = anchored ? "glob:" + pattern : "glob:**/" + pattern;
        rules.add(new Rule(negated, dirOnly, anchored,
                FileSystems.getDefault().getPathMatcher(glob), trimmed));
    }

    /** True when the relative path (forward slashes) is ignored. */
    public boolean ignores(String relativePath, boolean isDirectory) {
        String path = relativePath.replace('\\', '/');
        boolean ignored = false;
        for (Rule rule : rules) {
            if (rule.dirOnly() && !isDirectory) {
                // Directory-only rules still match files nested inside.
                if (!matches(rule, path + "/*")) {
                    continue;
                }
            } else if (!matches(rule, path)) {
                continue;
            }
            ignored = !rule.negated();
        }
        return ignored;
    }

    private static boolean matches(Rule rule, String path) {
        return rule.matcher().matches(java.nio.file.Path.of(path));
    }
}
