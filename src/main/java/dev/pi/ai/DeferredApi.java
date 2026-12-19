package dev.pi.ai;

import java.util.concurrent.CompletableFuture;

/**
 * Deferred-response capability contract for a provider/API implementation
 * (port of pi-ai {@code ProviderStreams.fetchDeferred/cancelDeferred}).
 */
public interface DeferredApi {

    AssistantMessageEventStream fetchDeferred(Model model, DeferredHandle handle, DeferredFetchOptions options);

    default CompletableFuture<Void> cancelDeferred(Model model, DeferredHandle handle, DeferredCancelOptions options) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("API cannot cancel deferred responses"));
    }
}
