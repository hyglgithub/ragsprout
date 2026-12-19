package dev.pi.ai;

import java.util.Map;

/**
 * Options for provider stream calls.
 *
 * <p>Port of pi-ai StreamOptions + SimpleStreamOptions (core fields). The
 * {@code reasoning} level is the provider-neutral thinking selector used by
 * {@code streamSimple}.</p>
 */
public final class StreamOptions {

    /** Port of pi-ai ThinkingLevel ("off" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max"). */
    public enum ThinkingLevel {
        OFF("off"), MINIMAL("minimal"), LOW("low"), MEDIUM("medium"), HIGH("high"), XHIGH("xhigh"), MAX("max");

        private final String wireName;

        ThinkingLevel(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** Port of pi-ai CacheRetention. */
    public enum CacheRetention { NONE, SHORT, LONG }

    public enum ToolChoice { AUTO, NONE }

    private String apiKey;
    private Double temperature;
    private Long maxTokens;
    private ThinkingLevel reasoning;
    private ToolChoice toolChoice;
    private AbortSignal signal;
    private Integer maxRetries;
    private Long timeoutMs;
    private Map<String, String> headers = Map.of();
    private CacheRetention cacheRetention;
    private String project;
    private String location;

    public String apiKey() {
        return apiKey;
    }

    public StreamOptions apiKey(String value) {
        this.apiKey = value;
        return this;
    }

    public Double temperature() {
        return temperature;
    }

    public StreamOptions temperature(Double value) {
        this.temperature = value;
        return this;
    }

    public Long maxTokens() {
        return maxTokens;
    }

    public StreamOptions maxTokens(Long value) {
        this.maxTokens = value;
        return this;
    }

    public ThinkingLevel reasoning() {
        return reasoning;
    }

    public StreamOptions reasoning(ThinkingLevel value) {
        this.reasoning = value;
        return this;
    }

    public ToolChoice toolChoice() {
        return toolChoice;
    }

    public StreamOptions toolChoice(ToolChoice value) {
        this.toolChoice = value;
        return this;
    }

    public AbortSignal signal() {
        return signal;
    }

    public StreamOptions signal(AbortSignal value) {
        this.signal = value;
        return this;
    }

    public Integer maxRetries() {
        return maxRetries;
    }

    public StreamOptions maxRetries(Integer value) {
        this.maxRetries = value;
        return this;
    }

    public Long timeoutMs() {
        return timeoutMs;
    }

    public StreamOptions timeoutMs(Long value) {
        this.timeoutMs = value;
        return this;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public StreamOptions headers(Map<String, String> value) {
        this.headers = value == null ? Map.of() : value;
        return this;
    }

    public CacheRetention cacheRetention() {
        return cacheRetention;
    }

    public StreamOptions cacheRetention(CacheRetention value) {
        this.cacheRetention = value;
        return this;
    }

    /** Optional Vertex project; usually resolved from the environment when absent. */
    public String project() {
        return project;
    }

    public StreamOptions project(String value) {
        this.project = value;
        return this;
    }

    /** Optional Vertex location; usually resolved from the environment when absent. */
    public String location() {
        return location;
    }

    public StreamOptions location(String value) {
        this.location = value;
        return this;
    }
}
