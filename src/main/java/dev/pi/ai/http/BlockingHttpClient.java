package dev.pi.ai.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal blocking HTTP client used by code paths that must not initialise the
 * JDK NIO selector (for example inside MSIX/AppContainer sandboxes on Windows).
 */
public final class BlockingHttpClient {

    public record Response(int status, Map<String, String> headers, byte[] body) {
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private BlockingHttpClient() {
    }

    public static Response get(String url, long timeoutMillis) throws IOException {
        return request("GET", url, Map.of(), null, null, timeoutMillis);
    }

    public static Response post(String url, byte[] body, String contentType, long timeoutMillis)
            throws IOException {
        return request("POST", url, Map.of(), body, contentType, timeoutMillis);
    }

    public static Response request(String method, String url, Map<String, String> headers, byte[] body,
            String contentType, long timeoutMillis) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setRequestMethod(method);
        connection.setConnectTimeout((int) Math.min(timeoutMillis, Integer.MAX_VALUE));
        connection.setReadTimeout((int) Math.min(timeoutMillis, Integer.MAX_VALUE));
        connection.setDoInput(true);
        headers.forEach(connection::setRequestProperty);
        if (body != null) {
            connection.setDoOutput(true);
            if (contentType != null) {
                connection.setRequestProperty("content-type", contentType);
            }
            connection.setFixedLengthStreamingMode(body.length);
        }

        if (body != null) {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
        }

        int status = connection.getResponseCode();
        InputStream input;
        try {
            input = connection.getInputStream();
        } catch (IOException errorBody) {
            input = connection.getErrorStream();
            if (input == null) {
                input = InputStream.nullInputStream();
            }
        }
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
            if (entry.getKey() != null && !entry.getValue().isEmpty()) {
                responseHeaders.put(entry.getKey().toLowerCase(), String.join(", ", entry.getValue()));
            }
        }
        byte[] responseBody = readAll(input);
        connection.disconnect();
        return new Response(status, responseHeaders, responseBody);
    }

    private static byte[] readAll(InputStream input) throws IOException {
        try (input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            input.transferTo(out);
            return out.toByteArray();
        }
    }
}
