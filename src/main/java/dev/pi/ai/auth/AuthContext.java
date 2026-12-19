package dev.pi.ai.auth;

/**
 * Environment access for auth resolution (port of pi-ai
 * {@code AuthContext}). Injectable for tests and browsers.
 */
public interface AuthContext {

    String env(String name);

    boolean fileExists(String path);
}