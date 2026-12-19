package dev.pi.telemetry;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import dev.pi.telemetry.Telemetry.SpanFunction;
import dev.pi.telemetry.Telemetry.SpanOptions;
import dev.pi.telemetry.Telemetry.TelemetryContext;
import dev.pi.telemetry.Telemetry.TelemetrySpan;

public final class NoopTelemetry {
    private NoopTelemetry() {}

    public static final TelemetryContext CONTEXT = new TelemetryContext() {
        private final TelemetrySpan span = new TelemetrySpan() {
            @Override
            public void addEvent(String name, Map<String, Object> attributes) {}

            @Override
            public void setAttributes(Map<String, Object> attributes) {}

            @Override
            public void setStatus(Telemetry.SpanStatus status) {}

            @Override
            public <T> CompletableFuture<T> startSpan(SpanOptions options, SpanFunction<T> callback) {
                try {
                    CompletionStage<T> stage = callback.apply(this);
                    return stage == null
                        ? CompletableFuture.completedFuture(null)
                        : stage.toCompletableFuture();
                } catch (Throwable error) {
                    CompletableFuture<T> future = new CompletableFuture<>();
                    future.completeExceptionally(error);
                    return future;
                }
            }
        };

        @Override
        public <T> CompletableFuture<T> startSpan(SpanOptions options, SpanFunction<T> callback) {
            try {
                CompletionStage<T> stage = callback.apply(span);
                return stage == null
                    ? CompletableFuture.completedFuture(null)
                    : stage.toCompletableFuture();
            } catch (Throwable error) {
                CompletableFuture<T> future = new CompletableFuture<>();
                future.completeExceptionally(error);
                return future;
            }
        }
    };
}
