package dev.pi.ai.auth;

/** Authentication method selector (port of pi-ai {@code AuthType}). */
public enum AuthType {
    API_KEY,
    OAUTH;

    public String wireName() {
        return name().toLowerCase();
    }
}