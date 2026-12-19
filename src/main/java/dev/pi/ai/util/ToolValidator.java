package dev.pi.ai.util;

import dev.pi.ai.Tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tool argument validation against the JSON-Schema subset emitted by
 * {@link dev.pi.ai.Schema} (port of pi-ai utils/validation.ts core).
 *
 * <p>Validates required keys and primitive types (string/number/boolean/array/
 * object, plus enum). Throws {@link IllegalArgumentException} with a
 * model-readable message on the first violation.</p>
 */
public final class ToolValidator {

    private ToolValidator() {
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> validateToolArguments(Tool tool, Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        Map<String, Object> schema = tool.parameters();
        List<String> errors = new ArrayList<>();

        Object required = schema.get("required");
        if (required instanceof List<?> requiredList) {
            for (Object key : requiredList) {
                if (!arguments.containsKey(key)) {
                    errors.add("Missing required parameter: " + key);
                }
            }
        }

        Object properties = schema.get("properties");
        if (properties instanceof Map<?, ?> propertyMap) {
            for (Map.Entry<?, ?> entry : ((Map<String, Object>) propertyMap).entrySet()) {
                String name = (String) entry.getKey();
                Object value = arguments.get(name);
                if (value == null) {
                    continue;
                }
                Object typeSpec = entry.getValue();
                if (typeSpec instanceof Map<?, ?> typeMap) {
                    validateValue(name, value, (Map<String, Object>) typeMap, errors);
                }
            }
        }

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(
                    "Invalid arguments for tool " + tool.name() + ": " + String.join("; ", errors));
        }
        return arguments;
    }

    @SuppressWarnings("unchecked")
    private static void validateValue(String name, Object value, Map<String, Object> typeSpec, List<String> errors) {
        Object type = typeSpec.get("type");
        if (type instanceof String typeString) {
            switch (typeString) {
                case "string" -> {
                    if (!(value instanceof String)) {
                        errors.add("Parameter " + name + " must be a string");
                    }
                }
                case "number" -> {
                    if (!(value instanceof Number)) {
                        errors.add("Parameter " + name + " must be a number");
                    }
                }
                case "boolean" -> {
                    if (!(value instanceof Boolean)) {
                        errors.add("Parameter " + name + " must be a boolean");
                    }
                }
                case "array" -> {
                    if (!(value instanceof List)) {
                        errors.add("Parameter " + name + " must be an array");
                    } else if (typeSpec.get("items") instanceof Map<?, ?> items) {
                        int index = 0;
                        for (Object item : (List<?>) value) {
                            if (item != null) {
                                validateValue(name + "[" + index + "]", item,
                                        (Map<String, Object>) items, errors);
                            }
                            index++;
                        }
                    }
                }
                case "object" -> {
                    if (!(value instanceof Map)) {
                        errors.add("Parameter " + name + " must be an object");
                    } else if (typeSpec.get("properties") instanceof Map<?, ?> properties) {
                        for (Map.Entry<?, ?> entry : ((Map<String, Object>) properties).entrySet()) {
                            Object item = ((Map<?, ?>) value).get(entry.getKey());
                            if (item != null && entry.getValue() instanceof Map<?, ?> propertySpec) {
                                validateValue(name + "." + entry.getKey(), item,
                                        (Map<String, Object>) propertySpec, errors);
                            }
                        }
                    }
                }
                default -> {
                    // Unknown type keywords pass through.
                }
            }
        }
        Object allowed = typeSpec.get("enum");
        if (allowed instanceof List<?> values && !values.contains(value)) {
            errors.add("Parameter " + name + " must be one of: " + values);
        }
    }
}
