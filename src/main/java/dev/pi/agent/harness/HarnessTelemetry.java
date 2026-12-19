package dev.pi.agent.harness;

import dev.pi.telemetry.Telemetry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Harness telemetry schema and span starter (port of
 * agent/src/harness/telemetry.ts HARNESS_TELEMETRY_SCHEMA).
 */
public final class HarnessTelemetry {

    private HarnessTelemetry() {
    }

    public static final List<String> HOOK_NAMES = List.of(
            "before_run",
            "before_resume",
            "before_run_end",
            "transform_context",
            "before_request",
            "before_payload",
            "after_response",
            "before_tool",
            "after_tool",
            "before_compaction",
            "before_navigation");

    public static final List<String> EVENT_TYPES = List.of(
            "run_start",
            "run_resume",
            "run_suspend",
            "run_abort",
            "run_end",
            "fault",
            "handler_error",
            "turn_start",
            "turn_end",
            "retry_scheduled",
            "retry_start",
            "retry_end",
            "message_start",
            "message_update",
            "message_end",
            "tool_start",
            "tool_update",
            "tool_end",
            "entry_added",
            "write_pending",
            "queue_update",
            "fact_update",
            "config_update",
            "compaction_start",
            "compaction_end",
            "navigation_start",
            "navigation_end",
            "lane_created",
            "usage");

    public static final Telemetry.TelemetrySchemaDefinition HARNESS_TELEMETRY_SCHEMA = buildSchema();

    public static <T> CompletableFuture<T> startHarnessSpan(Telemetry.TelemetryContext telemetryContext,
            String name, Map<String, Object> attributes, Telemetry.SpanFunction<T> callback) {
        return telemetryContext.startSpan(new Telemetry.SpanOptions(name, attributes == null ? Map.of() : attributes),
                callback);
    }

