package dev.pi.telemetry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Runtime port of the TS {@code createTypedSpanStarter} contract. TypeScript
 * derives per-span attribute/event types at compile time; Java exposes the
 * same bound-vocabulary behavior at runtime and rejects duplicate span names
 * across the provided schemas, mirroring the TS uniqueness constraint.
 */
public final class TypedSpanStarter {

    private final Telemetry.TelemetryContext context;
    private final Set<String> spanNames;

    private TypedSpanStarter(Telemetry.TelemetryContext context,
            Telemetry.TelemetrySchemaDefinition... schemas) {
        if (context == null) {
            throw new IllegalArgumentException("telemetryContext must not be null");
        }
        this.context = context;
        Set<String> names = new HashSet<>();
        List<String> duplicates = new ArrayList<>();
        if (schemas != null) {
            for (Telemetry.TelemetrySchemaDefinition schema : schemas) {
                for (String name : schema.spans().keySet()) {
                    if (!names.add(name)) {
                        duplicates.add(name);
                    }
                }
            }
        }
        if (!duplicates.isEmpty()) {
            throw new IllegalArgumentException("Duplicate telemetry span names: " + duplicates);
        }
        this.spanNames = Set.copyOf(names);
    }

    public Set<String> spanNames() {
        return spanNames;
    }

    public <T> CompletableFuture<T> start(String name, Map<String, Object> attributes,
            Telemetry.SpanFunction<T> callback) {
        return context.startSpan(new Telemetry.SpanOptions(name, attributes == null ? Map.of() : attributes),
                callback);
    }

    public static TypedSpanStarter createTypedSpanStarter(Telemetry.TelemetryContext context,
            Telemetry.TelemetrySchemaDefinition... schemas) {
        return new TypedSpanStarter(context, schemas);
    }
}
