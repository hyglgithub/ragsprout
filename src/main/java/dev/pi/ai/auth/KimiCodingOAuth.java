package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Map;

/**
 * Kimi Code (subscription) OAuth flow (port of pi-ai
 * {@code auth/oauth/kimi-coding.ts}). RFC 8628 device authorization grant
 * against {@code https://auth.kimi.com}.
 */
public final class KimiCodingOAuth implements OAuthAuth {

    private static final String CLIENT_ID = "17e5f671-d194-4dfb-9706-5516cb48c098";
    private static final String DEFAULT_OAUTH_HOST = "https://auth.kimi.com";
    private static final long DEVICE_CODE_TIMEOUT_SECONDS = 15 * 60;
    private static final long DEFAULT_POLL_INTERVAL_SECONDS = 5;
    private static final int REFRESH_MAX_RETRIES = 3;

    private final String oauthHost;

    public KimiCodingOAuth() {
        this(getOauthHost());
    }

    KimiCodingOAuth(String oauthHost) {
        this.oauthHost = oauthHost == null || oauthHost.isBlank()
                ? DEFAULT_OAUTH_HOST
                : oauthHost.replaceAll("/+$", "");
    }

    private static String getOauthHost() {
        String override = System.getenv("KIMI_CODE_OAUTH_HOST");
        if (override == null || override.isBlank()) {
            override = System.getenv("KIMI_OAUTH_HOST");
        }
        return override == null || override.isBlank() ? DEFAULT_OAUTH_HOST : override.replaceAll("/+$", "");
    }

    @Override
    public String name() {
        return "Kimi Code (subscription)";
    }

    @Override
    public boolean isSubscription() {
        return true;
    }

    @Override
    public String loginLabel() {
        return "Sign in with Kimi Code";
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        DeviceAuthorization device = startDeviceAuthorization(interaction.signal());
        interaction.notify(new AuthEvent.DeviceCode(device.userCode(), device.verificationUriComplete(),
                device.intervalSeconds(), device.expiresInSeconds()));
        TokenResponse token = pollForToken(device, interaction.signal());
        return new Credential.OAuthCredential(token.refresh(), token.access(), token.expires());
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        TokenResponse token = refreshToken(credential.refresh(), signal);
        return new Credential.OAuthCredential(token.refresh(), token.access(), token.expires());
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return new ModelAuth(null, Map.of("Authorization", "Bearer " + credential.access()), null);
    }

    private DeviceAuthorization startDeviceAuthorization(AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response = OAuthHttp.postFormResponse(
                oauthHost + "/api/oauth/device_authorization", Map.of("client_id", CLIENT_ID), signal, 30_000);
        if (response.status() < 200 || response.status() >= 300) {
            throw new AuthException("auth", "Kimi Code device authorization failed with status "
                    + response.status() + (response.body().isBlank() ? "" : ": " + response.body()));
        }

        JsonNode json = Json.tryParse(response.body());
        String deviceCode = json == null ? null : textOrNull(json, "device_code");
        String userCode = json == null ? null : textOrNull(json, "user_code");
        String verificationUri = json == null ? null : trustedHttpUrl(textOrNull(json, "verification_uri"));
        String verificationUriComplete = json == null ? null : trustedHttpUrl(textOrNull(json, "verification_uri_complete"));
        if (deviceCode == null || userCode == null || verificationUri == null || verificationUriComplete == null) {
            throw new AuthException("auth", "Invalid Kimi Code device authorization response: " + response.body());
        }

        long interval = json.has("interval") && json.get("interval").isNumber()
                ? json.get("interval").asLong() : 0;
        long expires = json.has("expires_in") && json.get("expires_in").isNumber()
                ? json.get("expires_in").asLong() : 0;
        return new DeviceAuthorization(deviceCode, userCode, verificationUri, verificationUriComplete,
                interval > 0 ? interval : DEFAULT_POLL_INTERVAL_SECONDS,
                expires > 0 ? expires : DEVICE_CODE_TIMEOUT_SECONDS);
    }

    private TokenResponse pollForToken(DeviceAuthorization device, AbortSignal signal) throws Exception {
        return OAuthDeviceCodePoller.poll(new OAuthDeviceCodePoller.Options<>(
                device.intervalSeconds(), device.expiresInSeconds(), true,
                () -> pollTokenOnce(device, signal), signal));
    }

