package dev.pi.agent.harness;

import dev.pi.telemetry.Telemetry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * AI-request telemetry schema and span starter (port of
 * agent/src/harness/telemetry.ts). Only the {@code pi.ai.request} vocabulary
 * is materialized here; the harness/operation schemas from the TS tail are
 * intentionally out of scope for this port.
 */
public final class AiTelemetry {

    private AiTelemetry() {
    }

    public static final Telemetry.TelemetrySchemaDefinition AI_TELEMETRY_SCHEMA = buildSchema();

    public static <T> CompletableFuture<T> startAiSpan(Telemetry.TelemetryContext telemetryContext,
            String operation, String provider, String model, String api, boolean streaming,
            Boolean deferred, Telemetry.SpanFunction<T> callback) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("pi.ai.operation", operation);
        attributes.put("pi.ai.provider", provider);
        attributes.put("pi.ai.model", model);
        attributes.put("pi.ai.api", api);
        attributes.put("pi.ai.streaming", streaming);
        if (deferred != null) {
            attributes.put("pi.ai.deferred", deferred);
        }
        return telemetryContext.startSpan(new Telemetry.SpanOptions("pi.ai.request", attributes), callback);
    }

    private static Telemetry.TelemetrySchemaDefinition buildSchema() {
        Map<String, Telemetry.TelemetryStartAttributeDefinition> start = new LinkedHashMap<>();
        start.put("pi.ai.operation", start("string", true, List.of(
                "stream", "fetch_deferred", "cancel_deferred", "generate_images"),
                "Logical provider operation"));
        start.put("pi.ai.provider", start("string", true, null, "Selected provider id"));
        start.put("pi.ai.model", start("string", true, null, "Requested model id"));
        start.put("pi.ai.api", start("string", true, null, "Provider API id"));
        start.put("pi.ai.streaming", start("boolean", true, null,
                "Whether this operation returns a stream"));
        start.put("pi.ai.deferred", start("boolean", false, null,
                "Whether the operation requests or participates in deferred execution"));

        Map<String, Telemetry.TelemetryAttributeDefinition> end = new LinkedHashMap<>();
        end.put("pi.ai.response.model", attr("string", null, null, "Concrete response model"));
        end.put("pi.ai.response.id", attr("string", Telemetry.TelemetryCardinality.HIGH, null,
                "Provider response id"));
        end.put("pi.ai.response.stop_reason", attr("string", null,
                List.of("stop", "length", "tool_use", "error", "aborted", "deferred"),
                "Normalized terminal response reason"));
        end.put("pi.ai.http.status_code", attr("number", null, null, "Final HTTP status"));
        end.put("pi.ai.usage.input_tokens", attr("number", null, null, "Reported input tokens"));
        end.put("pi.ai.usage.output_tokens", attr("number", null, null, "Reported output tokens"));
        end.put("pi.ai.usage.cache_read_tokens", attr("number", null, null, "Reported cache-read tokens"));
        end.put("pi.ai.usage.cache_write_tokens", attr("number", null, null, "Reported cache-write tokens"));
        end.put("pi.ai.usage.reasoning_tokens", attr("number", null, null, "Reported reasoning tokens"));
        end.put("pi.ai.usage.total_tokens", attr("number", null, null, "Reported total tokens"));
        end.put("pi.ai.usage.cost", attr("number", null, null, "Reported total cost"));
        end.put("pi.ai.stream.chunk_count", attr("number", null, null, "Streamed update chunk count"));
        end.put("pi.ai.stream.time_to_first_chunk_ms", attr("number", null, null,
                "Elapsed milliseconds to first update chunk"));
        end.put("pi.ai.error.type", attr("string", Telemetry.TelemetryCardinality.LOW, null,
                "Provider or transport error class"));

        Telemetry.TelemetrySpanDefinition span = new Telemetry.TelemetrySpanDefinition(
                "One logical request to an AI provider",
                Telemetry.TelemetryParentDefinition.any(),
                start,
                end,
                Map.of(),
                new Telemetry.TelemetryStatusDefinition("The operation throws or returns an error result"));
        return new Telemetry.TelemetrySchemaDefinition(1, Map.of("pi.ai.request", span));
    }

    private static Telemetry.TelemetryStartAttributeDefinition start(String type, boolean required,
            List<?> values, String description) {
        return new Telemetry.TelemetryStartAttributeDefinition(
                attr(type, null, values, description), required);
    }

    private static Telemetry.TelemetryAttributeDefinition attr(String type,
            Telemetry.TelemetryCardinality cardinality, List<?> values, String description) {
        return new Telemetry.TelemetryAttributeDefinition(description,
                Telemetry.TelemetryAttributeType.valueOf(type.toUpperCase().replace("[]", "_ARRAY")),
                cardinality, null, values, null, null);
    }
}
