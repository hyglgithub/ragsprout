package dev.pi.ai.auth;

import java.util.Map;

/**
 * One type-tagged stored credential per provider (port of pi-ai
 * {@code Credential}).
 */
public sealed interface Credential permits Credential.ApiKeyCredential, Credential.OAuthCredential {

    record ApiKeyCredential(String key, Map<String, String> env) implements Credential {
        public ApiKeyCredential {
            env = env == null ? Map.of() : Map.copyOf(env);
        }

        public ApiKeyCredential(String key) {
            this(key, Map.of());
        }
    }

    record OAuthCredential(String refresh, String access, long expires, String accountId,
            String enterpriseDomain, java.util.List<String> availableModelIds) implements Credential {
        public OAuthCredential {
            availableModelIds = availableModelIds == null ? java.util.List.of() : java.util.List.copyOf(availableModelIds);
        }

        public OAuthCredential(String refresh, String access, long expires) {
            this(refresh, access, expires, null, null, java.util.List.of());
        }

        public OAuthCredential(String refresh, String access, long expires, String accountId) {
            this(refresh, access, expires, accountId, null, java.util.List.of());
        }
    }

    static String type(Credential credential) {
        if (credential instanceof ApiKeyCredential) {
            return "api_key";
        }
        return "oauth";
    }
}