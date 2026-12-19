package dev.pi.agent.harness;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * YAML-frontmatter parser for skill and prompt-template markdown files
 * (port of the frontmatter helpers in harness skills.ts / prompt-templates.ts).
 *
 * <p>Parses the flat-key YAML subset these files use ({@code key: value}
 * scalars, booleans, quoted strings). Nested structures are kept as raw
 * strings; the loaders only read flat scalar fields.</p>
 */
public final class Frontmatter {

    /** Parsed document: frontmatter map (possibly empty) and body text. */
    public record Document(Map<String, Object> frontmatter, String body) {
    }

    private Frontmatter() {
    }

    public static Document parse(String content) {
        String normalized = content.replace("\r\n", "\n").replace("\r", "\n");
        if (!normalized.startsWith("---")) {
            return new Document(Map.of(), normalized);
        }
        int endIndex = normalized.indexOf("\n---", 3);
        if (endIndex == -1) {
            return new Document(Map.of(), normalized);
        }
        String yaml = normalized.substring(4, endIndex);
        String body = normalized.substring(endIndex + 4).strip();
        return new Document(parseFlatYaml(yaml), body);
    }

    /** Parses flat `key: value` lines; quotes are stripped, booleans converted. */
    static Map<String, Object> parseFlatYaml(String yaml) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String line : yaml.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = trimmed.substring(0, colon).strip();
            String value = trimmed.substring(colon + 1).strip();
            result.put(key, scalar(value));
        }
        return result;
    }

    private static Object scalar(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        if ("true".equals(value) || "false".equals(value)) {
            return Boolean.parseBoolean(value);
        }
        return value;
    }
}
