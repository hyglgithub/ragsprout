package dev.pi.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON-Schema builder used to declare tool parameters.
 *
 * <p>The TS original uses TypeBox; this port builds plain schema maps that are
 * serialized as-is into provider payloads, and also drive argument validation
 * (see {@link dev.pi.ai.util.ToolValidator}).</p>
 */
public final class Schema {

    private Schema() {
    }

    public static Map<String, Object> object(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    public static Map<String, Object> string(String description) {
        return typed("string", description);
    }

    public static Map<String, Object> number(String description) {
        return typed("number", description);
    }

    public static Map<String, Object> bool(String description) {
        return typed("boolean", description);
    }

    public static Map<String, Object> array(Map<String, Object> items, String description) {
        Map<String, Object> schema = typed("array", description);
        schema.put("items", items);
        return schema;
    }

    public static Map<String, Object> enumeration(List<String> values, String description) {
        Map<String, Object> schema = typed("string", description);
        schema.put("enum", values);
        return schema;
    }

    private static Map<String, Object> typed(String type, String description) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", type);
        if (description != null) {
            schema.put("description", description);
        }
        return schema;
    }

    /** Mutable collector for object properties mirroring TypeBox's Type.Object. */
    public static final class ObjectBuilder {
        private final Map<String, Object> properties = new LinkedHashMap<>();
        private final List<String> required = new ArrayList<>();

        public ObjectBuilder property(String name, Map<String, Object> schema) {
            properties.put(name, schema);
            return this;
        }

        public ObjectBuilder requiredProperty(String name, Map<String, Object> schema) {
            properties.put(name, schema);
            required.add(name);
            return this;
        }

        public Map<String, Object> build() {
            return object(properties, required);
        }
    }
}
