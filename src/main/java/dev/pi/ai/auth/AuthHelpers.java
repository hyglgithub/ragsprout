package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

/**
 * Standard API-key auth factory (port of pi-ai {@code auth/helpers.ts}).
 */
public final class AuthHelpers {

    private AuthHelpers() {
    }

    public static ApiKeyAuth envApiKeyAuth(String name, String... envVars) {
        return new ApiKeyAuth() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Credential.ApiKeyCredential login(AuthInteraction interaction) throws Exception {
                interaction.signal().check();
                String key = interaction.prompt(new AuthPrompt.Secret(
                        "Enter " + name, null, interaction.signal()));
                interaction.signal().check();
                return new Credential.ApiKeyCredential(key);
            }

            @Override
            public AuthResult resolve(ResolveInput input) throws Exception {
                input.signal().check();
                if (input.credential() != null && input.credential().key() != null) {
                    return new AuthResult(ModelAuth.apiKey(input.credential().key()),
                            input.credential().env(), "stored credential");
                }
                for (String envVar : envVars) {
                    String value = input.ctx().env(envVar);
                    input.signal().check();
                    if (value != null) {
                        return new AuthResult(ModelAuth.apiKey(value), envVar);
                    }
                }
                return null;
            }
        };
    }
}