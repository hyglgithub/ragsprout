package dev.pi.ai.api;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal AWS Signature Version 4 signer for Amazon Bedrock ConverseStream.
 */
final class BedrockSigV4 {

    private static final String SERVICE = "bedrock";
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    record Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
    }

    private BedrockSigV4() {
    }

    static boolean hasEnvironmentCredentials() {
        String access = System.getenv("AWS_ACCESS_KEY_ID");
        String secret = System.getenv("AWS_SECRET_ACCESS_KEY");
        return access != null && !access.isBlank() && secret != null && !secret.isBlank();
    }

    static Credentials environmentCredentials() {
        String access = System.getenv("AWS_ACCESS_KEY_ID");
        String secret = System.getenv("AWS_SECRET_ACCESS_KEY");
        if (access == null || access.isBlank() || secret == null || secret.isBlank()) {
            return null;
        }
        return new Credentials(access, secret, System.getenv("AWS_SESSION_TOKEN"));
    }

    static String resolveRegion(String baseUrl) {
        String fromUrl = regionFromUrl(baseUrl);
        if (fromUrl != null) {
            return fromUrl;
        }
        String awsRegion = System.getenv("AWS_REGION");
        if (awsRegion != null && !awsRegion.isBlank()) {
            return awsRegion;
        }
        String defaultRegion = System.getenv("AWS_DEFAULT_REGION");
        if (defaultRegion != null && !defaultRegion.isBlank()) {
            return defaultRegion;
        }
        return "us-east-1";
    }

    static String regionFromUrl(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String host = URI.create(baseUrl).getHost();
        if (host == null) {
            return null;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        String prefix = "bedrock-runtime.";
        if (!lower.startsWith(prefix) || !lower.endsWith(".amazonaws.com")) {
            return null;
        }
        String middle = lower.substring(prefix.length(), lower.length() - ".amazonaws.com".length());
        if (middle.startsWith("fips.")) {
            middle = middle.substring("fips.".length());
        }
        return middle.isBlank() ? null : middle;
    }

    static Map<String, String> sign(String method, String url, String region, Credentials credentials,
            byte[] payload, Map<String, String> headers) throws Exception {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        String dateStamp = DATE_STAMP.format(now);
        String amzDate = AMZ_DATE.format(now);

        URI uri = URI.create(url);
        String host = uri.getHost();
        int port = uri.getPort();
        String hostHeader = port == -1 ? host : host + ":" + port;
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();

        Map<String, String> signedHeaders = new LinkedHashMap<>();
        signedHeaders.put("content-type", headerValue(headers, "content-type"));
        signedHeaders.put("host", hostHeader);
        signedHeaders.put("x-amz-content-sha256", sha256Hex(payload));
        signedHeaders.put("x-amz-date", amzDate);
        if (credentials.sessionToken() != null && !credentials.sessionToken().isBlank()) {
            signedHeaders.put("x-amz-security-token", credentials.sessionToken());
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            if (key.startsWith("x-amz-") && !signedHeaders.containsKey(key)) {
                signedHeaders.put(key, normalizeHeaderValue(entry.getValue()));
            }
        }

        List<String> sortedNames = new ArrayList<>(signedHeaders.keySet());
        sortedNames.sort(Comparator.naturalOrder());
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String name : sortedNames) {
            canonicalHeaders.append(name).append(':').append(signedHeaders.get(name)).append('\n');
        }
        String signedHeaderNames = String.join(";", sortedNames);

        String query = uri.getRawQuery();
        String canonicalRequest = method + "\n"
                + path + "\n"
                + (query == null || query.isEmpty() ? "" : query) + "\n"
                + canonicalHeaders + "\n"
                + signedHeaderNames + "\n"
                + sha256Hex(payload);

        String scope = dateStamp + "/" + region + "/" + SERVICE + "/aws4_request";
        String stringToSign = ALGORITHM + "\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] kDate = hmac(("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmac(kDate, region);
        byte[] kService = hmac(kRegion, SERVICE);
        byte[] kSigning = hmac(kService, "aws4_request");
        String signature = HexFormat.of().formatHex(hmac(kSigning, stringToSign));

        Map<String, String> result = new LinkedHashMap<>(headers);
        result.put("Authorization", ALGORITHM + " Credential=" + credentials.accessKeyId() + "/" + scope
                + ", SignedHeaders=" + signedHeaderNames + ", Signature=" + signature);
        result.put("X-Amz-Content-Sha256", signedHeaders.get("x-amz-content-sha256"));
        result.put("X-Amz-Date", amzDate);
        if (signedHeaders.containsKey("x-amz-security-token")) {
            result.put("X-Amz-Security-Token", signedHeaders.get("x-amz-security-token"));
        }
        result.put("Host", hostHeader);
        return result;
    }

    private static String headerValue(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return normalizeHeaderValue(entry.getValue());
            }
        }
        return "";
    }

    private static String normalizeHeaderValue(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }

    private static byte[] hmac(byte[] key, String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value));
    }
}