package dev.pi.ai.auth;

/**
 * Non-secret availability check (port of pi-ai {@code AuthCheck}).
 */
public record AuthCheck(String source, AuthType type) {
}