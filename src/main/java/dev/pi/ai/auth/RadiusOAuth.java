package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Radius gateway OAuth flow (port of pi-ai
 * {@code auth/oauth/radius.ts}). Supports interactive browser login and
 * device-code login against a configured gateway.
 */
public final class RadiusOAuth implements OAuthAuth {

    private static final String CALLBACK_HOST = "127.0.0.1";
    private static final int CALLBACK_PORT = 1456;
    private static final String CALLBACK_PATH = "/oauth/callback";
    private static final String REDIRECT_URI = "http://" + CALLBACK_HOST + ":" + CALLBACK_PORT + CALLBACK_PATH;
    private static final long TOKEN_EXPIRY_SKEW_MS = 60_000;
    private static final String LOGIN_METHOD_BROWSER = "browser";
    private static final String LOGIN_METHOD_DEVICE_CODE = "device-code";
    private static final String OAUTH_CLIENT_ID = "pi-gateway";
    private static final String OAUTH_SCOPE = "gateway offline_access";
    private static final String OAUTH_DEVICE_CODE_GRANT_TYPE =
            "urn:ietf:params:oauth:grant-type:device_code";

    private final String name;
    private final String gateway;

    public RadiusOAuth(String name, String gateway) {
        this.name = name;
        this.gateway = normalizeRadiusGatewayUrl(gateway);
    }

    public static RadiusOAuth create(String name, String gateway) {
        return new RadiusOAuth(name, gateway);
    }

    private static String normalizeRadiusGatewayUrl(String value) {
        String withScheme = value.matches("(?i)^https?://.*") ? value : "https://" + value;
        return withScheme.replaceAll("/+$", "");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        String method = interaction.prompt(new AuthPrompt.Select(
                "Sign in to " + name + ":",
                List.of(
                        new AuthPrompt.Select.Option(LOGIN_METHOD_BROWSER,
                                "Sign in with browser (recommended)", null),
                        new AuthPrompt.Select.Option(LOGIN_METHOD_DEVICE_CODE,
                                "Sign in with device code (when signing in from another device)", null)),
                interaction.signal()));
        if (LOGIN_METHOD_DEVICE_CODE.equals(method)) {
            return loginWithDeviceCode(interaction);
        }
        if (LOGIN_METHOD_BROWSER.equals(method)) {
            String authorizationEndpoint = loadDiscovery(interaction.signal());
            return loginWithBrowser(authorizationEndpoint, interaction);
        }
        throw new AuthException("auth", "Unknown " + name + " sign-in method: " + method);
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        return requestOAuthToken(Map.of(
                "grant_type", "refresh_token",
                "client_id", OAUTH_CLIENT_ID,
                "refresh_token", credential.refresh()), signal);
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return ModelAuth.apiKey(credential.access());
    }

    private String loadDiscovery(AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response = OAuthHttp.getResponse(gateway + "/v1/oauth", signal, 30_000);
        if (response.status() < 200 || response.status() >= 300) {
            throw new AuthException("auth", "Could not load Radius OAuth config from " + gateway
                    + ": " + response.status() + " " + response.body());
        }
        JsonNode json = Json.tryParse(response.body());
        if (json == null || !json.hasNonNull("authorizationEndpoint")) {
            throw new AuthException("auth", "Invalid Radius OAuth config from " + gateway);
        }
        return json.get("authorizationEndpoint").asText();
    }

    private Credential.OAuthCredential loginWithBrowser(String authorizationEndpoint,
            AuthInteraction interaction) throws Exception {
        Pkce.Pair pair = Pkce.generate();
        String state = UUID.randomUUID().toString();
        OAuthCallbackServer server = new OAuthCallbackServer(new OAuthCallbackServer.Config(
                CALLBACK_HOST, CALLBACK_PORT, CALLBACK_PATH, state));
        server.start();
        try {
            interaction.notify(new AuthEvent.Progress("Listening for OAuth callback on " + REDIRECT_URI));
            interaction.notify(new AuthEvent.AuthUrl(
                    buildAuthorizeUrl(authorizationEndpoint, pair.challenge(), state), "Continue in your browser."));
            OAuthCallbackServer.Result result = server.waitForCode();
            if (result == null || result.code() == null) {
                if (interaction.signal().isAborted()) {
                    throw new AuthException("auth", "Login cancelled");
                }
                throw new AuthException("auth", "OAuth callback did not complete.");
            }
            return requestOAuthToken(Map.of(
                    "grant_type", "authorization_code",
                    "client_id", OAUTH_CLIENT_ID,
                    "redirect_uri", REDIRECT_URI,
                    "code", result.code(),
                    "code_verifier", pair.verifier()), interaction.signal());
        } finally {
            server.close();
        }
    }

