package dev.pi.ai.util;

import dev.pi.ai.ConstrainedSampling;
import dev.pi.ai.Tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strict JSON-schema and grammar constrained-sampling helpers (port of pi-ai
 * api/constrained-sampling.ts).
 */
public final class ConstrainedSamplingUtil {

    private static final List<String> UNSUPPORTED_STRICT_SCHEMA_KEYS = List.of(
            "$ref", "$defs", "definitions", "allOf", "oneOf", "patternProperties",
            "dependentSchemas", "dependencies", "unevaluatedProperties", "propertyNames",
            "contains", "prefixItems", "not", "if", "then", "else");

    private ConstrainedSamplingUtil() {
    }

    public static Map<String, Object> makeStrictJsonSchema(Map<String, Object> schema) {
        Object cloned = deepClone(schema);
        if (!(cloned instanceof Map<?, ?>)) {
            throw new UnsupportedStrictJsonSchemaException("root schema must have type object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) cloned;
        makeStrict(root);
        if (!"object".equals(root.get("type"))) {
            throw new UnsupportedStrictJsonSchemaException("root schema must have type object");
        }
        return root;
    }

    public static Map<String, Object> getJsonSchemaToolParameters(Tool tool, Boolean strict) {
        return Boolean.TRUE.equals(strict) ? makeStrictJsonSchema(tool.parameters()) : tool.parameters();
    }

    public static Boolean resolveJsonSchemaStrictSampling(Tool tool, boolean supportsStrictMode) {
        ConstrainedSampling config = tool.constrainedSampling();
        if (!(config instanceof ConstrainedSampling.JsonSchema jsonSchema)) {
            return null;
        }
        if (supportsStrictMode) {
            try {
                makeStrictJsonSchema(tool.parameters());
                return true;
            } catch (UnsupportedStrictJsonSchemaException error) {
                if (!ConstrainedSampling.JsonSchema.REQUIRE.equals(jsonSchema.strict())) {
                    return null;
                }
                throw new IllegalArgumentException(
                        "Tool \"" + tool.name() + "\" requires JSON-schema constrained sampling, but "
                                + error.getMessage() + ".");
            }
        }
        if (ConstrainedSampling.JsonSchema.REQUIRE.equals(jsonSchema.strict())) {
            throw new IllegalArgumentException(
                    "Tool \"" + tool.name() + "\" requires JSON-schema constrained sampling, but strict tools are unsupported.");
        }
        return null;
    }

    public record GrammarConstrainedSampling(String format, String definition, String inputProperty) {
    }

    public static GrammarConstrainedSampling resolveGrammarConstrainedSampling(
            Tool tool, boolean supportsOpenAIGrammarTools) {
        ConstrainedSampling config = tool.constrainedSampling();
        if (!(config instanceof ConstrainedSampling.Grammar grammar) || !supportsOpenAIGrammarTools) {
            return null;
        }

        Map<String, String> variants = grammar.variants();
        String larkDefinition = variants.get("openai_lark");
        String regexDefinition = variants.get("openai_regex");
        boolean hasLark = larkDefinition != null && !larkDefinition.isBlank();
        boolean hasRegex = regexDefinition != null && !regexDefinition.isBlank();
        if (!hasLark && !hasRegex) {
            throw new IllegalArgumentException(
                    "Tool \"" + tool.name() + "\" cannot use grammar constrained sampling: no supported grammar variant was provided.");
        }

        try {
            return new GrammarConstrainedSampling(
                    hasLark ? "lark" : "regex",
                    hasLark ? larkDefinition : regexDefinition,
                    inferGrammarInputProperty(tool));
        } catch (RuntimeException error) {
            throw new IllegalArgumentException(
                    "Tool \"" + tool.name() + "\" cannot use grammar constrained sampling: " + error.getMessage() + ".");
        }
    }

    public static Map<String, String> createGrammarToolInputProperties(
            List<Tool> tools, boolean supportsOpenAIGrammarTools) {
        Map<String, String> properties = new LinkedHashMap<>();
        for (Tool tool : tools == null ? List.<Tool>of() : tools) {
            GrammarConstrainedSampling grammar = resolveGrammarConstrainedSampling(tool, supportsOpenAIGrammarTools);
            if (grammar != null) {
                properties.put(tool.name(), grammar.inputProperty());
            }
        }
        return properties;
    }

    public static String getGrammarToolInput(String toolName, Map<String, Object> arguments,
            String inputProperty) {
        Object input = arguments.get(inputProperty);
        if (!(input instanceof String value)) {
            throw new IllegalArgumentException(
                    "Grammar tool call \"" + toolName + "\" requires argument \"" + inputProperty + "\" to be a string.");
        }
        return value;
    }

    public static String appendGrammarToolInputJsonDelta(GrammarToolInputJsonBuffer buffer,
            String inputProperty, String nextInput, boolean close) {
        if (buffer.closed) {
            if (close && nextInput.equals(buffer.input)) {
                return null;
            }
            throw new IllegalArgumentException(
                    "grammar tool input for property \"" + inputProperty + "\" changed after it was closed");
        }
        if (!nextInput.startsWith(buffer.input)) {
            throw new IllegalArgumentException(
                    "grammar tool input for property \"" + inputProperty + "\" changed non-monotonically");
        }

        String inputDelta = nextInput.substring(buffer.input.length());
        if (!close && inputDelta.isEmpty()) {
            return null;
        }

        StringBuilder delta = new StringBuilder();
        if (!buffer.started) {
            delta.append('{').append(jsonString(inputProperty)).append(':').append('"');
            buffer.started = true;
        }
        delta.append(jsonEscape(inputDelta));
        buffer.input = nextInput;

        if (close) {
            delta.append('"').append('}');
            buffer.closed = true;
        }
        return delta.toString();
    }

    public static final class GrammarToolInputJsonBuffer {
        public String input;
        public boolean started;
        public boolean closed;

        public GrammarToolInputJsonBuffer(String input) {
            this.input = input == null ? "" : input;
        }
    }

    // ---------------------------------------------------------------- strict

    private static void makeStrict(Map<String, Object> schema) {
        for (String key : UNSUPPORTED_STRICT_SCHEMA_KEYS) {
            if (schema.containsKey(key)) {
                throw new UnsupportedStrictJsonSchemaException(key + " schemas are unsupported");
            }
        }

        Object anyOf = schema.get("anyOf");
        if (anyOf != null) {
            if (!(anyOf instanceof List<?> variants) || variants.isEmpty()) {
                throw new UnsupportedStrictJsonSchemaException("anyOf must contain at least one schema");
            }
            for (Object variant : variants) {
                if (isStructuredSchema(variant)) {
                    throw new UnsupportedStrictJsonSchemaException("object and array unions are unsupported");
                }
                makeStrict(asSchema(variant));
            }
        }

        Object items = schema.get("items");
        if (items instanceof List<?>) {
            throw new UnsupportedStrictJsonSchemaException("tuple schemas are unsupported");
        }
        if (items instanceof Map<?, ?>) {
            makeStrict(asSchema(items));
        }

        boolean isObjectSchema = "object".equals(schema.get("type"));
        if (schema.containsKey("properties") && !isObjectSchema) {
            throw new UnsupportedStrictJsonSchemaException("properties require type object");
        }
        if (!isObjectSchema) {
            return;
        }

        Object additionalProperties = schema.get("additionalProperties");
        if (additionalProperties != null && !Boolean.FALSE.equals(additionalProperties)) {
            throw new UnsupportedStrictJsonSchemaException(
                    "schema-valued or true additionalProperties is unsupported");
        }

        Object propertiesValue = schema.get("properties");
        if (propertiesValue != null && !(propertiesValue instanceof Map<?, ?>)) {
            throw new UnsupportedStrictJsonSchemaException("object properties must be a schema map");
        }

        Object requiredValue = schema.get("required");
        if (requiredValue != null
                && (!(requiredValue instanceof List<?> requiredList)
                        || requiredList.stream().anyMatch(key -> !(key instanceof String)))) {
            throw new UnsupportedStrictJsonSchemaException("object required must be a string array");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> properties = propertiesValue instanceof Map<?, ?>
                ? (Map<String, Object>) propertiesValue
                : new LinkedHashMap<>();
        Set<String> propertyNames = new LinkedHashSet<>(properties.keySet());
        Set<String> required = new LinkedHashSet<>();
        if (requiredValue instanceof List<?> requiredList) {
            for (Object key : requiredList) {
                required.add((String) key);
            }
        }
        for (String key : required) {
            if (!propertyNames.contains(key)) {
                throw new UnsupportedStrictJsonSchemaException("required contains an unknown property");
            }
        }

        List<String> names = new ArrayList<>(propertyNames);
        for (String key : names) {
            Map<String, Object> property = asSchema(properties.get(key));
            makeStrict(property);
            if (!required.contains(key) && !schemaAllowsNull(property)) {
                properties.put(key, Map.of("anyOf", List.of(property, Map.of("type", "null"))));
            }
        }
        schema.put("required", names);
        schema.put("additionalProperties", false);
    }

    private static boolean isJsonSchemaObject(Object value) {
        return value instanceof Map<?, ?> && !(value instanceof List<?>);
    }

    private static boolean isStructuredSchema(Object value) {
        if (!isJsonSchemaObject(value)) {
            return false;
        }
        Map<?, ?> schema = (Map<?, ?>) value;
        Object type = schema.get("type");
        List<?> types = type instanceof String ? List.of(type) : type instanceof List<?> ? (List<?>) type : List.of();
        return types.contains("object") || types.contains("array")
                || schema.containsKey("properties") || schema.containsKey("items");
    }

    private static boolean schemaAllowsNull(Map<?, ?> schema) {
        Object type = schema.get("type");
        if ("null".equals(type) || (type instanceof List<?> types && types.contains("null"))) {
            return true;
        }
        if (schema.containsKey("const") && schema.get("const") == null) {
            return true;
        }
        Object enumValue = schema.get("enum");
        if (enumValue instanceof List<?> values && values.contains(null)) {
            return true;
        }
        Object anyOf = schema.get("anyOf");
        if (anyOf instanceof List<?> variants) {
            for (Object variant : variants) {
                if (isJsonSchemaObject(variant) && schemaAllowsNull((Map<?, ?>) variant)) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asSchema(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new UnsupportedStrictJsonSchemaException("boolean schemas are unsupported");
        }
        return (Map<String, Object>) value;
    }

    private static String inferGrammarInputProperty(Tool tool) {
        Map<String, Object> schema = tool.parameters();
        if (!"object".equals(schema.get("type"))) {
            throw new IllegalArgumentException("grammar constrained sampling requires an object parameter schema");
        }
        Object requiredValue = schema.get("required");
        if (!(requiredValue instanceof List<?> requiredList) || requiredList.size() != 1
                || !(requiredList.get(0) instanceof String)) {
            throw new IllegalArgumentException("grammar constrained sampling requires exactly one required string property");
        }
        String inputProperty = (String) requiredList.get(0);
        Object propertiesValue = schema.get("properties");
        if (!(propertiesValue instanceof Map<?, ?> properties) || !properties.containsKey(inputProperty)) {
            throw new IllegalArgumentException(
                    "grammar constrained sampling requires a properties entry for " + inputProperty);
        }
        Object property = properties.get(inputProperty);
        if (!(property instanceof Map<?, ?> propertySchema) || !"string".equals(propertySchema.get("type"))) {
            throw new IllegalArgumentException(
                    "grammar constrained sampling property " + inputProperty + " must have type string");
        }
        return inputProperty;
    }

    private static String jsonString(String value) {
        return '"' + jsonEscape(value) + '"';
    }

    private static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static Object deepClone(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), deepClone(item)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepClone(item));
            }
            return copy;
        }
        return value;
    }

    private static final class UnsupportedStrictJsonSchemaException extends IllegalArgumentException {
        private UnsupportedStrictJsonSchemaException(String message) {
            super(message);
        }
    }
}
