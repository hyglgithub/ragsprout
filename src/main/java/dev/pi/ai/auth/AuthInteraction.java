package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

/**
 * Login interaction callbacks serving both api-key and OAuth flows (port of
 * pi-ai {@code AuthInteraction}).
 */
public interface AuthInteraction {

    AbortSignal signal();

    String prompt(AuthPrompt prompt) throws Exception;

    void notify(AuthEvent event);
}