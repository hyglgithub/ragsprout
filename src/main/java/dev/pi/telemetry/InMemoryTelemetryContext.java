package dev.pi.telemetry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import dev.pi.telemetry.Telemetry.RecordedTelemetryEvent;
import dev.pi.telemetry.Telemetry.RecordedTelemetrySpan;
import dev.pi.telemetry.Telemetry.SpanFunction;
import dev.pi.telemetry.Telemetry.SpanOptions;
import dev.pi.telemetry.Telemetry.SpanStatus;
import dev.pi.telemetry.Telemetry.TelemetryContext;
import dev.pi.telemetry.Telemetry.TelemetrySpan;

public final class InMemoryTelemetryContext implements TelemetryContext {
    private final List<MutableSpan> spans = new ArrayList<>();
    private int nextSpanId = 1;
    private int nextEndSequence = 1;

    @Override
    public <T> CompletableFuture<T> startSpan(SpanOptions options, SpanFunction<T> callback) {
        return startSpan(null, options, callback);
    }

    public List<RecordedTelemetrySpan> getSpans() {
        List<RecordedTelemetrySpan> snapshots = new ArrayList<>(spans.size());
        for (MutableSpan span : spans) {
            snapshots.add(span.snapshot());
        }
        return snapshots;
    }

    private <T> CompletableFuture<T> startSpan(MutableSpan parent, SpanOptions options, SpanFunction<T> callback) {
        if (parent != null && parent.settled) {
            return NoopTelemetry.CONTEXT.startSpan(options, callback);
        }

        MutableSpan recorded;
        try {
            recorded = new MutableSpan(nextSpanId++, parent == null ? null : parent.id, options);
        } catch (Throwable error) {
            return NoopTelemetry.CONTEXT.startSpan(options, callback);
        }
        spans.add(recorded);

        TelemetrySpan span = new TelemetrySpan() {
            @Override
            public <R> CompletableFuture<R> startSpan(SpanOptions childOptions, SpanFunction<R> childCallback) {
                return InMemoryTelemetryContext.this.startSpan(recorded, childOptions, childCallback);
            }

            @Override
            public void addEvent(String name, Map<String, Object> attributes) {
                if (recorded.settled) return;
                try {
                    recorded.events.add(new MutableEvent(name, copyAttributes(attributes)));
                } catch (Throwable ignored) {
                    // Recording is passive.
                }
            }

            @Override
            public void setAttributes(Map<String, Object> attributes) {
                if (recorded.settled) return;
                try {
                    Map<String, Object> merged = copyAttributes(recorded.attributes);
                    for (Map.Entry<String, Object> entry : attributes.entrySet()) {
                        if (entry.getValue() != null) {
                            merged.put(entry.getKey(), copyValue(entry.getValue()));
                        }
                    }
                    recorded.attributes = merged;
                } catch (Throwable ignored) {
                    // Recording is passive.
                }
            }

            @Override
            public void setStatus(SpanStatus status) {
                if (recorded.settled) return;
                try {
                    recorded.status = copyStatus(status);
                    recorded.explicitStatus = true;
                } catch (Throwable ignored) {
                    // Recording is passive.
                }
            }
        };

        CompletionStage<T> result;
        try {
            result = callback.apply(span);
        } catch (Throwable error) {
            settle(recorded, true, error);
            CompletableFuture<T> future = new CompletableFuture<>();
            future.completeExceptionally(error);
            return future;
        }
        if (result == null) {
            settle(recorded, false, null);
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<T> future = new CompletableFuture<>();
        result.whenComplete((value, error) -> {
            if (error == null) {
                settle(recorded, false, null);
                future.complete(value);
            } else {
                settle(recorded, true, error);
                future.completeExceptionally(error);
            }
        });
        return future;
    }

    private void settle(MutableSpan span, boolean failed, Throwable error) {
        if (span.settled) return;
        if (failed && !span.explicitStatus) span.status = automaticErrorStatus(error);
        span.settled = true;
        span.endSequence = nextEndSequence++;
    }

    private static Map<String, Object> copyAttributes(Map<String, Object> attributes) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (attributes == null) return copy;
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            if (entry.getValue() != null) copy.put(entry.getKey(), copyValue(entry.getValue()));
        }
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof List<?> list) return new ArrayList<>(list);
        return value;
    }

    private static SpanStatus copyStatus(SpanStatus status) {
        if (status.isOk()) return SpanStatus.ok();
        if (status.errorName() == null) return SpanStatus.error();
        return SpanStatus.error(status.errorName(), status.errorMessage());
    }

    private static SpanStatus automaticErrorStatus(Throwable error) {
        if (error instanceof Exception exception) {
            String message = exception.getMessage() == null ? "" : exception.getMessage();
            return SpanStatus.error(exception.getClass().getSimpleName(), message);
        }
        return SpanStatus.error();
    }

    private static final class MutableEvent {
        final String name;
        final Map<String, Object> attributes;

        MutableEvent(String name, Map<String, Object> attributes) {
            this.name = name;
            this.attributes = attributes;
        }

        RecordedTelemetryEvent snapshot() {
            return new RecordedTelemetryEvent(name, copyAttributes(attributes));
        }
    }

    private static final class MutableSpan {
        final int id;
        final Integer parentId;
        final String name;
        Map<String, Object> attributes;
        final List<MutableEvent> events = new ArrayList<>();
        SpanStatus status = SpanStatus.ok();
        boolean explicitStatus;
        boolean settled;
        Integer endSequence;

        MutableSpan(int id, Integer parentId, SpanOptions options) {
            this.id = id;
            this.parentId = parentId;
            this.name = options.name();
            this.attributes = copyAttributes(options.attributes());
        }

        RecordedTelemetrySpan snapshot() {
            List<RecordedTelemetryEvent> copiedEvents = new ArrayList<>(events.size());
            for (MutableEvent event : events) copiedEvents.add(event.snapshot());
            return new RecordedTelemetrySpan(
                id,
                parentId,
                name,
                copyAttributes(attributes),
                List.copyOf(copiedEvents),
                copyStatus(status),
                settled,
                endSequence);
        }
    }
}
