package dev.pi.ai.http;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.sse.SseDecoder;
import dev.pi.ai.util.Json;
import dev.pi.ai.util.Retry;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * HTTP transport that POSTs a JSON payload and decodes the SSE response body.
 *
 * <p>Stands in for the fetch/SDK transports of the TS original. This port uses
 * {@link HttpURLConnection} rather than {@link java.net.http.HttpClient} so it
 * also works on Windows JDK builds whose NIO selector initialisation is broken.
 * Requests run on the calling thread; abort support closes the response stream.</p>
 */
public final class SseHttp {

    /** A completed HTTP response with a still-open SSE body stream. */
    public interface SseResponse extends AutoCloseable {
        int statusCode();

        Map<String, String> headers();

        /** Blocks iterating SSE events until end of body. */
        Iterable<SseDecoder.SseEvent> events(AbortSignal signal);

        String bodyText();

        @Override
        void close();
    }

    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    public SseHttp() {
        this(30_000, 0);
    }

    public SseHttp(int connectTimeoutMs, int readTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    public SseResponse post(String url, Map<String, String> headers, Object jsonPayload,
            AbortSignal signal, Long timeoutMs, Integer maxRetries) throws Exception {
        byte[] body = Json.write(jsonPayload).getBytes(StandardCharsets.UTF_8);
        return send("POST", url, headers, body, "application/json", signal, timeoutMs, maxRetries);
    }

    /** Issues a GET request and returns a completed response with an SSE/body stream. */
    public SseResponse get(String url, Map<String, String> headers,
            AbortSignal signal, Long timeoutMs, Integer maxRetries) throws Exception {
        return send("GET", url, headers, null, null, signal, timeoutMs, maxRetries);
    }

    private SseResponse send(String method, String url, Map<String, String> headers, byte[] body,
            String contentType, AbortSignal signal, Long timeoutMs, Integer maxRetries) throws Exception {
        RawResponse response = Retry.retryProviderRequest(
                () -> execute(method, url, headers, body, contentType, timeoutMs),
                RawResponse::statusCode,
                RawResponse::retryAfter,
                RawResponse::closeQuietly,
                maxRetries, null, signal);

        if (signal != null) {
            signal.addListener(s -> response.closeQuietly());
        }

        return new SseResponse() {
            private volatile boolean closed;

            @Override
            public int statusCode() {
                return response.statusCode;
            }

            @Override
            public Map<String, String> headers() {
                return Map.copyOf(response.headers);
            }

            @Override
            public Iterable<SseDecoder.SseEvent> events(AbortSignal abortSignal) {
                return () -> new java.util.Iterator<>() {
                    private final BufferedReader reader = new BufferedReader(
                            new InputStreamReader(response.stream(), StandardCharsets.UTF_8));
                    private final SseDecoder decoder = new SseDecoder();
                    private final List<SseDecoder.SseEvent> pending = new ArrayList<>();
                    private boolean finished;

                    @Override
                    public boolean hasNext() {
                        if (finished) {
                            return false;
                        }
                        try {
                            while (pending.isEmpty()) {
                                if (abortSignal != null && abortSignal.isAborted()) {
                                    throw new IllegalStateException("Request was aborted");
                                }
                                String line = reader.readLine();
                                if (line == null) {
                                    pending.addAll(decoder.flush());
                                    finished = true;
                                    return !pending.isEmpty();
                                }
                                pending.addAll(decoder.feed(line + "\n"));
                            }
                            return true;
                        } catch (IOException e) {
                            finished = true;
                            throw new UncheckedIOException(e);
                        }
                    }

                    @Override
                    public SseDecoder.SseEvent next() {
                        if (!hasNext()) {
                            throw new java.util.NoSuchElementException();
                        }
                        return pending.remove(0);
                    }
                };
            }

            @Override
            public String bodyText() {
                try {
                    return new String(response.stream().readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public void close() {
                if (!closed) {
                    closed = true;
                    response.closeQuietly();
                }
            }
        };
    }

    private RawResponse execute(String method, String url, Map<String, String> headers, byte[] body,
            String contentType, Long timeoutMs) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setRequestMethod(method);
        connection.setConnectTimeout(connectTimeoutMs);
        connection.setReadTimeout(timeoutMs == null ? readTimeoutMs : Math.toIntExact(Math.min(timeoutMs, Integer.MAX_VALUE)));
        connection.setDoInput(true);
        headers.forEach(connection::setRequestProperty);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("content-type", contentType);
            connection.setFixedLengthStreamingMode(body.length);
        }

        int status;
        InputStream stream;
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        if (body != null) {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
        }
        status = connection.getResponseCode();
        try {
            stream = connection.getInputStream();
        } catch (IOException errorBody) {
            stream = connection.getErrorStream();
            if (stream == null) {
                stream = InputStream.nullInputStream();
            }
        }
        for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
            if (entry.getKey() != null && !entry.getValue().isEmpty()) {
                responseHeaders.put(entry.getKey(), String.join(", ", entry.getValue()));
            }
        }
        return new RawResponse(connection, status, stream, responseHeaders);
    }

    private static final class RawResponse {
        private final HttpURLConnection connection;
        private final int statusCode;
        private final InputStream stream;
        private final Map<String, String> headers;

        private RawResponse(HttpURLConnection connection, int statusCode, InputStream stream,
                Map<String, String> headers) {
            this.connection = connection;
            this.statusCode = statusCode;
            this.stream = stream;
            this.headers = headers;
        }

        int statusCode() {
            return statusCode;
        }

        String retryAfter() {
            return headers.get("retry-after");
        }

        InputStream stream() {
            return stream;
        }

        void closeQuietly() {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Best-effort close on abort/retry.
            }
            connection.disconnect();
        }
    }

    /** Consumer of non-2xx (and non-retryable) response bodies. */
    public static String describeError(SseResponse response) {
        String body = "";
        try {
            body = response.bodyText();
        } catch (RuntimeException ignored) {
            // Body already consumed or stream broken.
        }
        return "HTTP " + response.statusCode() + (body.isBlank() ? "" : ": " + body);
    }
}
