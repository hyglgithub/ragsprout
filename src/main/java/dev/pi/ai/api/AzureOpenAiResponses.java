package dev.pi.ai.api;

import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.StreamOptions;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Azure OpenAI Responses adapter.
 *
 * <p>Azure exposes the same Responses wire protocol as OpenAI, but models are
 * addressed by deployment name and every request carries an
 * {@code api-version} query parameter. This adapter resolves the endpoint and
 * deployment from environment/model settings, then reuses the shared OpenAI
 * Responses SSE decoder.</p>
 */
public final class AzureOpenAiResponses {

    private static final String DEFAULT_API_VERSION = "v1";
    private static final String DEFAULT_BASE_URL = "https://api.openai.azure.com/openai/v1";

    private final OpenAiResponses responses;

    public AzureOpenAiResponses(OpenAiResponses responses) {
        this.responses = responses;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        Config config = resolveConfig(model);
        String endpoint = trimTrailingSlash(config.baseUrl())
                + "/responses?api-version=" + urlEncode(config.apiVersion());
        Model deploymentModel = withDeploymentName(model, config.deploymentName(), config.baseUrl());
        return responses.streamSimpleAt(deploymentModel, context, options, endpoint);
    }

    private static Config resolveConfig(Model model) {
        String apiVersion = env("AZURE_OPENAI_API_VERSION", DEFAULT_API_VERSION);
        String baseUrl = env("AZURE_OPENAI_BASE_URL", null);
        String resourceName = env("AZURE_OPENAI_RESOURCE_NAME", null);
        if (baseUrl == null && resourceName != null && !resourceName.isBlank()) {
            baseUrl = "https://" + resourceName + ".openai.azure.com/openai/v1";
        }
        if (baseUrl == null && model.baseUrl() != null && !model.baseUrl().isBlank()) {
            baseUrl = model.baseUrl();
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = DEFAULT_BASE_URL;
        }
        return new Config(normalizeBaseUrl(baseUrl), apiVersion,
                resolveDeploymentName(model, parseDeploymentNameMap(env("AZURE_OPENAI_DEPLOYMENT_NAME_MAP", null))));
    }

    private static String resolveDeploymentName(Model model, Map<String, String> map) {
        return map.getOrDefault(model.id(), model.id());
    }

    private static Map<String, String> parseDeploymentNameMap(String value) {
        Map<String, String> map = new LinkedHashMap<>();
        if (value == null || value.isBlank()) {
            return map;
        }
        for (String entry : value.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int equals = trimmed.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            map.put(trimmed.substring(0, equals).trim(), trimmed.substring(equals + 1).trim());
        }
        return map;
    }

    private static Model withDeploymentName(Model model, String deployment, String baseUrl) {
        return Model.builder(deployment, model.name(), model.api(), model.provider(), baseUrl)
                .reasoning(model.reasoning())
                .thinkingLevelMap(model.thinkingLevelMap())
                .input(model.input())
                .cost(model.cost())
                .contextWindow(model.contextWindow())
                .maxTokens(model.maxTokens())
                .headers(model.headers())
                .compat(model.compat())
                .build();
    }

    private static String normalizeBaseUrl(String value) {
        String baseUrl = trimTrailingSlash(value.trim());
        try {
            URI uri = new URI(baseUrl);
            String host = uri.getHost();
            if (host == null) {
                return baseUrl;
            }
            boolean azureHost = host.endsWith(".openai.azure.com")
                    || host.endsWith(".cognitiveservices.azure.com")
                    || host.endsWith(".ai.azure.com");
            if (!azureHost) {
                return baseUrl;
            }
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (path.equals("") || path.equals("/") || path.equals("/openai")
                    || path.equals("/openai/v1/responses")) {
                URI normalized = new URI(uri.getScheme(), uri.getUserInfo(), uri.getHost(), uri.getPort(),
                        "/openai/v1", null, null);
                return normalized.toString().replaceAll("/+$", "");
            }
            return baseUrl;
        } catch (URISyntaxException ignored) {
            return baseUrl;
        }
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private record Config(String baseUrl, String apiVersion, String deploymentName) {
    }
}