    private static Telemetry.TelemetrySchemaDefinition buildSchema() {
        Map<String, Telemetry.TelemetrySpanDefinition> spans = new LinkedHashMap<>();
        spans.put("pi.harness.run", operationSpan("run", "One admitted in-process run invocation",
                List.of("completed", "aborted", "failed", "suspended"), "The run fails or throws"));
        spans.put("pi.harness.compaction", operationSpan("compaction",
                "One admitted in-process manual compaction invocation",
                List.of("completed", "declined", "aborted", "failed"), "The compaction fails or throws"));
        spans.put("pi.harness.navigation", operationSpan("navigation",
                "One admitted in-process navigation invocation",
                List.of("completed", "declined", "aborted", "failed"), "The navigation fails or throws"));

        spans.put("pi.harness.checkpoint", new Telemetry.TelemetrySpanDefinition(
                "One run checkpoint",
                Telemetry.TelemetryParentDefinition.spans(List.of("pi.harness.run")),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", true, null, "Durable operation id"),
                        "pi.checkpoint.kind", start("string", true, List.of("normal", "failure_drain", "abort_reconcile"),
                                "Checkpoint purpose"))),
                Map.of(), Map.of(), status("Checkpoint work throws")));

        spans.put("pi.harness.turn", new Telemetry.TelemetrySpanDefinition(
                "One assistant response and its tool batch",
                Telemetry.TelemetryParentDefinition.spans(List.of("pi.harness.run")),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", true, null, "Durable operation id"),
                        "pi.turn.id", start("string", true, null, "Invocation-local turn id"))),
                Map.of(), Map.of(), status("Turn work throws")));

        spans.put("pi.harness.step", new Telemetry.TelemetrySpanDefinition(
                "One durable retry attempt",
                Telemetry.TelemetryParentDefinition.spans(List.of(
                        "pi.harness.turn", "pi.harness.checkpoint", "pi.harness.compaction", "pi.harness.navigation")),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", true, null, "Durable operation id"),
                        "pi.step.kind", start("string", true, List.of("assistant", "compaction", "branch_summary"),
                                "Retryable step kind"),
                        "pi.step.attempt", start("number", true, null, "One-based durable attempt number"),
                        "pi.compaction.reason", start("string", false, List.of("manual", "threshold", "overflow"),
                                "Compaction trigger"))),
                end(Map.of("pi.step.outcome", attr("string", null,
                        List.of("succeeded", "retry", "failed", "aborted", "deferred", "overflow"),
                        "Attempt outcome"))),
                Map.of(), status("The attempt retries, fails, or throws")));

        spans.put("pi.harness.tool", new Telemetry.TelemetrySpanDefinition(
                "One raw phase-2 tool execution",
                Telemetry.TelemetryParentDefinition.spans(List.of("pi.harness.turn", "pi.harness.run")),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", true, null, "Durable operation id"),
                        "pi.turn.id", start("string", false, null, "Invocation-local live turn id"),
                        "pi.tool.name", start("string", true, null, "Tool name"),
                        "pi.tool.call_id", start("string", true, null, "Tool call id"),
                        "pi.tool.replay", start("string", true, List.of("never", "safe"), "Declared replay policy"),
                        "pi.tool.recovery", start("boolean", true, null, "Whether this is recovery execution"))),
                end(Map.of("pi.tool.is_error", attr("boolean", null, null,
                        "Whether raw phase-2 execution returned an error"))),
                Map.of(), status("Raw phase-2 execution returns an error")));

        spans.put("pi.harness.hook", new Telemetry.TelemetrySpanDefinition(
                "One registered hook handler invocation",
                Telemetry.TelemetryParentDefinition.any(),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", false, null, "Durable operation id when accepted"),
                        "pi.hook.name", start("string", true, HOOK_NAMES, "Hook name"),
                        "pi.hook.registration_id", start("string", false, null, "Stable hook registration id"))),
                end(Map.of("pi.hook.outcome", attr("string", null,
                        List.of("completed", "skipped", "blocked", "failed"), "Handler outcome"))),
                Map.of(), status("The handler throws")));

        spans.put("pi.harness.sleep", new Telemetry.TelemetrySpanDefinition(
                "One retry delay",
                Telemetry.TelemetryParentDefinition.spans(List.of("pi.harness.step", "pi.harness.run")),
                start(Map.of(
                        "pi.operation.id", start("string", true, null, "Durable operation id"),
                        "pi.sleep.delay_ms", start("number", true, null, "Requested delay in milliseconds"))),
                end(Map.of("pi.sleep.outcome", attr("string", null, List.of("elapsed", "aborted"),
                        "Delay outcome"))),
                Map.of(), status("Sleep work throws")));

        spans.put("pi.harness.event_handler", new Telemetry.TelemetrySpanDefinition(
                "One passive event listener invocation",
                Telemetry.TelemetryParentDefinition.any(),
                start(Map.of(
                        "pi.event.type", start("string", true, EVENT_TYPES, "Delivered harness event type"),
                        "pi.lane.name", start("string", false, null, "Lane name for lane-scoped events"))),
                Map.of(), Map.of(), status("The listener throws")));

        spans.put("pi.session.write", new Telemetry.TelemetrySpanDefinition(
                "One committed session mutation",
                Telemetry.TelemetryParentDefinition.any(),
                start(Map.of(
                        "pi.lane.name", start("string", true, null, "Lane name"),
                        "pi.operation.id", start("string", false, null, "Durable operation id when accepted"),
                        "pi.session.mutation", start("string", true, List.of("entry", "record", "lane", "fact"),
                                "Session mutation kind"),
                        "pi.session.item_type", start("string", false, null,
                                "Entry, record, lane, or fact subtype"))),
                end(Map.of("pi.session.seq", attr("number", null, null,
                        "Committed session sequence when exposed"))),
                Map.of(), status("Storage rejects the mutation")));

        return new Telemetry.TelemetrySchemaDefinition(1, spans);
    }

    private static Telemetry.TelemetrySpanDefinition operationSpan(String kind, String description,
            List<String> outcomes, String errorWhen) {
        Map<String, Telemetry.TelemetryStartAttributeDefinition> start = operationStartAttributes();
        start.put("pi.operation.kind", start("string", true, List.of(kind), kind.substring(0, 1).toUpperCase()
                + kind.substring(1) + " operation kind"));
        Map<String, Telemetry.TelemetryAttributeDefinition> end = new LinkedHashMap<>(operationErrorAttributes());
        end.put("pi.operation.outcome", attr("string", null, outcomes,
                kind.substring(0, 1).toUpperCase() + kind.substring(1) + " invocation outcome"));
        return new Telemetry.TelemetrySpanDefinition(description,
                Telemetry.TelemetryParentDefinition.rootOrExternal(), start, end, Map.of(), status(errorWhen));
    }

    private static Map<String, Telemetry.TelemetryStartAttributeDefinition> operationStartAttributes() {
        Map<String, Telemetry.TelemetryStartAttributeDefinition> attributes = new LinkedHashMap<>();
        attributes.put("pi.session.id", start("string", true, null, "Session id"));
        attributes.put("pi.lane.name", start("string", true, null, "Lane name"));
        attributes.put("pi.operation.id", start("string", true, null, "Durable operation id"));
        attributes.put("pi.operation.recovery", start("boolean", true, null,
                "Whether this invocation resumes durable work"));
        return attributes;
    }

    private static Map<String, Telemetry.TelemetryAttributeDefinition> operationErrorAttributes() {
        Map<String, Telemetry.TelemetryAttributeDefinition> attributes = new LinkedHashMap<>();
        attributes.put("pi.error.code", attr("string", null, null, "Stable operation error code"));
        attributes.put("pi.error.type", attr("string", null, null, "Low-cardinality operation error class"));
        return attributes;
    }

    private static Map<String, Telemetry.TelemetryStartAttributeDefinition> start(
            Map<String, Telemetry.TelemetryStartAttributeDefinition> attributes) {
        return new LinkedHashMap<>(attributes);
    }

    private static Map<String, Telemetry.TelemetryAttributeDefinition> end(
            Map<String, Telemetry.TelemetryAttributeDefinition> attributes) {
        return new LinkedHashMap<>(attributes);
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

    private static Telemetry.TelemetryStatusDefinition status(String errorWhen) {
        return new Telemetry.TelemetryStatusDefinition(errorWhen);
    }
}
