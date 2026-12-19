package dev.pi.ai;

import dev.pi.ai.auth.GithubCopilotOAuth;
import dev.pi.ai.auth.KimiCodingOAuth;
import dev.pi.ai.auth.OAuthAuth;
import dev.pi.ai.auth.OAuthFlowLoaders;
import dev.pi.ai.auth.OpenAICodexOAuth;
import dev.pi.ai.auth.OpenRouterOAuth;
import dev.pi.ai.auth.RadiusOAuth;
import dev.pi.ai.auth.XaiOAuth;
import dev.pi.ai.auth.AnthropicOAuth;

/**
 * Statically embedded OAuth flow registration (port of pi-ai
 * {@code bun-oauth.ts}). The Java runtime links these flows directly.
 */
public final class BunOAuth {

    private BunOAuth() {
    }

    public static void registerBunOAuthFlows() {
        OAuthFlowLoaders.registerBundledOAuthFlowLoaders(new OAuthFlowLoaders.BundledLoaders() {
            @Override public OAuthAuth anthropic() {
                return new AnthropicOAuth();
            }

            @Override public OAuthAuth openaiCodex() {
                return new OpenAICodexOAuth();
            }

            @Override public OAuthAuth githubCopilot() {
                return new GithubCopilotOAuth();
            }

            @Override public OAuthAuth openrouter() {
                return new OpenRouterOAuth();
            }

            @Override public OAuthAuth kimiCoding() {
                return new KimiCodingOAuth();
            }

            @Override public OAuthAuth xai() {
                return new XaiOAuth();
            }

            @Override public OAuthAuth radius(String name, String gateway) {
                return RadiusOAuth.create(name, gateway);
            }
        });
    }
}
