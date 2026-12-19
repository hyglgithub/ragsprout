package dev.pi.ai.auth;

/**
 * Provider auth: at least one of {@link #apiKey()}/{@link #oauth()} must be
 * present (port of pi-ai {@code ProviderAuth}).
 */
public record ProviderAuth(ApiKeyAuth apiKey, OAuthAuth oauth) {

    public ProviderAuth {
        if (apiKey == null && oauth == null) {
            throw new IllegalArgumentException("ProviderAuth requires apiKey or oauth");
        }
    }

    public static ProviderAuth apiKey(ApiKeyAuth apiKey) {
        return new ProviderAuth(apiKey, null);
    }

    public static ProviderAuth oauth(OAuthAuth oauth) {
        return new ProviderAuth(null, oauth);
    }
}