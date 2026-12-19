package dev.pi.ai.auth;

import dev.pi.ai.http.BlockingHttpServer;


import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Minimal OAuth callback server (port of the Node.js callback server in pi-ai
 * Anthropic/OpenAI OAuth flows). Intended for CLI use only.
 */
final class OAuthCallbackServer implements AutoCloseable {

    record Config(String host, int port, String path, String expectedState) {
    }

    record Result(String code, String state) {
    }

    private final Config config;
    private final CompletableFuture<Result> result = new CompletableFuture<>();
    private BlockingHttpServer server;

    OAuthCallbackServer(Config config) {
        this.config = config;
    }

    void start() throws IOException {
        server = BlockingHttpServer.start(config.host(), config.port(), this::handle);
    }

    String redirectUri() {
        return "http://localhost:" + server.port() + config.path();
    }

    Result waitForCode() {
        return result.join();
    }

    void cancelWait() {
        result.complete(null);
    }

    private BlockingHttpServer.Response handle(BlockingHttpServer.Request request) {
        try {
            if (!config.path().equals(request.path())) {
                return BlockingHttpServer.Response.html(404, OAuthPage.error("Callback route not found."));
            }
            Map<String, String> params = parseQuery(request.rawQuery());
            String code = params.get("code");
            String state = params.get("state");
            String error = params.get("error");

            if (error != null) {
                return BlockingHttpServer.Response.html(400,
                        OAuthPage.error("Anthropic authentication did not complete.", "Error: " + error));
            }
            if (code == null || state == null) {
                return BlockingHttpServer.Response.html(400,
                        OAuthPage.error("Missing code or state parameter."));
            }
            if (!config.expectedState().equals(state)) {
                return BlockingHttpServer.Response.html(400, OAuthPage.error("State mismatch."));
            }
            result.complete(new Result(code, state));
            return BlockingHttpServer.Response.html(200,
                    OAuthPage.success("Anthropic authentication completed. You can close this window."));
        } catch (RuntimeException e) {
            return BlockingHttpServer.Response.text(500, "Internal error");
        }
    }

    static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? "" : part.substring(eq + 1);
            params.put(decode(key), decode(value));
        }
        return params;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        if (server != null) {
            server.close();
        }
    }
}