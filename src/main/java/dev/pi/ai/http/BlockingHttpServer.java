package dev.pi.ai.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Single-purpose blocking HTTP server for local callbacks and tests. It avoids
 * {@code com.sun.net.httpserver.HttpServer} and NIO selectors entirely, which is
 * required on Windows environments where Unix-domain selector pipes cannot be
 * created (for example MSIX AppContainer).
 */
public final class BlockingHttpServer implements AutoCloseable {

    public record Request(String method, String path, String rawQuery,
            Map<String, String> headers, byte[] body) {
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public record Response(int status, String contentType, byte[] body, Map<String, String> headers,
            BodyWriter writer) {
        public Response(int status, String contentType, byte[] body) {
            this(status, contentType, body, Map.of(), null);
        }

        public Response(int status, String contentType, byte[] body, Map<String, String> headers) {
            this(status, contentType, body, headers, null);
        }

        public static Response html(int status, String body) {
            return new Response(status, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        }

        public static Response json(int status, String body) {
            return new Response(status, "application/json", body.getBytes(StandardCharsets.UTF_8));
        }

        public static Response text(int status, String body) {
            return new Response(status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        }

        public static Response streaming(String contentType, Map<String, String> headers, BodyWriter writer) {
            return new Response(200, contentType, new byte[0], headers, writer);
        }
    }

    @FunctionalInterface
    public interface Handler {
        Response handle(Request request) throws Exception;
    }

    @FunctionalInterface
    public interface BodyWriter {
        void write(OutputStream out) throws Exception;
    }

    private final ServerSocket serverSocket;
    private final Thread thread;
    private final ExecutorService executor;
    private volatile boolean running = true;

    private BlockingHttpServer(ServerSocket serverSocket, Handler handler) {
        this.serverSocket = serverSocket;
        this.executor = Executors.newCachedThreadPool(runnable -> {
            Thread worker = new Thread(runnable, "blocking-http-worker");
            worker.setDaemon(true);
            return worker;
        });
        this.thread = new Thread(() -> acceptLoop(handler), "blocking-http-server");
        this.thread.setDaemon(true);
    }

    public static BlockingHttpServer start(Handler handler) throws IOException {
        return start("127.0.0.1", 0, handler);
    }

    public static BlockingHttpServer start(String host, int port, Handler handler) throws IOException {
        ServerSocket serverSocket = new ServerSocket(port, 50, InetAddress.getByName(host));
        BlockingHttpServer server = new BlockingHttpServer(serverSocket, handler);
        server.thread.start();
        return server;
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    private void acceptLoop(Handler handler) {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                executor.submit(() -> {
                    try (Socket accepted = socket) {
                        accepted.setSoTimeout(30_000);
                        handle(accepted, handler);
                    } catch (IOException ignored) {
                        // Client closed or abort path.
                    }
                });
            } catch (IOException ignored) {
                if (!running) {
                    return;
                }
            }
        }
    }

    private void handle(Socket socket, Handler handler) {
        try (Socket ignored = socket;
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream()) {
            String requestLine = readLine(in);
            if (requestLine == null) {
                return;
            }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            int queryIndex = target.indexOf('?');
            String path = queryIndex >= 0 ? target.substring(0, queryIndex) : target;
            String rawQuery = queryIndex >= 0 ? target.substring(queryIndex + 1) : "";

            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(),
                            line.substring(colon + 1).trim());
                }
            }

            int contentLength = contentLength(headers);
            byte[] body = contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];

            Response response;
            try {
                response = handler.handle(new Request(method, path, rawQuery, headers, body));
            } catch (Exception e) {
                response = Response.text(500, "Internal error: " + e);
            }
            if (response == null) {
                response = Response.text(200, "");
            }

            String reason = response.status() == 200 ? "OK" : "ERROR";
            StringBuilder headerBlock = new StringBuilder();
            headerBlock.append("HTTP/1.1 ").append(response.status()).append(" ").append(reason).append("\r\n");
            headerBlock.append("content-type: ").append(response.contentType()).append("\r\n");
            if (response.writer() == null) {
                headerBlock.append("content-length: ").append(response.body().length).append("\r\n");
            }
            response.headers().forEach((name, value) ->
                    headerBlock.append(name.toLowerCase()).append(": ").append(value).append("\r\n"));
            headerBlock.append("connection: close\r\n\r\n");
            out.write(headerBlock.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (response.writer() == null) {
                out.write(response.body());
                out.flush();
            } else {
                try {
                    response.writer().write(out);
                    out.flush();
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        } catch (IOException ignored) {
            // Client closed or abort path.
        }
    }

    private static int contentLength(Map<String, String> headers) {
        String value = headers.get("content-length");
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int current = in.read();
            if (current < 0) {
                return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.ISO_8859_1);
            }
            if (previous == '\r' && current == '\n') {
                byte[] bytes = buffer.toByteArray();
                return new String(bytes, 0, Math.max(0, bytes.length - 1), StandardCharsets.ISO_8859_1);
            }
            buffer.write(current);
            previous = current;
        }
    }

    @Override
    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        executor.shutdownNow();
    }
}
