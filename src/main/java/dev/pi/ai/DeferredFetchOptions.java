package dev.pi.ai;

import java.util.Map;

/**
 * Options for resuming a deferred response (port of pi-ai
 * {@code DeferredFetchOptions}).
 */
public final class DeferredFetchOptions {

    private String apiKey;
    private AbortSignal signal;
    private Integer maxRetries;
    private Long timeoutMs;
    private Map<String, String> headers = Map.of();
    private long waitMs;

    public String apiKey() {
        return apiKey;
    }

    public DeferredFetchOptions apiKey(String value) {
        this.apiKey = value;
        return this;
    }

    public AbortSignal signal() {
        return signal;
    }

    public DeferredFetchOptions signal(AbortSignal value) {
        this.signal = value;
        return this;
    }

    public Integer maxRetries() {
        return maxRetries;
    }

    public DeferredFetchOptions maxRetries(Integer value) {
        this.maxRetries = value;
        return this;
    }

    public Long timeoutMs() {
        return timeoutMs;
    }

    public DeferredFetchOptions timeoutMs(Long value) {
        this.timeoutMs = value;
        return this;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public DeferredFetchOptions headers(Map<String, String> value) {
        this.headers = value == null ? Map.of() : value;
        return this;
    }

    public long waitMs() {
        return waitMs;
    }

    public DeferredFetchOptions waitMs(long value) {
        this.waitMs = value;
        return this;
    }
}
