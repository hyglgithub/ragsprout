package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * OpenAI Codex (ChatGPT OAuth) flow, port of pi-ai
 * {@code auth/oauth/openai-codex.ts}. Supports browser and device-code login.
 */
public final class OpenAICodexOAuth implements OAuthAuth {

    private static final String CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann";
    private static final String AUTH_BASE_URL = "https://auth.openai.com";
    private static final String SCOPE = "openid profile email offline_access";
    private static final String JWT_CLAIM_PATH = "https://api.openai.com/auth";
    private static final String BROWSER_LOGIN_METHOD = "browser";
    private static final String DEVICE_CODE_LOGIN_METHOD = "device_code";
    private static final long DEVICE_CODE_TIMEOUT_SECONDS = 15 * 60;
    private static final String REDIRECT_PATH = "/auth/callback";
    private static final int REDIRECT_PORT = 1455;

    private final String authorizeUrl;
    private final String tokenUrl;
    private final String deviceUserCodeUrl;
    private final String deviceTokenUrl;
    private final String verificationUri;
    private final String redirectUri;
    private final String deviceRedirectUri;
    private final String callbackHost;

    public OpenAICodexOAuth() {
        this(AUTH_BASE_URL, callbackHost());
    }

    OpenAICodexOAuth(String authBaseUrl, String callbackHost) {
        this.authorizeUrl = authBaseUrl + "/oauth/authorize";
        this.tokenUrl = authBaseUrl + "/oauth/token";
        this.deviceUserCodeUrl = authBaseUrl + "/api/accounts/deviceauth/usercode";
        this.deviceTokenUrl = authBaseUrl + "/api/accounts/deviceauth/token";
        this.verificationUri = authBaseUrl + "/codex/device";
        this.redirectUri = "http://localhost:" + REDIRECT_PORT + REDIRECT_PATH;
        this.deviceRedirectUri = authBaseUrl + "/deviceauth/callback";
        this.callbackHost = callbackHost;
    }

    private static String callbackHost() {
        String value = System.getenv("PI_OAUTH_CALLBACK_HOST");
        return value == null || value.isBlank() ? "127.0.0.1" : value;
    }

    @Override
    public String name() {
        return "OpenAI (ChatGPT Plus/Pro)";
    }

    @Override
    public boolean isSubscription() {
        return true;
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        String method = interaction.prompt(new AuthPrompt.Select(
                "Select OpenAI Codex login method:",
                List.of(
                        new AuthPrompt.Select.Option(BROWSER_LOGIN_METHOD, "Browser login (default)", null),
                        new AuthPrompt.Select.Option(DEVICE_CODE_LOGIN_METHOD, "Device code login (headless)", null)),
                interaction.signal()));
        if (DEVICE_CODE_LOGIN_METHOD.equals(method)) {
            return loginDeviceCode(interaction);
        }
        if (!BROWSER_LOGIN_METHOD.equals(method)) {
            throw new AuthException("auth", "Unknown OpenAI Codex login method: " + method);
        }
        return loginBrowser(interaction);
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        return credentialsFromToken(refreshAccessToken(credential.refresh(), signal));
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return ModelAuth.apiKey(credential.access());
    }

    private Credential.OAuthCredential loginBrowser(AuthInteraction interaction) throws Exception {
        interaction.signal().check();
        Pkce.Pair pair = Pkce.generate();
        String state = createState();
        OAuthCallbackServer server = new OAuthCallbackServer(new OAuthCallbackServer.Config(
                callbackHost, REDIRECT_PORT, REDIRECT_PATH, state));
        server.start();
        AbortSignal manualAbort = new AbortSignal();

        try {
            interaction.notify(new AuthEvent.AuthUrl(buildAuthorizeUrl(pair.challenge(), state),
                    "A browser window should open. Complete login to finish."));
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
            if (callback != null && callback.code() != null) {
                code = callback.code();
            } else if (manualInput != null) {
                ParsedInput parsed = parseAuthorizationInput(manualInput);
                if (parsed.state() != null && !state.equals(parsed.state())) {
                    throw new AuthException("auth", "State mismatch");
                }
                code = parsed.code();
            }
            if (code == null) {
                throw new AuthException("auth", "Missing authorization code");
            }
            return exchangeAuthorizationCodeForCredentials(code, pair.verifier(), redirectUri, interaction.signal());
        } finally {
            manualAbort.abort();
            server.close();
        }
    }

