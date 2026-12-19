package dev.pi.ai.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bundled OAuth flow loader registry (port of pi-ai
 * {@code auth/oauth/load.ts}). Java linkers cannot use dynamic module imports,
 * so loaders are static factory references.
 */
public final class OAuthFlowLoaders {

    @FunctionalInterface
    public interface Loader<T> {
        T load() throws Exception;
    }

    public interface BundledLoaders {
        OAuthAuth anthropic() throws Exception;

        OAuthAuth openaiCodex() throws Exception;

        OAuthAuth githubCopilot() throws Exception;

        OAuthAuth openrouter() throws Exception;

        OAuthAuth kimiCoding() throws Exception;

        OAuthAuth xai() throws Exception;

        OAuthAuth radius(String name, String gateway) throws Exception;
    }

    private static volatile BundledLoaders bundled;
    private static final Map<String, Loader<OAuthAuth>> LOADERS = new ConcurrentHashMap<>();

    private OAuthFlowLoaders() {
    }

    public static void registerBundledOAuthFlowLoaders(BundledLoaders loaders) {
        bundled = loaders;
    }

    public static OAuthAuth loadAnthropicOAuth() throws Exception {
        if (bundled != null) return bundled.anthropic();
        return load("anthropic", () -> new AnthropicOAuth());
    }

    public static OAuthAuth loadOpenAICodexOAuth() throws Exception {
        if (bundled != null) return bundled.openaiCodex();
        return load("openai-codex", OpenAICodexOAuth::new);
    }

    public static OAuthAuth loadGitHubCopilotOAuth() throws Exception {
        if (bundled != null) return bundled.githubCopilot();
        return load("github-copilot", GithubCopilotOAuth::new);
    }

    public static OAuthAuth loadOpenRouterOAuth() throws Exception {
        if (bundled != null) return bundled.openrouter();
        return load("openrouter", OpenRouterOAuth::new);
    }

    public static OAuthAuth loadKimiCodingOAuth() throws Exception {
        if (bundled != null) return bundled.kimiCoding();
        return load("kimi-coding", KimiCodingOAuth::new);
    }

    public static OAuthAuth loadXaiOAuth() throws Exception {
        if (bundled != null) return bundled.xai();
        return load("xai", XaiOAuth::new);
    }

    public static OAuthAuth loadRadiusOAuth(String name, String gateway) throws Exception {
        if (bundled != null) return bundled.radius(name, gateway);
        return load("radius", () -> RadiusOAuth.create(name, gateway));
    }

    public static void register(String name, Loader<OAuthAuth> loader) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("OAuth flow name must not be blank");
        }
        if (loader == null) {
            throw new IllegalArgumentException("OAuth flow loader must not be null");
        }
        LOADERS.put(name, loader);
    }

    private static OAuthAuth load(String name, Loader<OAuthAuth> defaultLoader) throws Exception {
        Loader<OAuthAuth> loader = LOADERS.get(name);
        return (loader == null ? defaultLoader : loader).load();
    }
}
