package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * OpenRouter OAuth PKCE flow (port of pi-ai
 * {@code auth/oauth/openrouter.ts}). The callback is exchanged for a
 * permanent API key and stored as an OAuth credential with an empty refresh
 * token and effectively indefinite expiry.
 */
public final class OpenRouterOAuth implements OAuthAuth {

    private static final String AUTHORIZE_URL = "https://openrouter.ai/auth";
    private static final String TOKEN_URL = "https://openrouter.ai/api/v1/auth/keys";

    private final String tokenUrl;
    private final String authorizeUrl;
    private final String callbackHost;

    public OpenRouterOAuth() {
        this(TOKEN_URL, AUTHORIZE_URL, callbackHost());
    }

    OpenRouterOAuth(String tokenUrl, String authorizeUrl, String callbackHost) {
        this.tokenUrl = tokenUrl;
        this.authorizeUrl = authorizeUrl;
        this.callbackHost = callbackHost;
    }

    private static String callbackHost() {
        String value = System.getenv("PI_OAUTH_CALLBACK_HOST");
        return value == null || value.isBlank() ? "127.0.0.1" : value;
    }

    @Override
    public String name() {
        return "OpenRouter OAuth";
    }

    @Override
    public String loginLabel() {
        return "Sign in with OpenRouter";
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        interaction.signal().check();
        Pkce.Pair pair = Pkce.generate();
        String callbackPath = "/oauth/callback/" + UUID.randomUUID();
        OpenRouterCallbackServer callback = new OpenRouterCallbackServer(new OpenRouterCallbackServer.Config(
                callbackHost, callbackPath, pair.verifier(), interaction.signal(), tokenUrl));
        callback.start();
        AbortSignal manualAbort = new AbortSignal();

        try {
            interaction.notify(new AuthEvent.Progress(
                    "Listening for OpenRouter OAuth callback on " + callback.callbackUrl()));
            interaction.notify(new AuthEvent.AuthUrl(buildAuthorizeUrl(callback.callbackUrl(), pair.challenge()),
                    "Complete sign-in in your browser. If the browser is on another machine, paste the final redirect URL here."));

            CompletableFuture<String> manualFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return interaction.prompt(new AuthPrompt.ManualCode(
                            "Complete sign-in in your browser, or paste the authorization code / redirect URL here:",
                            callback.callbackUrl(), manualAbort));
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            manualFuture.whenComplete((ignored, error) -> callback.cancelWait());

            Credential.OAuthCredential credential = callback.waitForCredential();
            if (credential != null) {
                manualAbort.abort();
                manualFuture.cancel(true);
                return credential;
            }

            String manualInput = null;
            Throwable manualError = null;
            try {
                manualInput = manualFuture.get();
            } catch (ExecutionException e) {
                manualError = e.getCause();
            }
            if (manualError != null) {
                if (manualError instanceof Exception exception) {
                    throw exception;
                }
                throw new AuthException("auth", String.valueOf(manualError), manualError);
            }

            String code = parseAuthorizationInput(manualInput);
            if (code == null) {
                throw new AuthException("auth", "Missing authorization code");
            }
            interaction.notify(new AuthEvent.Progress("Exchanging authorization code for an API key..."));
            return exchangeAuthorizationCode(tokenUrl, code, pair.verifier(), interaction.signal());
        } finally {
            manualAbort.abort();
            callback.close();
        }
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal) {
        return credential;
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return ModelAuth.apiKey(credential.access());
    }

    static Credential.OAuthCredential exchangeAuthorizationCode(String tokenUrl, String code, String verifier,
            AbortSignal signal) throws Exception {
        if (signal.isAborted()) {
            throw new AuthException("auth", "Login cancelled");
        }
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postJsonResponse(tokenUrl, Map.of(
                    "code", code,
                    "code_verifier", verifier,
                    "code_challenge_method", "S256"), signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }

        JsonNode body = Json.tryParse(response.body());
        if (response.status() < 200 || response.status() >= 300) {
            String detail = errorDetail(body);
            throw new AuthException("auth", "OpenRouter OAuth key exchange failed (HTTP " + response.status() + ")"
                    + (detail == null ? "" : ": " + detail));
        }

        if (body == null || !body.hasNonNull("key") || body.get("key").asText().isEmpty()) {
            throw new AuthException("auth", "OpenRouter OAuth response carries no \"key\"");
        }
        return new Credential.OAuthCredential("", body.get("key").asText(), Long.MAX_VALUE);
    }

    static String parseAuthorizationInput(String input) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) {
            return null;
        }

        try {
            URI uri = new URI(value);
            if (uri.getScheme() != null) {
                return OAuthCallbackServer.parseQuery(uri.getRawQuery()).get("code");
            }
        } catch (Exception ignored) {
            // not a URL
        }

        if (value.contains("code=")) {
            return OAuthCallbackServer.parseQuery(value).get("code");
        }

        return value;
    }

    private String buildAuthorizeUrl(String callbackUrl, String challenge) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("callback_url", callbackUrl);
        params.put("code_challenge", challenge);
        params.put("code_challenge_method", "S256");
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
        }
        return authorizeUrl + "?" + query;
    }

    private static String errorDetail(JsonNode body) {
        if (body == null) {
            return null;
        }
        if (body.hasNonNull("error_description")) {
            return body.get("error_description").asText();
        }
        if (body.hasNonNull("message")) {
            return body.get("message").asText();
        }
        if (body.hasNonNull("error")) {
            JsonNode error = body.get("error");
            if (error.isTextual()) {
                return error.asText();
            }
            if (error.isObject() && error.hasNonNull("message")) {
                return error.get("message").asText();
            }
        }
        return null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}