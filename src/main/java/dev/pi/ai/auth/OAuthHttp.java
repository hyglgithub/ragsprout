package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.http.BlockingHttpClient;
import dev.pi.ai.util.Json;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Small HTTP POST helper used by OAuth token endpoints (port of the fetch
 * helpers in pi-ai OAuth providers). Uses blocking sockets to avoid JDK NIO
 * selector initialisation on restricted Windows environments.
 */
final class OAuthHttp {

    private OAuthHttp() {
    }

    static String postJson(String url, Map<String, String> body, AbortSignal signal, long timeoutMillis)
            throws IOException, InterruptedException {
        JsonResponse response = postJsonResponse(url, body, signal, timeoutMillis);
        if (response.status() < 200 || response.status() >= 300) {
            throw new IOException("HTTP request failed. status=" + response.status()
                    + "; url=" + url + "; body=" + response.body());
        }
        return response.body();
    }

    record JsonResponse(int status, String body) {
    }

    static JsonResponse postJsonResponse(String url, Map<String, String> body, AbortSignal signal,
            long timeoutMillis) throws IOException, InterruptedException {
        return postJsonResponse(url, body, Map.of(), signal, timeoutMillis);
    }

    static JsonResponse postJsonResponse(String url, Map<String, String> body, Map<String, String> headers,
            AbortSignal signal, long timeoutMillis) throws IOException, InterruptedException {
        return send(url, "POST", "application/json", Json.write(body), headers, signal, timeoutMillis);
    }

    static JsonResponse getResponse(String url, AbortSignal signal, long timeoutMillis)
            throws IOException, InterruptedException {
        return getResponse(url, Map.of(), signal, timeoutMillis);
    }

    static JsonResponse getResponse(String url, Map<String, String> headers, AbortSignal signal,
            long timeoutMillis) throws IOException, InterruptedException {
        signal.check();
        BlockingHttpClient.Response response = BlockingHttpClient.request("GET", url, headers, null, null,
                timeoutMillis);
        signal.check();
        return new JsonResponse(response.status(), response.bodyText());
    }

    static JsonResponse postFormResponse(String url, Map<String, String> body, AbortSignal signal,
            long timeoutMillis) throws IOException, InterruptedException {
        return postFormResponse(url, body, Map.of(), signal, timeoutMillis);
    }

    static JsonResponse postFormResponse(String url, Map<String, String> body, Map<String, String> headers,
            AbortSignal signal, long timeoutMillis) throws IOException, InterruptedException {
        return send(url, "POST", "application/x-www-form-urlencoded", encodeForm(body), headers,
                signal, timeoutMillis);
    }

    private static JsonResponse send(String url, String method, String contentType, String payload,
            Map<String, String> headers, AbortSignal signal, long timeoutMillis)
            throws IOException, InterruptedException {
        signal.check();
        Map<String, String> allHeaders = new java.util.LinkedHashMap<>(headers);
        allHeaders.put("Content-Type", contentType);
        allHeaders.put("Accept", "application/json");
        BlockingHttpClient.Response response = BlockingHttpClient.request(method, url, allHeaders,
                payload == null ? null : payload.getBytes(StandardCharsets.UTF_8), contentType, timeoutMillis);
        signal.check();
        return new JsonResponse(response.status(), response.bodyText());
    }

    static String encodeForm(Map<String, String> body) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, String> entry : body.entrySet()) {
            if (!encoded.isEmpty()) {
                encoded.append('&');
            }
            encoded.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return encoded.toString();
    }
}
