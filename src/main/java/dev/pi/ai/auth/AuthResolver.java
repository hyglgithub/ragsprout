package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Shared auth resolution for model requests (port of pi-ai
 * {@code auth/resolve.ts}). A stored credential owns the provider; ambient
 * environment is consulted only when nothing is stored.
 */
public final class AuthResolver {

    public static final long DEFAULT_OAUTH_MINIMUM_VALIDITY_MS = 5 * 60 * 1000L;

    private AuthResolver() {
    }

    public static AuthResult resolveProviderAuth(
            ProviderRef provider,
            CredentialStore credentials,
            AuthContext authContext,
            AuthResolutionOverrides overrides) {
        AuthResolutionOverrides options = overrides == null ? new AuthResolutionOverrides() : overrides;
        AbortSignal signal = options.signal() == null ? new AbortSignal() : options.signal();
        signal.check();
        AuthContext context = options.env().isEmpty()
                ? authContext : overlayEnv(authContext, options.env());

        if (options.apiKey() != null && provider.auth().apiKey() != null) {
            return resolveApiKey(provider.auth().apiKey(), provider.id(),
                    new Credential.ApiKeyCredential(options.apiKey(), options.env()), context, signal);
        }

        Credential stored = readCredential(credentials, provider.id(), signal);
        if (stored instanceof Credential.OAuthCredential oauthCredential && provider.auth().oauth() != null) {
            return resolveStoredOAuth(credentials, provider.id(), provider.auth().oauth(), oauthCredential,
                    signal, options.minOAuthValidityMs());
        }
        if (stored instanceof Credential.ApiKeyCredential apiKeyCredential && provider.auth().apiKey() != null) {
            Credential.ApiKeyCredential credential = options.env().isEmpty()
                    ? apiKeyCredential
                    : new Credential.ApiKeyCredential(apiKeyCredential.key(), merge(apiKeyCredential.env(), options.env()));
            return resolveApiKey(provider.auth().apiKey(), provider.id(), credential, context, signal);
        }
        if (stored != null) {
            return null;
        }

        return provider.auth().apiKey() == null
                ? null
                : resolveApiKey(provider.auth().apiKey(), provider.id(), null, context, signal);
    }

    public record ProviderRef(String id, ProviderAuth auth) {
    }

    private static AuthContext overlayEnv(AuthContext base, Map<String, String> env) {
        return new AuthContext() {
            @Override
            public String env(String name) {
                String value = env.get(name);
                return value == null ? base.env(name) : value;
            }

            @Override
            public boolean fileExists(String path) {
                return base.fileExists(path);
            }
        };
    }

    private static AuthResult resolveStoredOAuth(
            CredentialStore credentials,
            String providerId,
            OAuthAuth oauth,
            Credential.OAuthCredential stored,
            AbortSignal signal,
            Long minOAuthValidityMs) {
        long minimumValidityMs = Math.max(DEFAULT_OAUTH_MINIMUM_VALIDITY_MS, minOAuthValidityMs == null ? 0L : minOAuthValidityMs);
        Credential.OAuthCredential credential = stored;

        if (expiresSoon(credential, minimumValidityMs)) {
            Credential post;
            try {
                post = credentials.modify(providerId, (Function<Credential, Credential>) current -> {
                    if (!(current instanceof Credential.OAuthCredential oauthCurrent)) {
                        return null;
                    }
                    if (!expiresSoon(oauthCurrent, minimumValidityMs)) {
                        return null;
                    }
                    try {
                        return oauth.refresh(oauthCurrent, signal);
                    } catch (Exception e) {
                        throw new AuthException("oauth", "OAuth refresh failed for " + providerId, e);
                    }
                });
            } catch (AuthException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new AuthException("auth", "Credential store modify failed for " + providerId, e);
            }
            if (!(post instanceof Credential.OAuthCredential oauthPost)) {
                return null;
            }
            credential = oauthPost;
            if (minOAuthValidityMs != null && expiresSoon(credential, minimumValidityMs)) {
                throw new AuthException("oauth",
                        "OAuth refresh returned a token that expires too soon for " + providerId);
            }
        }

        try {
            return new AuthResult(oauth.toAuth(credential), "OAuth");
        } catch (Exception e) {
            throw new AuthException("oauth", "OAuth auth derivation failed for " + providerId, e);
        }
    }

    private static AuthResult resolveApiKey(
            ApiKeyAuth apiKey,
            String providerId,
            Credential.ApiKeyCredential credential,
            AuthContext context,
            AbortSignal signal) {
        try {
            return apiKey.resolve(new ApiKeyAuth.ResolveInput(context, credential, signal));
        } catch (Exception e) {
            throw new AuthException("auth", "API key auth failed for provider " + providerId, e);
        }
    }

    private static Credential readCredential(CredentialStore credentials, String providerId, AbortSignal signal) {
        signal.check();
        try {
            return credentials.read(providerId);
        } catch (RuntimeException e) {
            throw new AuthException("auth", "Credential store read failed for " + providerId, e);
        }
    }

    private static boolean expiresSoon(Credential.OAuthCredential credential, long minimumValidityMs) {
        return System.currentTimeMillis() + minimumValidityMs >= credential.expires();
    }

    private static Map<String, String> merge(Map<String, String> left, Map<String, String> right) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (left != null) {
            merged.putAll(left);
        }
        if (right != null) {
            merged.putAll(right);
        }
        return Map.copyOf(merged);
    }
}