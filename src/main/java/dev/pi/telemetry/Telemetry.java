package dev.pi.telemetry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class Telemetry {
    private Telemetry() {}

    public record SpanOptions(String name, Map<String, Object> attributes) {
        public SpanOptions(String name) {
            this(name, Map.of());
        }
    }

    public record SpanStatus(boolean isOk, String errorName, String errorMessage) {
        public static SpanStatus ok() {
            return new SpanStatus(true, null, null);
        }

        public static SpanStatus error() {
            return new SpanStatus(false, null, null);
        }

        public static SpanStatus error(String name, String message) {
            return new SpanStatus(false, name, message);
        }
    }

    public record RecordedTelemetryEvent(String name, Map<String, Object> attributes) {}

    public record RecordedTelemetrySpan(
        int id,
        Integer parentId,
        String name,
        Map<String, Object> attributes,
        List<RecordedTelemetryEvent> events,
        SpanStatus status,
        boolean settled,
        Integer endSequence) {}

    @FunctionalInterface
    public interface SpanFunction<T> {
        CompletionStage<T> apply(TelemetrySpan span) throws Exception;
    }

    public interface TelemetryContext {
        <T> CompletableFuture<T> startSpan(SpanOptions options, SpanFunction<T> callback);
    }

    public interface TelemetrySpan extends TelemetryContext {
        void addEvent(String name, Map<String, Object> attributes);

        void setAttributes(Map<String, Object> attributes);

        void setStatus(SpanStatus status);
    }

    public enum TelemetryAttributeType { STRING, NUMBER, BOOLEAN, STRING_ARRAY, NUMBER_ARRAY, BOOLEAN_ARRAY }

    public enum TelemetryCardinality { LOW, HIGH }

    public record TelemetryAttributeDefinition(
        String description,
        TelemetryAttributeType type,
        TelemetryCardinality cardinality,
        Boolean sensitive,
        List<?> values,
        List<?> elementValues,
        List<?> examples) {

        public TelemetryAttributeDefinition {
            if (description == null || description.isEmpty()) {
                throw new IllegalArgumentException("Telemetry attribute description must not be empty");
            }
            if (type == null) {
                throw new IllegalArgumentException("Telemetry attribute type must not be null");
            }
        }

        public TelemetryAttributeDefinition(String description, TelemetryAttributeType type) {
            this(description, type, null, null, null, null, null);
        }
    }

    public record TelemetryStartAttributeDefinition(TelemetryAttributeDefinition definition, boolean required) {
        public TelemetryStartAttributeDefinition {
            if (definition == null) {
                throw new IllegalArgumentException("Telemetry start attribute definition must not be null");
            }
        }
    }

    public record TelemetryEventAttributeDefinition(TelemetryAttributeDefinition definition, boolean required) {
        public TelemetryEventAttributeDefinition {
            if (definition == null) {
                throw new IllegalArgumentException("Telemetry event attribute definition must not be null");
            }
        }
    }

    public record TelemetryEventDefinition(
        String description,
        Map<String, TelemetryEventAttributeDefinition> attributes) {

        public TelemetryEventDefinition {
            if (description == null || description.isEmpty()) {
                throw new IllegalArgumentException("Telemetry event description must not be empty");
            }
            attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        }
    }

    public record TelemetryParentDefinition(String kind, List<String> spans) {
        public TelemetryParentDefinition {
            if (!"any".equals(kind) && !"root_or_external".equals(kind) && !"spans".equals(kind)) {
                throw new IllegalArgumentException("Invalid telemetry parent kind: " + kind);
            }
            if ("spans".equals(kind) && (spans == null || spans.isEmpty())) {
                throw new IllegalArgumentException("Telemetry span parent kind requires at least one span name");
            }
            if (!"spans".equals(kind)) spans = null;
            if (spans != null) spans = List.copyOf(spans);
        }

        public static TelemetryParentDefinition any() {
            return new TelemetryParentDefinition("any", null);
        }

        public static TelemetryParentDefinition rootOrExternal() {
            return new TelemetryParentDefinition("root_or_external", null);
        }

        public static TelemetryParentDefinition spans(List<String> spans) {
            return new TelemetryParentDefinition("spans", spans);
        }
    }

    public record TelemetryStatusDefinition(String defaultValue, String errorWhen) {
        public TelemetryStatusDefinition {
            if (defaultValue == null || !"ok".equals(defaultValue)) {
                throw new IllegalArgumentException("Telemetry status default must be ok");
            }
            if (errorWhen == null || errorWhen.isEmpty()) {
                throw new IllegalArgumentException("Telemetry status errorWhen must not be empty");
            }
        }

        public TelemetryStatusDefinition(String errorWhen) {
            this("ok", errorWhen);
        }
    }

    public record TelemetrySpanDefinition(
        String description,
        TelemetryParentDefinition parents,
        Map<String, TelemetryStartAttributeDefinition> startAttributes,
        Map<String, TelemetryAttributeDefinition> endAttributes,
        Map<String, TelemetryEventDefinition> events,
        TelemetryStatusDefinition status) {

        public TelemetrySpanDefinition {
            if (description == null || description.isEmpty()) {
                throw new IllegalArgumentException("Telemetry span description must not be empty");
            }
            if (parents == null) {
                throw new IllegalArgumentException("Telemetry span parents must not be null");
            }
            startAttributes = startAttributes == null ? Map.of() : Map.copyOf(startAttributes);
            endAttributes = endAttributes == null ? Map.of() : Map.copyOf(endAttributes);
            events = events == null ? Map.of() : Map.copyOf(events);
            if (status == null) {
                throw new IllegalArgumentException("Telemetry span status must not be null");
            }
        }
    }

    public record TelemetrySchemaDefinition(int version, Map<String, TelemetrySpanDefinition> spans) {
        public TelemetrySchemaDefinition {
            if (version <= 0) {
                throw new IllegalArgumentException("Telemetry schema version must be positive");
            }
            if (spans == null) {
                throw new IllegalArgumentException("Telemetry schema spans must not be null");
            }
            spans = Map.copyOf(spans);
        }
    }

    public static <T extends TelemetrySchemaDefinition> T defineTelemetrySchema(T schema) {
        return schema;
    }
}