    private Credential.OAuthCredential loginWithDeviceCode(AuthInteraction interaction) throws Exception {
        DeviceAuthorization device = requestDeviceAuthorization(interaction.signal());
        interaction.notify(new AuthEvent.DeviceCode(device.userCode(), device.verificationUri(),
                device.interval(), device.expiresIn()));
        return OAuthDeviceCodePoller.poll(new OAuthDeviceCodePoller.Options<>(
                device.interval(), device.expiresIn(), false,
                () -> pollDeviceToken(device, interaction.signal()), interaction.signal()));
    }

    private DeviceAuthorization requestDeviceAuthorization(AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postFormResponse(gateway + "/v1/oauth/device", Map.of(
                    "client_id", OAUTH_CLIENT_ID,
                    "scope", OAUTH_SCOPE), signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw readOAuthResponseError(response, "Radius OAuth device authorization failed");
        }
        JsonNode json = Json.parse(response.body());
        if (!json.hasNonNull("device_code") || !json.hasNonNull("user_code")
                || !json.hasNonNull("verification_uri") || !json.hasNonNull("expires_in")) {
            throw new AuthException("auth", "Radius OAuth device authorization response is missing required fields");
        }
        Long interval = json.has("interval") && json.get("interval").isNumber()
                ? json.get("interval").asLong() : null;
        return new DeviceAuthorization(json.get("device_code").asText(), json.get("user_code").asText(),
                json.get("verification_uri").asText(), json.get("expires_in").asLong(), interval);
    }

    private OAuthDeviceCodePoller.PollResult<Credential.OAuthCredential> pollDeviceToken(
            DeviceAuthorization device, AbortSignal signal) throws Exception {
        try {
            Credential.OAuthCredential credential = requestOAuthToken(Map.of(
                    "grant_type", OAUTH_DEVICE_CODE_GRANT_TYPE,
                    "client_id", OAUTH_CLIENT_ID,
                    "device_code", device.deviceCode()), signal);
            return new OAuthDeviceCodePoller.PollResult.Complete<>(credential);
        } catch (RadiusOAuthException e) {
            return switch (e.oauthError() == null ? "" : e.oauthError()) {
                case "authorization_pending" -> new OAuthDeviceCodePoller.PollResult.Pending<>();
                case "slow_down" -> new OAuthDeviceCodePoller.PollResult.SlowDown<>(null);
                case "expired_token" -> new OAuthDeviceCodePoller.PollResult.Failed<>(
                        "Device authorization expired.");
                case "access_denied" -> new OAuthDeviceCodePoller.PollResult.Failed<>(
                        "Device authorization was denied.");
                default -> throw e;
            };
        }
    }

    private Credential.OAuthCredential requestOAuthToken(Map<String, String> body, AbortSignal signal)
            throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postFormResponse(gateway + "/v1/oauth/token", body, signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw readOAuthResponseError(response, "Radius OAuth token request failed");
        }
        JsonNode json = Json.parse(response.body());
        if (!json.hasNonNull("access_token") || !json.hasNonNull("refresh_token")
                || !json.hasNonNull("expires_in")) {
            throw new AuthException("auth", "Radius OAuth token response is missing required fields");
        }
        long expiresIn = json.get("expires_in").asLong();
        return new Credential.OAuthCredential(json.get("refresh_token").asText(), json.get("access_token").asText(),
                System.currentTimeMillis() + expiresIn * 1000 - TOKEN_EXPIRY_SKEW_MS);
    }

    private static RadiusOAuthException readOAuthResponseError(OAuthHttp.JsonResponse response, String message) {
        String oauthError = null;
        String description = null;
        JsonNode json = Json.tryParse(response.body());
        if (json != null) {
            oauthError = json.hasNonNull("error") ? json.get("error").asText() : null;
            description = json.hasNonNull("error_description") ? json.get("error_description").asText() : null;
        } else if (!response.body().isBlank()) {
            description = response.body();
        }
        return new RadiusOAuthException(response.status(), oauthError, description, message);
    }

    private String buildAuthorizeUrl(String authorizationEndpoint, String challenge, String state) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", OAUTH_CLIENT_ID);
        params.put("redirect_uri", REDIRECT_URI);
        params.put("scope", OAUTH_SCOPE);
        params.put("code_challenge", challenge);
        params.put("code_challenge_method", "S256");
        params.put("handoff", "url");
        params.put("state", state);
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        String separator = authorizationEndpoint.contains("?") ? "&" : "?";
        return authorizationEndpoint + separator + query;
    }

    record DeviceAuthorization(String deviceCode, String userCode, String verificationUri,
            long expiresIn, Long interval) {
    }

    static final class RadiusOAuthException extends AuthException {
        private final int status;
        private final String oauthError;

        RadiusOAuthException(int status, String oauthError, String description, String message) {
            super("auth", message + ": " + (oauthError == null
                    ? description == null ? String.valueOf(status) : description
                    : description == null ? oauthError : oauthError + ": " + description));
            this.status = status;
            this.oauthError = oauthError;
        }

        int status() {
            return status;
        }

        String oauthError() {
            return oauthError;
        }
    }
}