package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

/**
 * API-key auth: stored key/provider env plus ambient sources (port of pi-ai
 * {@code ApiKeyAuth}).
 */
public interface ApiKeyAuth {

    String name();

    default Credential.ApiKeyCredential login(AuthInteraction interaction) throws Exception {
        throw new UnsupportedOperationException(name() + " does not support interactive login");
    }

    default AuthCheck check(CheckInput input) throws Exception {
        return null;
    }

    AuthResult resolve(ResolveInput input) throws Exception;

    record CheckInput(AuthContext ctx, Credential.ApiKeyCredential credential, AbortSignal signal) {
    }

    record ResolveInput(AuthContext ctx, Credential.ApiKeyCredential credential, AbortSignal signal) {
    }
}