package dev.pi.ai.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.http.BlockingHttpClient;
import dev.pi.ai.util.Json;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minimal Google Vertex credential resolution and service-account access-token
 * exchange using only the JDK. Uses a blocking HTTP client to avoid JDK NIO
 * selector initialisation on restricted Windows environments.
 */
final class GoogleVertexAuth {

    private static final String MARKER = "gcp-vertex-credentials";
    private static final String SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final Map<String, CachedToken> TOKEN_CACHE = new ConcurrentHashMap<>();

    private GoogleVertexAuth() {
    }

    static String resolveApiKey(String apiKey) {
        if (apiKey == null) {
            return null;
        }
        String trimmed = apiKey.trim();
        if (trimmed.isEmpty() || MARKER.equals(trimmed) || trimmed.matches("^<[^>]+>$")) {
            return null;
        }
        return trimmed;
    }

    static String resolveProject(String optionProject) {
        String project = optionProject;
        if (project == null || project.isBlank()) {
            project = System.getenv("GOOGLE_CLOUD_PROJECT");
        }
        if (project == null || project.isBlank()) {
            project = System.getenv("GCLOUD_PROJECT");
        }
        if (project == null || project.isBlank()) {
            throw new IllegalArgumentException(
                    "Vertex AI requires a project ID. Set GOOGLE_CLOUD_PROJECT/GCLOUD_PROJECT or pass project in options.");
        }
        return project;
    }

    static String resolveLocation(String optionLocation) {
        String location = optionLocation;
        if (location == null || location.isBlank()) {
            location = System.getenv("GOOGLE_CLOUD_LOCATION");
        }
        if (location == null || location.isBlank()) {
            throw new IllegalArgumentException(
                    "Vertex AI requires a location. Set GOOGLE_CLOUD_LOCATION or pass location in options.");
        }
        return location;
    }

    /** Returns an access token for the configured service-account credentials. */
    static String accessToken() throws Exception {
        String credentialsPath = System.getenv("GOOGLE_APPLICATION_CREDENTIALS");
        if (credentialsPath == null || credentialsPath.isBlank()) {
            throw new IllegalArgumentException(
                    "Vertex AI requires an API key or Application Default Credentials. "
                            + "Set GOOGLE_APPLICATION_CREDENTIALS to a service-account JSON file.");
        }
        CachedToken cached = TOKEN_CACHE.get(credentialsPath);
        if (cached != null && cached.expiresAt() > Instant.now().getEpochSecond() + 60) {
            return cached.value();
        }

        JsonNode credentials = Json.parse(Files.readString(Path.of(credentialsPath), StandardCharsets.UTF_8));
        String clientEmail = credentials.path("client_email").asText(null);
        String privateKeyPem = credentials.path("private_key").asText(null);
        String tokenUri = credentials.path("token_uri").asText("https://oauth2.googleapis.com/token");
        if (clientEmail == null || clientEmail.isBlank() || privateKeyPem == null || privateKeyPem.isBlank()) {
            throw new IllegalArgumentException("Invalid Vertex service-account credentials file");
        }

        long now = Instant.now().getEpochSecond();
        String jwt = signJwt(clientEmail, tokenUri, privateKeyPem, now, now + 3600);
        String form = "grant_type=" + encode("urn:ietf:params:oauth:grant-type:jwt-bearer")
                + "&assertion=" + encode(jwt);
        BlockingHttpClient.Response response = BlockingHttpClient.post(tokenUri,
                form.getBytes(StandardCharsets.UTF_8), "application/x-www-form-urlencoded", 30_000);
        if (response.status() >= 400) {
            throw new IOException("Vertex token exchange failed: HTTP " + response.status() + " "
                    + response.bodyText());
        }
        JsonNode json = Json.parse(response.bodyText());
        String accessToken = json.path("access_token").asText(null);
        long expiresIn = json.path("expires_in").asLong(3600);
        if (accessToken == null || accessToken.isBlank()) {
            throw new IOException("Vertex token exchange response did not include an access_token");
        }
        CachedToken token = new CachedToken(accessToken, now + expiresIn);
        TOKEN_CACHE.put(credentialsPath, token);
        return token.value();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static String signJwt(String clientEmail, String audience, String privateKeyPem, long issuedAt,
            long expiresAt) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"iss\":\"" + clientEmail + "\",\"scope\":\"" + SCOPE + "\",\"aud\":\"" + audience
                        + "\",\"iat\":" + issuedAt + ",\"exp\":" + expiresAt + "}")
                        .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        byte[] key = decodePrivateKey(privateKeyPem);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(loadPrivateKey(key));
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String signed = Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
        return signingInput + "." + signed;
    }

    private static PrivateKey loadPrivateKey(byte[] key) throws Exception {
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(key));
    }

    private static byte[] decodePrivateKey(String pem) {
        String normalized = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        return Base64.getDecoder().decode(normalized);
    }

    private record CachedToken(String value, long expiresAt) {
    }
}
