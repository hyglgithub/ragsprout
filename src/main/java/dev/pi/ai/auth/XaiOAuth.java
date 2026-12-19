package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Map;

/**
 * xAI OAuth device-code flow (port of pi-ai
 * {@code auth/oauth/xai.ts}).
 */
public final class XaiOAuth implements OAuthAuth {

    private static final String CLIENT_ID = "b1a00492-073a-47ea-816f-4c329264a828";
    private static final String SCOPE = "openid profile email offline_access grok-cli:access api:access";
    private static final String DEVICE_CODE_URL = "https://auth.x.ai/oauth2/device/code";
    private static final String TOKEN_URL = "https://auth.x.ai/oauth2/token";
    private static final long REFRESH_SKEW_MS = 5 * 60 * 1000;
    private static final long DEFAULT_TOKEN_LIFETIME_SECONDS = 3600;

    private final String deviceCodeUrl;
    private final String tokenUrl;

    public XaiOAuth() {
        this(DEVICE_CODE_URL, TOKEN_URL);
    }

    XaiOAuth(String deviceCodeUrl, String tokenUrl) {
        this.deviceCodeUrl = deviceCodeUrl;
        this.tokenUrl = tokenUrl;
    }

    @Override
    public String name() {
        return "xAI (Grok/X subscription)";
    }

    @Override
    public boolean isSubscription() {
        return true;
    }

    @Override
    public String loginLabel() {
        return "Sign in with SuperGrok or X Premium";
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        XaiDeviceCode device = requestDeviceCode(interaction.signal());
        String verificationUri = device.verificationUriComplete() == null
                ? device.verificationUri() : device.verificationUriComplete();
        interaction.notify(new AuthEvent.DeviceCode(device.userCode(), verificationUri,
                device.intervalSeconds(), device.expiresInSeconds()));
        return pollForTokens(device, interaction.signal());
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        OAuthResponse response = postForm(tokenUrl, Map.of(
                "grant_type", "refresh_token",
                "client_id", CLIENT_ID,
                "refresh_token", credential.refresh()), signal);
        if (!response.ok()) {
            throw requestFailure("token refresh", response);
        }
        return credentialsFromTokenResponse(response.body(), credential.refresh());
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return ModelAuth.apiKey(credential.access());
    }

    private XaiDeviceCode requestDeviceCode(AbortSignal signal) throws Exception {
        OAuthResponse response = postForm(deviceCodeUrl, Map.of(
                "client_id", CLIENT_ID,
                "scope", SCOPE,
                "referrer", "pi"), signal);
        if (!response.ok()) {
            throw requestFailure("device authorization", response);
        }
        return parseDeviceCode(response.body());
    }

    private Credential.OAuthCredential pollForTokens(XaiDeviceCode device, AbortSignal signal) throws Exception {
        return OAuthDeviceCodePoller.poll(new OAuthDeviceCodePoller.Options<>(
                device.intervalSeconds(), device.expiresInSeconds(), true,
                () -> pollForTokensOnce(device, signal), signal));
    }

    private OAuthDeviceCodePoller.PollResult<Credential.OAuthCredential> pollForTokensOnce(
            XaiDeviceCode device, AbortSignal signal) throws Exception {
        OAuthResponse response = postForm(tokenUrl, Map.of(
                "grant_type", "urn:ietf:params:oauth:grant-type:device_code",
                "client_id", CLIENT_ID,
                "device_code", device.deviceCode()), signal);

        if (response.ok()) {
            return new OAuthDeviceCodePoller.PollResult.Complete<>(
                    credentialsFromTokenResponse(response.body(), null));
        }

        String error = textOrNull(response.body(), "error");
        if ("authorization_pending".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Pending<>();
        }
        if ("slow_down".equals(error)) {
            Long interval = response.body().has("interval") && response.body().get("interval").isNumber()
                    ? response.body().get("interval").asLong() : null;
            return new OAuthDeviceCodePoller.PollResult.SlowDown<>(interval);
        }
        if ("access_denied".equals(error) || "authorization_denied".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Failed<>("xAI device authorization was denied");
        }
        if ("expired_token".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Failed<>("xAI device code expired");
        }
        return new OAuthDeviceCodePoller.PollResult.Failed<>(
                requestFailure("device token polling", response).getMessage());
    }

