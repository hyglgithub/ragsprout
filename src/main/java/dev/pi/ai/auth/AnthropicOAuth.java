package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Anthropic OAuth flow (Claude Pro/Max), port of pi-ai
 * {@code auth/oauth/anthropic.ts}. CLI-only callback server.
 */
public final class AnthropicOAuth implements OAuthAuth {

    private static final String CLIENT_ID = new String(Base64.getDecoder().decode(
            "OWQxYzI1MGEtZTYxYi00NGQ5LTg4ZWQtNTk0NGQxOTYyZjVl"), StandardCharsets.UTF_8);
    private static final String AUTHORIZE_URL = "https://claude.ai/oauth/authorize";
    private static final String TOKEN_URL = "https://platform.claude.com/v1/oauth/token";
    private static final String SCOPES =
            "org:create_api_key user:profile user:inference user:sessions:claude_code user:mcp_servers user:file_upload";

    private final String tokenUrl;
    private final String authorizeUrl;
    private final OAuthCallbackServer.Config callbackConfig;

    public AnthropicOAuth() {
        this(TOKEN_URL, AUTHORIZE_URL, callbackHost(), 53692, "/callback");
    }

    AnthropicOAuth(String tokenUrl, String authorizeUrl, String callbackHost, int callbackPort, String callbackPath) {
        this.tokenUrl = tokenUrl;
        this.authorizeUrl = authorizeUrl;
        this.callbackConfig = new OAuthCallbackServer.Config(callbackHost, callbackPort, callbackPath, null);
    }

    private static String callbackHost() {
        String value = System.getenv("PI_OAUTH_CALLBACK_HOST");
        return value == null || value.isBlank() ? "127.0.0.1" : value;
    }

    @Override
    public String name() {
        return "Anthropic (Claude Pro/Max)";
    }

    @Override
    public boolean isSubscription() {
        return true;
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        interaction.signal().check();
        Pkce.Pair pair = Pkce.generate();
        OAuthCallbackServer.Config serverConfig = new OAuthCallbackServer.Config(
                callbackConfig.host(), callbackConfig.port(), callbackConfig.path(), pair.verifier());
        OAuthCallbackServer server = new OAuthCallbackServer(serverConfig);
        server.start();
        AbortSignal manualAbort = new AbortSignal();
        Runnable onAbort = () -> {
            server.cancelWait();
            manualAbort.abort();
        };
        interaction.signal().addListener(ignored -> onAbort.run());
        if (interaction.signal().isAborted()) {
            onAbort.run();
        }

        try {
            String redirectUri = server.redirectUri();
            interaction.notify(new AuthEvent.AuthUrl(buildAuthUrl(pair.challenge(), pair.verifier(), redirectUri),
                    "Complete login in your browser. If the browser is on another machine, paste the final redirect URL here."));

            CompletableFuture<String> manualFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return interaction.prompt(new AuthPrompt.ManualCode(
                            "Complete login in your browser, or paste the authorization code / redirect URL here:",
                            redirectUri, manualAbort));
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            manualFuture.whenComplete((ignored, error) -> server.cancelWait());

            OAuthCallbackServer.Result callback = server.waitForCode();
            String manualInput = null;
            Throwable manualError = null;
            if (callback == null) {
                try {
                    manualInput = manualFuture.get();
                } catch (ExecutionException e) {
                    manualError = e.getCause();
                }
            } else {
                manualAbort.abort();
                manualFuture.cancel(true);
            }

            if (manualError != null) {
                if (manualError instanceof Exception exception) {
                    throw exception;
                }
                throw new AuthException("auth", String.valueOf(manualError), manualError);
            }

            String code = null;
            String state = null;
            if (callback != null && callback.code() != null) {
                code = callback.code();
                state = callback.state();
            } else if (manualInput != null) {
                ParsedInput parsed = parseAuthorizationInput(manualInput);
                if (parsed.state() != null && !pair.verifier().equals(parsed.state())) {
                    throw new AuthException("auth", "OAuth state mismatch");
                }
                code = parsed.code();
                state = parsed.state() == null ? pair.verifier() : parsed.state();
            }

            if (code == null) {
                throw new AuthException("auth", "Missing authorization code");
            }
            if (state == null) {
                throw new AuthException("auth", "Missing OAuth state");
            }
            interaction.notify(new AuthEvent.Progress("Exchanging authorization code for tokens..."));
            return exchangeAuthorizationCode(code, state, pair.verifier(), redirectUri, interaction.signal());
        } finally {
            manualAbort.abort();
            server.close();
        }
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        String body;
        try {
            body = OAuthHttp.postJson(tokenUrl, Map.of(
                    "grant_type", "refresh_token",
                    "client_id", CLIENT_ID,
                    "refresh_token", credential.refresh()), signal, 30_000);
        } catch (Exception e) {
            throw new AuthException("oauth", "Anthropic token refresh request failed. url=" + tokenUrl
                    + "; details=" + describe(e), e);
        }

        JsonNode data;
        try {
            data = Json.parse(body);
        } catch (RuntimeException e) {
            throw new AuthException("oauth", "Anthropic token refresh returned invalid JSON. url=" + tokenUrl
                    + "; body=" + body + "; details=" + describe(e), e);
        }
        return credential(data);
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return ModelAuth.apiKey(credential.access());
    }