    private Credential.OAuthCredential loginDeviceCode(AuthInteraction interaction) throws Exception {
        DeviceAuthInfo device = startDeviceAuth(interaction.signal());
        interaction.notify(new AuthEvent.DeviceCode(device.userCode(), verificationUri,
                device.intervalSeconds(), DEVICE_CODE_TIMEOUT_SECONDS));
        DeviceTokenSuccess code = OAuthDeviceCodePoller.poll(new OAuthDeviceCodePoller.Options<>(
                device.intervalSeconds(), DEVICE_CODE_TIMEOUT_SECONDS, true,
                () -> pollDeviceAuth(device, interaction.signal()), interaction.signal()));
        return exchangeAuthorizationCodeForCredentials(code.authorizationCode(), code.codeVerifier(),
                deviceRedirectUri, interaction.signal());
    }

    private DeviceAuthInfo startDeviceAuth(AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postJsonResponse(deviceUserCodeUrl, Map.of("client_id", CLIENT_ID), signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }

        if (response.status() == 404) {
            throw new AuthException("auth",
                    "OpenAI Codex device code login is not enabled for this server. Use browser login or verify the server URL.");
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw new AuthException("auth",
                    "OpenAI Codex device code request failed with status " + response.status()
                            + (response.body().isBlank() ? "" : ": " + response.body()));
        }

        JsonNode json = Json.parse(response.body());
        long interval = parseInterval(json);
        if (!json.hasNonNull("device_auth_id") || !json.hasNonNull("user_code") || interval < 0) {
            throw new AuthException("auth", "Invalid OpenAI Codex device code response: " + response.body());
        }
        return new DeviceAuthInfo(json.get("device_auth_id").asText(), json.get("user_code").asText(), interval);
    }