    private static OAuthResponse postForm(String url, Map<String, String> fields, AbortSignal signal)
            throws Exception {
        OAuthHttp.JsonResponse response;
        try {
            response = OAuthHttp.postFormResponse(url, fields, signal, 30_000);
        } catch (Exception e) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled", e);
            }
            throw e;
        }

        JsonNode body = Json.tryParse(response.body());
        if (body == null || !body.isObject()) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Login cancelled");
            }
            throw new AuthException("auth", "xAI OAuth returned invalid JSON (HTTP " + response.status() + ")");
        }
        return new OAuthResponse(response.status() >= 200 && response.status() < 300,
                response.status(), body);
    }

    private static XaiDeviceCode parseDeviceCode(JsonNode body) {
        String verificationUri = validateVerificationUri(requiredString(body, "verification_uri"));
        String verificationUriComplete = body.hasNonNull("verification_uri_complete")
                ? validateVerificationUri(body.get("verification_uri_complete").asText()) : null;
        Long interval = body.has("interval") && body.get("interval").isNumber()
                ? body.get("interval").asLong() : null;
        return new XaiDeviceCode(requiredString(body, "device_code"), requiredString(body, "user_code"),
                verificationUri, verificationUriComplete,
                interval != null && interval > 0 ? interval : null,
                positiveNumber(body, "expires_in"));
    }

    private static Credential.OAuthCredential credentialsFromTokenResponse(JsonNode body,
            String previousRefreshToken) {
        String access = requiredString(body, "access_token");
        String refresh;
        if (!body.hasNonNull("refresh_token") && previousRefreshToken != null) {
            refresh = previousRefreshToken;
        } else {
            refresh = requiredString(body, "refresh_token");
        }
        long expiresInSeconds = body.hasNonNull("expires_in")
                ? positiveNumber(body, "expires_in") : DEFAULT_TOKEN_LIFETIME_SECONDS;
        return new Credential.OAuthCredential(refresh, access,
                System.currentTimeMillis() + expiresInSeconds * 1000 - REFRESH_SKEW_MS);
    }

    private static AuthException requestFailure(String action, OAuthResponse response) {
        String error = textOrNull(response.body(), "error");
        String description = textOrNull(response.body(), "error_description");
        String detail = error == null ? description : description == null ? error : error + ": " + description;
        return new AuthException("auth", "xAI OAuth " + action + " failed (HTTP " + response.status() + ")"
                + (detail == null ? "" : ": " + detail));
    }

    private static String requiredString(JsonNode body, String field) {
        String value = textOrNull(body, field);
        if (value == null) {
            throw new AuthException("auth", "Invalid xAI OAuth response field: " + field);
        }
        return value;
    }

    private static long positiveNumber(JsonNode body, String field) {
        if (!body.has(field) || !body.get(field).isNumber() || body.get(field).asLong() <= 0) {
            throw new AuthException("auth", "Invalid xAI OAuth response field: " + field);
        }
        return body.get(field).asLong();
    }

    private static String validateVerificationUri(String raw) {
        try {
            URI uri = new URI(raw);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                throw new AuthException("auth", "Untrusted verification URI in xAI OAuth response");
            }
            return uri.toString();
        } catch (Exception e) {
            if (e instanceof AuthException authException) {
                throw authException;
            }
            throw new AuthException("auth", "Untrusted verification URI in xAI OAuth response", e);
        }
    }

    private static String textOrNull(JsonNode body, String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asText() : null;
    }

    record OAuthResponse(boolean ok, int status, JsonNode body) {
    }

    record XaiDeviceCode(String deviceCode, String userCode, String verificationUri,
            String verificationUriComplete, Long intervalSeconds, long expiresInSeconds) {
    }
}