    Credential.OAuthCredential exchangeAuthorizationCode(String code, String state, String verifier,
            String redirectUri, AbortSignal signal) throws Exception {
        String body;
        try {
            body = OAuthHttp.postJson(tokenUrl, Map.of(
                    "grant_type", "authorization_code",
                    "client_id", CLIENT_ID,
                    "code", code,
                    "state", state,
                    "redirect_uri", redirectUri,
                    "code_verifier", verifier), signal, 30_000);
        } catch (Exception e) {
            throw new AuthException("oauth",
                    "Token exchange request failed. url=" + tokenUrl + "; redirect_uri=" + redirectUri
                            + "; response_type=authorization_code; details=" + describe(e), e);
        }

        JsonNode data;
        try {
            data = Json.parse(body);
        } catch (RuntimeException e) {
            throw new AuthException("oauth", "Token exchange returned invalid JSON. url=" + tokenUrl
                    + "; body=" + body + "; details=" + describe(e), e);
        }
        return credential(data);
    }

    private static Credential.OAuthCredential credential(JsonNode data) {
        long expiresIn = data.path("expires_in").asLong();
        return new Credential.OAuthCredential(
                data.path("refresh_token").asText(),
                data.path("access_token").asText(),
                System.currentTimeMillis() + expiresIn * 1000 - 5 * 60 * 1000);
    }

    private String buildAuthUrl(String challenge, String verifier, String redirectUri) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("code", "true");
        params.put("client_id", CLIENT_ID);
        params.put("response_type", "code");
        params.put("redirect_uri", redirectUri);
        params.put("scope", SCOPES);
        params.put("code_challenge", challenge);
        params.put("code_challenge_method", "S256");
        params.put("state", verifier);
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
        }
        return authorizeUrl + "?" + query;
    }

    static ParsedInput parseAuthorizationInput(String input) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) {
            return new ParsedInput(null, null);
        }

        try {
            URI uri = new URI(value);
            if (uri.getScheme() != null) {
                Map<String, String> params = OAuthCallbackServer.parseQuery(uri.getRawQuery());
                return new ParsedInput(params.get("code"), params.get("state"));
            }
        } catch (Exception ignored) {
            // not a URL
        }

        if (value.contains("#")) {
            String[] parts = value.split("#", 2);
            return new ParsedInput(parts.length > 0 ? parts[0] : null, parts.length > 1 ? parts[1] : null);
        }

        if (value.contains("code=")) {
            Map<String, String> params = OAuthCallbackServer.parseQuery(value);
            return new ParsedInput(params.get("code"), params.get("state"));
        }

        return new ParsedInput(value, null);
    }

    record ParsedInput(String code, String state) {
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "null";
        }
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }
}