    private static long parseInterval(JsonNode json) {
        JsonNode interval = json.get("interval");
        if (interval == null || interval.isNull()) {
            return -1;
        }
        if (interval.isNumber()) {
            return interval.asLong();
        }
        try {
            return Long.parseLong(interval.asText().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private OAuthDeviceCodePoller.PollResult<DeviceTokenSuccess> pollDeviceAuth(
            DeviceAuthInfo device, AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postJsonResponse(deviceTokenUrl, Map.of(
                    "device_auth_id", device.deviceAuthId(),
                    "user_code", device.userCode()), signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }

        if (response.status() >= 200 && response.status() < 300) {
            JsonNode json = Json.parse(response.body());
            if (!json.hasNonNull("authorization_code") || !json.hasNonNull("code_verifier")) {
                return new OAuthDeviceCodePoller.PollResult.Failed<>(
                        "Invalid OpenAI Codex device auth token response: " + response.body());
            }
            return new OAuthDeviceCodePoller.PollResult.Complete<>(
                    new DeviceTokenSuccess(json.get("authorization_code").asText(), json.get("code_verifier").asText()));
        }

        if (response.status() == 403 || response.status() == 404) {
            return new OAuthDeviceCodePoller.PollResult.Pending<>();
        }

        String errorCode = deviceErrorCode(response.body());
        if ("deviceauth_authorization_pending".equals(errorCode)) {
            return new OAuthDeviceCodePoller.PollResult.Pending<>();
        }
        if ("slow_down".equals(errorCode)) {
            return new OAuthDeviceCodePoller.PollResult.SlowDown<>(null);
        }
        return new OAuthDeviceCodePoller.PollResult.Failed<>(
                "OpenAI Codex device auth failed with status " + response.status()
                        + (response.body().isBlank() ? "" : ": " + response.body()));
    }

    private static String deviceErrorCode(String body) {
        JsonNode json = Json.tryParse(body);
        if (json == null) {
            return null;
        }
        JsonNode error = json.get("error");
        if (error == null || error.isNull()) {
            return null;
        }
        if (error.isTextual()) {
            return error.asText();
        }
        if (error.isObject() && error.hasNonNull("code")) {
            return error.get("code").asText();
        }
        return null;
    }

    Credential.OAuthCredential exchangeAuthorizationCodeForCredentials(String code, String verifier,
            String redirectUri, AbortSignal signal) throws Exception {
        return credentialsFromToken(exchangeAuthorizationCode(code, verifier, redirectUri, signal));
    }

    private OAuthToken exchangeAuthorizationCode(String code, String verifier, String redirectUri,
            AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response = OAuthHttp.postFormResponse(tokenUrl, Map.of(
                "grant_type", "authorization_code",
                "client_id", CLIENT_ID,
                "code", code,
                "code_verifier", verifier,
                "redirect_uri", redirectUri), signal, 30_000);
        return readTokenResponse(response, "exchange");
    }

    private OAuthToken refreshAccessToken(String refreshToken, AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postFormResponse(tokenUrl, Map.of(
                    "grant_type", "refresh_token",
                    "refresh_token", refreshToken,
                    "client_id", CLIENT_ID), signal, 30_000);
        } catch (Exception e) {
            throw new AuthException("auth", "OpenAI Codex token refresh error: " + describe(e), e);
        }
        return readTokenResponse(response, "refresh");
    }

    private static OAuthToken readTokenResponse(OAuthHttp.JsonResponse response, String operation) {
        if (response.status() < 200 || response.status() >= 300) {
            throw new AuthException("auth", "OpenAI Codex token " + operation + " failed ("
                    + response.status() + "): " + response.body());
        }
        JsonNode json = Json.parse(response.body());
        if (!json.hasNonNull("access_token") || !json.hasNonNull("refresh_token") || !json.hasNonNull("expires_in")) {
            throw new AuthException("auth", "OpenAI Codex token " + operation
                    + " response missing fields: " + response.body());
        }
        return new OAuthToken(json.get("access_token").asText(), json.get("refresh_token").asText(),
                json.get("expires_in").asLong());
    }

    private static Credential.OAuthCredential credentialsFromToken(OAuthToken token) {
        String accountId = accountIdFromAccessToken(token.access());
        if (accountId == null) {
            throw new AuthException("auth", "Failed to extract accountId from token");
        }
        return new Credential.OAuthCredential(token.refresh(), token.access(),
                System.currentTimeMillis() + token.expires() * 1000, accountId);
    }

    private static byte[] decodeBase64Url(String value) {
        String padded = value + "=".repeat((4 - value.length() % 4) % 4);
        return Base64.getUrlDecoder().decode(padded);
    }

    private static String accountIdFromAccessToken(String accessToken) {
        try {
            String[] parts = accessToken.split("\\.", -1);
            if (parts.length != 3) {
                return null;
            }
            byte[] payload = decodeBase64Url(parts[1]);
            JsonNode json = Json.tryParse(new String(payload, StandardCharsets.UTF_8));
            if (json == null) {
                return null;
            }
            JsonNode auth = json.get(JWT_CLAIM_PATH);
            if (auth == null || !auth.hasNonNull("chatgpt_account_id")) {
                return null;
            }
            String accountId = auth.get("chatgpt_account_id").asText();
            return accountId.isEmpty() ? null : accountId;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String buildAuthorizeUrl(String challenge, String state) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", CLIENT_ID);
        params.put("redirect_uri", redirectUri);
        params.put("scope", SCOPE);
        params.put("code_challenge", challenge);
        params.put("code_challenge_method", "S256");
        params.put("state", state);
        params.put("id_token_add_organizations", "true");
        params.put("codex_cli_simplified_flow", "true");
        params.put("originator", "pi");
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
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

    private static String createState() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String describe(Throwable error) {
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }

    record ParsedInput(String code, String state) {
    }

    record DeviceAuthInfo(String deviceAuthId, String userCode, long intervalSeconds) {
    }

    record DeviceTokenSuccess(String authorizationCode, String codeVerifier) {
    }

    record OAuthToken(String access, String refresh, long expires) {
    }
}