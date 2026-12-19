package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

import java.util.Map;

/**
 * Auth resolution overrides (port of pi-ai
 * {@code AuthResolutionOverrides}).
 */
public record AuthResolutionOverrides(String apiKey, Map<String, String> env,
        Long minOAuthValidityMs, AbortSignal signal) {

    public AuthResolutionOverrides {
        env = env == null ? Map.of() : Map.copyOf(env);
    }

    public AuthResolutionOverrides() {
        this(null, Map.of(), null, new AbortSignal());
    }
}