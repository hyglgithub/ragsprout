package dev.pi.ai.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON helpers: thread-safe mapper, lenient object parsing, and a best-effort
 * streaming JSON salvage parser for truncated tool-call arguments (port of
 * pi-ai json-parse.ts core behavior).
 */
public final class Json {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    private Json() {
    }

    public static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getMessage(), e);
        }
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    /** Returns null instead of throwing when the input is not valid JSON. */
    public static JsonNode tryParse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (IOException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String json) {
        try {
            return MAPPER.readValue(json, Map.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON object: " + e.getMessage(), e);
        }
    }

    public static Map<String, Object> toObjectMap(JsonNode node) {
        Map<String, Object> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), toPlainJava(entry.getValue())));
        return result;
    }

    /** Converts a JsonNode tree into plain Java collections/scalars. */
    public static Object toPlainJava(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> map.put(entry.getKey(), toPlainJava(entry.getValue())));
            return map;
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            node.forEach(item -> list.add(toPlainJava(item)));
            return list;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            return node.longValue();
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        return node.asText();
    }

    /**
     * Best-effort parse of possibly-truncated streaming JSON.
     *
     * <p>Port of pi-ai parseStreamingJson (which uses the partial-json
     * package): parses the complete prefix of a tool-call argument object,
     * closing unterminated strings/arrays/objects and keeping partial leaf
     * values, so streamed arguments display incrementally. Returns an empty
     * map when nothing parses.</p>
     */
    public static Map<String, Object> parseStreamingJson(String partial) {
        if (partial == null || partial.isBlank()) {
            return Map.of();
        }
        String trimmed = partial.trim();
        if (!trimmed.startsWith("{")) {
            return Map.of();
        }
        JsonNode complete = tryParse(trimmed);
        if (complete != null && complete.isObject()) {
            return toObjectMap(complete);
        }
        try {
            return new PartialParser(trimmed).parseObject();
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    /**
     * Tolerant recursive-descent parser for truncated JSON: mirrors
     * partial-json's default mode (keep complete prefixes and partial leaf
     * values; close open strings/arrays/objects at end of input).
     */
    private static final class PartialParser {
        private final String text;
        private int pos;

        PartialParser(String text) {
            this.text = text;
        }

        Map<String, Object> parseObject() {
            Map<String, Object> result = new LinkedHashMap<>();
            skipWhitespace();
            expect('{');
            while (true) {
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                char c = peek();
                if (c == '}') {
                    pos++;
                    return result;
                }
                if (c != '"') {
                    throw new IllegalArgumentException("expected key");
                }
                String key = parseString();
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                if (peek() != ':') {
                    throw new IllegalArgumentException("expected ':'");
                }
                pos++;
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                result.put(key, parseValue());
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                if (peek() == ',') {
                    pos++;
                } else if (peek() == '}') {
                    pos++;
                    return result;
                } else {
                    throw new IllegalArgumentException("expected ',' or '}'");
                }
            }
        }

        private Object parseValue() {
            char c = peek();
            return switch (c) {
                case '"' -> parseString();
                case '{' -> parseObject();
                case '[' -> parseArray();
                default -> parseLiteral();
            };
        }

        private List<Object> parseArray() {
            List<Object> result = new ArrayList<>();
            expect('[');
            while (true) {
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                if (peek() == ']') {
                    pos++;
                    return result;
                }
                result.add(parseValue());
                skipWhitespace();
                if (atEnd()) {
                    return result;
                }
                if (peek() == ',') {
                    pos++;
                } else if (peek() == ']') {
                    pos++;
                    return result;
                } else {
                    throw new IllegalArgumentException("expected ',' or ']'");
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (!atEnd()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\' && !atEnd()) {
                    char escaped = text.charAt(pos++);
                    switch (escaped) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 <= text.length()) {
                                String hex = text.substring(pos, pos + 4);
                                try {
                                    sb.append((char) Integer.parseInt(hex, 16));
                                    pos += 4;
                                } catch (NumberFormatException e) {
                                    sb.append(escaped);
                                }
                            } else {
                                sb.append(escaped);
                            }
                        }
                        default -> sb.append(escaped);
                    }
                } else {
                    sb.append(c);
                }
            }
            // Unterminated string: keep the partial value.
            return sb.toString();
        }

        private Object parseLiteral() {
            int start = pos;
            while (!atEnd()) {
                char c = peek();
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) {
                    break;
                }
                pos++;
            }
            String literal = text.substring(start, pos);
            return switch (literal) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                case "null" -> null;
                case "" -> throw new IllegalArgumentException("empty literal");
                default -> parseNumber(literal);
            };
        }

        private static Object parseNumber(String literal) {
            try {
                return Long.parseLong(literal);
            } catch (NumberFormatException ignored) {
                try {
                    return Double.parseDouble(literal);
                } catch (NumberFormatException e) {
                    // Partial number like "12." or garbage; keep raw text.
                    return literal;
                }
            }
        }

        private void skipWhitespace() {
            while (!atEnd() && Character.isWhitespace(peek())) {
                pos++;
            }
        }

        private boolean atEnd() {
            return pos >= text.length();
        }

        private char peek() {
            return text.charAt(pos);
        }

        private void expect(char expected) {
            if (atEnd() || peek() != expected) {
                throw new IllegalArgumentException("expected '" + expected + "'");
            }
            pos++;
        }
    }
}
