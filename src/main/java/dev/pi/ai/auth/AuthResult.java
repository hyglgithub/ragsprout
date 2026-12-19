package dev.pi.ai.auth;

import java.util.Map;

/**
 * Result of resolving auth for a model (port of pi-ai {@code AuthResult}).
 */
public record AuthResult(ModelAuth auth, Map<String, String> env, String source) {

    public AuthResult {
        env = env == null ? Map.of() : Map.copyOf(env);
    }

    public AuthResult(ModelAuth auth, String source) {
        this(auth, Map.of(), source);
    }
}