    private OAuthDeviceCodePoller.PollResult<TokenResponse> pollTokenOnce(DeviceAuthorization device,
            AbortSignal signal) throws Exception {
        OAuthHttp.JsonResponse response = OAuthHttp.postFormResponse(oauthHost + "/api/oauth/token", Map.of(
                "client_id", CLIENT_ID,
                "device_code", device.deviceCode(),
                "grant_type", "urn:ietf:params:oauth:grant-type:device_code"), signal, 30_000);

        if (response.status() >= 500) {
            return new OAuthDeviceCodePoller.PollResult.Failed<>(
                    "Kimi Code device token request failed with status " + response.status()
                            + (response.body().isBlank() ? "" : ": " + response.body()));
        }

        JsonNode json = Json.tryParse(response.body());
        if (response.status() >= 200 && response.status() < 300
                && json != null && json.hasNonNull("access_token")) {
            try {
                return new OAuthDeviceCodePoller.PollResult.Complete<>(parseTokenResponse(json, "poll"));
            } catch (AuthException e) {
                return new OAuthDeviceCodePoller.PollResult.Failed<>(e.getMessage());
            }
        }

        String error = json == null ? null : textOrNull(json, "error");
        String description = json != null && json.hasNonNull("error_description")
                ? ": " + json.get("error_description").asText() : "";
        if ("authorization_pending".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Pending<>();
        }
        if ("slow_down".equals(error)) {
            Long interval = json.has("interval") && json.get("interval").isNumber()
                    ? json.get("interval").asLong() : null;
            return new OAuthDeviceCodePoller.PollResult.SlowDown<>(
                    interval != null && interval > 0 ? interval : null);
        }
        if ("expired_token".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Failed<>(
                    "Kimi Code device authorization expired. Please restart login.");
        }
        if ("access_denied".equals(error)) {
            return new OAuthDeviceCodePoller.PollResult.Failed<>("Kimi Code login was denied.");
        }
        return new OAuthDeviceCodePoller.PollResult.Failed<>(
                "Kimi Code device token request failed (status " + response.status() + ")"
                        + (error == null ? "" : ": " + error + description));
    }

    private TokenResponse refreshToken(String refreshTokenValue, AbortSignal signal) throws Exception {
        Exception lastError = null;
        for (int attempt = 0; attempt <= REFRESH_MAX_RETRIES; attempt++) {
            if (attempt > 0) {
                sleepMs(1000L << (attempt - 1), signal);
            }
            signal.check();

            OAuthHttp.JsonResponse response;
            try {
                response = OAuthHttp.postFormResponse(oauthHost + "/api/oauth/token", Map.of(
                        "client_id", CLIENT_ID,
                        "grant_type", "refresh_token",
                        "refresh_token", refreshTokenValue), signal, 30_000);
            } catch (Exception e) {
                lastError = e;
                continue;
            }

            JsonNode json = Json.tryParse(response.body());
            if (response.status() >= 200 && response.status() < 300) {
                return parseTokenResponse(json, "refresh");
            }

            String error = json == null ? null : textOrNull(json, "error");
            if (response.status() == 401 || response.status() == 403 || "invalid_grant".equals(error)) {
                String description = json != null && json.hasNonNull("error_description")
                        ? ": " + json.get("error_description").asText() : "";
                throw new AuthException("auth",
                        "Kimi Code token refresh unauthorized (status " + response.status() + ")" + description);
            }

            if ((response.status() == 429 || response.status() >= 500) && attempt < REFRESH_MAX_RETRIES) {
                lastError = new AuthException("auth",
                        "Kimi Code token refresh failed with status " + response.status());
                continue;
            }

            throw new AuthException("auth", "Kimi Code token refresh failed with status " + response.status()
                    + (response.body().isBlank() ? "" : ": " + response.body()));
        }
        throw lastError == null ? new AuthException("auth", "Kimi Code token refresh failed") : lastError;
    }

    private static TokenResponse parseTokenResponse(JsonNode json, String operation) {
        if (json == null || !json.hasNonNull("access_token") || !json.hasNonNull("refresh_token")
                || !json.hasNonNull("expires_in")) {
            throw new AuthException("auth", "Kimi Code token " + operation
                    + " response missing fields: " + (json == null ? "null" : json));
        }
        String access = json.get("access_token").asText();
        String refresh = json.get("refresh_token").asText();
        long expiresIn = json.get("expires_in").asLong();
        if (access.isEmpty() || refresh.isEmpty() || expiresIn <= 0) {
            throw new AuthException("auth", "Kimi Code token " + operation
                    + " response missing fields: " + json);
        }
        return new TokenResponse(access, refresh, System.currentTimeMillis() + expiresIn * 1000);
    }

    private static String textOrNull(JsonNode json, String field) {
        return json.hasNonNull(field) ? json.get(field).asText() : null;
    }

    private static String trustedHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            return uri.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static void sleepMs(long ms, AbortSignal signal) throws Exception {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (signal.isAborted()) {
                throw new AuthException("auth", "Kimi Code token refresh aborted");
            }
            try {
                Thread.sleep(Math.min(50, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AuthException("auth", "Kimi Code token refresh aborted", e);
            }
        }
    }

    record DeviceAuthorization(String deviceCode, String userCode, String verificationUri,
            String verificationUriComplete, long intervalSeconds, long expiresInSeconds) {
    }

    record TokenResponse(String access, String refresh, long expires) {
    }
}