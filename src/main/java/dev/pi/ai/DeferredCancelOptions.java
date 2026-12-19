package dev.pi.ai;

import java.util.Map;

/**
 * Options for best-effort deferred-response cancellation (port of pi-ai
 * {@code DeferredCancelOptions}).
 */
public final class DeferredCancelOptions {

    private String apiKey;
    private AbortSignal signal;
    private Integer maxRetries;
    private Long timeoutMs;
    private Map<String, String> headers = Map.of();

    public String apiKey() {
        return apiKey;
    }

    public DeferredCancelOptions apiKey(String value) {
        this.apiKey = value;
        return this;
    }

    public AbortSignal signal() {
        return signal;
    }

    public DeferredCancelOptions signal(AbortSignal value) {
        this.signal = value;
        return this;
    }

    public Integer maxRetries() {
        return maxRetries;
    }

    public DeferredCancelOptions maxRetries(Integer value) {
        this.maxRetries = value;
        return this;
    }

    public Long timeoutMs() {
        return timeoutMs;
    }

    public DeferredCancelOptions timeoutMs(Long value) {
        this.timeoutMs = value;
        return this;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public DeferredCancelOptions headers(Map<String, String> value) {
        this.headers = value == null ? Map.of() : value;
        return this;
    }
}
