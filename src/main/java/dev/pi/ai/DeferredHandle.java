package dev.pi.ai;

/**
 * Provider token for resuming a deferred response (port of pi-ai
 * DeferredHandle).
 */
public record DeferredHandle(
        String provider,
        String modelId,
        String api,
        String id,
        Long expiresAt,
        Long pollAfterMs,
        Object data) {
}
