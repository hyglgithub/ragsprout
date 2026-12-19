package dev.pi.ai;

import java.util.Map;

/** Options for image-generation requests. */
public final class ImagesOptions {

    private String apiKey;
    private AbortSignal signal;
    private Integer maxRetries;
    private Long timeoutMs;
    private Map<String, String> headers = Map.of();

    public String apiKey() {
        return apiKey;
    }

    public ImagesOptions apiKey(String value) {
        this.apiKey = value;
        return this;
    }

    public AbortSignal signal() {
        return signal;
    }

    public ImagesOptions signal(AbortSignal value) {
        this.signal = value;
        return this;
    }

    public Integer maxRetries() {
        return maxRetries;
    }

    public ImagesOptions maxRetries(Integer value) {
        this.maxRetries = value;
        return this;
    }

    public Long timeoutMs() {
        return timeoutMs;
    }

    public ImagesOptions timeoutMs(Long value) {
        this.timeoutMs = value;
        return this;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public ImagesOptions headers(Map<String, String> value) {
        this.headers = value == null ? Map.of() : value;
        return this;
    }
}
