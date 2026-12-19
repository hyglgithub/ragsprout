package dev.pi.ai.auth;

import dev.pi.ai.http.BlockingHttpServer;
import dev.pi.ai.AbortSignal;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Ephemeral OpenRouter OAuth callback server (port of the callback server in
 * pi-ai {@code auth/oauth/openrouter.ts}). The browser callback is exchanged
 * for an API key before the login promise resolves.
 */
final class OpenRouterCallbackServer implements AutoCloseable {

    private static final long LOGIN_TIMEOUT_MS = 5 * 60 * 1000L;

    private final Config config;
    private final CompletableFuture<Credential.OAuthCredential> credential = new CompletableFuture<>();
    private BlockingHttpServer server;
    private volatile boolean claimed;

    record Config(String host, String path, String verifier, AbortSignal signal, String tokenUrl) {
    }

    OpenRouterCallbackServer(Config config) {
        this.config = config;
        config.signal().addListener(ignored ->
                credential.completeExceptionally(new AuthException("auth", "Login cancelled")));
    }

    void start() throws IOException {
        server = BlockingHttpServer.start(config.host(), 0, this::handle);
    }

    String callbackUrl() {
        return "http://" + config.host() + ":" + server.port() + config.path();
    }

    Credential.OAuthCredential waitForCredential() throws Exception {
        try {
            return credential.get(LOGIN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AuthException("auth", "OpenRouter OAuth login timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AuthException("auth", "Login cancelled", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new AuthException("auth", String.valueOf(cause), cause);
        }
    }

    void cancelWait() {
        if (!claimed) {
            credential.complete(null);
        }
    }

    private BlockingHttpServer.Response handle(BlockingHttpServer.Request request) {
        try {
            if (!"GET".equals(request.method()) || !config.path().equals(request.path())) {
                return BlockingHttpServer.Response.html(404, OAuthPage.error("OAuth callback route not found."));
            }
            if (claimed || credential.isDone()) {
                return BlockingHttpServer.Response.html(409,
                        OAuthPage.error("This OAuth callback has already been used."));
            }

            Map<String, String> params = OAuthCallbackServer.parseQuery(request.rawQuery());
            String error = params.get("error");
            if (error != null) {
                String description = params.getOrDefault("error_description", error);
                credential.completeExceptionally(
                        new AuthException("auth", "OpenRouter authorization failed: " + description));
                return BlockingHttpServer.Response.html(400,
                        OAuthPage.error("OpenRouter authorization was denied.", description));
            }

            String code = params.get("code");
            if (code == null) {
                return BlockingHttpServer.Response.html(400,
                        OAuthPage.error("OpenRouter returned no authorization code."));
            }
            claimed = true;

            try {
                Credential.OAuthCredential result = OpenRouterOAuth.exchangeAuthorizationCode(
                        config.tokenUrl(), code, config.verifier(), config.signal());
                credential.complete(result);
                return BlockingHttpServer.Response.html(200,
                        OAuthPage.success("Signed in to OpenRouter. You may now close this page."));
            } catch (Exception e) {
                String message = e.getMessage() == null ? "Unknown token exchange error" : e.getMessage();
                credential.completeExceptionally(e);
                return BlockingHttpServer.Response.html(502,
                        OAuthPage.error("OpenRouter key exchange failed.", message));
            }
        } catch (RuntimeException e) {
            return BlockingHttpServer.Response.text(500, "Internal error");
        }
    }

    @Override
    public void close() {
        if (server != null) {
            server.close();
        }
    }
}