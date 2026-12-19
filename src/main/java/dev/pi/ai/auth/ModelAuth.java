package dev.pi.ai.auth;

import java.util.Map;

/**
 * Request auth for a single model request (port of pi-ai
 * {@code auth/types.ts ModelAuth}).
 */
public record ModelAuth(String apiKey, Map<String, String> headers, String baseUrl) {

    public ModelAuth {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    public static ModelAuth apiKey(String apiKey) {
        return new ModelAuth(apiKey, Map.of(), null);
    }
}