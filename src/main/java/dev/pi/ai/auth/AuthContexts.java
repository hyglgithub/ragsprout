package dev.pi.ai.auth;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Default auth contexts (port of pi-ai {@code auth/context.ts}).
 */
public final class AuthContexts {

    private AuthContexts() {
    }

    public static AuthContext environment() {
        return new AuthContext() {
            @Override
            public String env(String name) {
                String value = System.getenv(name);
                return value == null || value.isBlank() ? null : value;
            }

            @Override
            public boolean fileExists(String path) {
                try {
                    String resolved = path;
                    if (resolved.startsWith("~")) {
                        resolved = System.getProperty("user.home", "") + resolved.substring(1);
                    }
                    return Files.exists(Path.of(resolved));
                } catch (RuntimeException e) {
                    return false;
                }
            }
        };
    }
}