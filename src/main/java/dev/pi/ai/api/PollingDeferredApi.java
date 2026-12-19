package dev.pi.ai.api;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.DeferredApi;
import dev.pi.ai.DeferredCancelOptions;
import dev.pi.ai.DeferredFetchOptions;
import dev.pi.ai.DeferredHandle;
import dev.pi.ai.Model;
import dev.pi.ai.StopReason;
import dev.pi.ai.http.SseHttp;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Generic poll-based deferred-response implementation.
 *
 * <p>Provider adapters with asynchronous response endpoints can extend this
 * class and supply only the endpoint, request headers, and response decoder.
 * It honors {@link DeferredHandle#pollAfterMs()}, expiry, abort, and retryable
 * HTTP failures without inventing a provider-specific wire format.</p>
 */
public abstract class PollingDeferredApi implements DeferredApi {

    private final SseHttp http;

    protected PollingDeferredApi(SseHttp http) {
        this.http = http;
    }

    /** Absolute URL used to poll a deferred handle. */
    protected abstract String endpointUrl(Model model, DeferredHandle handle);

    /** Provider request headers, already merged with model/option headers. */
    protected Map<String, String> requestHeaders(Model model, DeferredHandle handle,
            DeferredFetchOptions options) {
        return Map.of();
    }

    /** Decodes a completed provider response body into a final message. */
    protected abstract AssistantMessage decodeResponse(DeferredHandle handle, String body) throws Exception;

    @Override
    public AssistantMessageEventStream fetchDeferred(Model model, DeferredHandle handle,
            DeferredFetchOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        DeferredFetchOptions effective = options == null ? new DeferredFetchOptions() : options;
        CompletableFuture.runAsync(() -> pollLoop(model, handle, effective, stream));
        return stream;
    }

    private void pollLoop(Model model, DeferredHandle handle, DeferredFetchOptions options,
            AssistantMessageEventStream stream) {
        AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
        try {
            AbortSignal signal = options.signal();
            long delay = options.waitMs() > 0
                    ? options.waitMs()
                    : handle.pollAfterMs() == null ? 0L : handle.pollAfterMs();
            if (delay > 0) {
                TimeUnit.MILLISECONDS.sleep(delay);
            }
            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (handle.expiresAt() != null && System.currentTimeMillis() >= handle.expiresAt()) {
                throw new IllegalStateException("Deferred response expired: " + handle.id());
            }

            Map<String, String> headers = new LinkedHashMap<>(model.headers());
            headers.putAll(requestHeaders(model, handle, options));
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            SseHttp.SseResponse response = http.get(endpointUrl(model, handle), headers,
                    signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }
            AssistantMessage message = decodeResponse(handle, response.bodyText());
            if (message.stopReason == null) {
                message.stopReason = StopReason.STOP;
            }
            stream.push(new AssistantMessageEvent.Done(message.stopReason, message));
        } catch (Exception failure) {
            AbortSignal signal = options.signal();
            error.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            error.errorMessage = failure.getMessage() == null ? String.valueOf(failure) : failure.getMessage();
            stream.push(new AssistantMessageEvent.ErrorEvent(error.stopReason, error));
        } finally {
            stream.end(null);
        }
    }

    @Override
    public CompletableFuture<Void> cancelDeferred(Model model, DeferredHandle handle,
            DeferredCancelOptions options) {
        return CompletableFuture.completedFuture(null);
    }
}
