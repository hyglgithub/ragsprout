package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

/**
 * OAuth auth (port of pi-ai {@code OAuthAuth}). {@code refresh} and
 * {@code toAuth} are split so the store lock can own the refresh pattern.
 */
public interface OAuthAuth {

    String name();

    default boolean isSubscription() {
        return false;
    }

    default String loginLabel() {
        return null;
    }

    Credential.OAuthCredential login(AuthInteraction interaction) throws Exception;

    Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal) throws Exception;

    ModelAuth toAuth(Credential.OAuthCredential credential) throws Exception;
}