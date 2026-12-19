package dev.pi.ai.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantImages;
import dev.pi.ai.ContentPart;
import dev.pi.ai.ImageContent;
import dev.pi.ai.ImagesContext;
import dev.pi.ai.ImagesModel;
import dev.pi.ai.ImagesOptions;
import dev.pi.ai.StopReason;
import dev.pi.ai.TextContent;
import dev.pi.ai.Usage;
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.util.Json;
import dev.pi.ai.util.Unicode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OpenRouter image generation adapter (port of pi-ai api/openrouter-images.ts).
 *
 * <p>Uses OpenAI-compatible {@code POST /chat/completions} with
 * {@code modalities}. Images are returned as base64 data URLs on the assistant
 * message and converted to {@link ImageContent}.</p>
 */
public final class OpenRouterImages {

    private static final Pattern DATA_URL = Pattern.compile("^data:([^;]+);base64,(.+)$");

    private final SseHttp http;

    public OpenRouterImages(SseHttp http) {
        this.http = http;
    }

    public AssistantImages generateImages(ImagesModel model, ImagesContext context, ImagesOptions options) {
        AssistantImages output = AssistantImages.pending(model.api(), model.provider(), model.id());
        if (options == null) {
            options = new ImagesOptions();
        }
        AbortSignal signal = options.signal();
        SseHttp.SseResponse response = null;
        try {
            if (options.apiKey() == null || options.apiKey().isBlank()) {
                throw new IllegalStateException("No API key for provider: " + model.provider());
            }

            Map<String, Object> params = buildParams(model, context);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "application/json");
            headers.put("authorization", "Bearer " + options.apiKey());
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = trimTrailingSlash(model.baseUrl()) + "/chat/completions";
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            JsonNode json = Json.parse(response.bodyText());
            output.responseId = json.path("id").asText(null);
            parseUsage(json.path("usage"), model, output);

            JsonNode choice = json.path("choices").path(0);
            if (!choice.isMissingNode()) {
                JsonNode message = choice.path("message");
                String text = message.path("content").asText(null);
                if (text != null && !text.isBlank()) {
                    output.output.add(new TextContent(text));
                }
                for (JsonNode image : message.path("images")) {
                    ImageContent imageContent = parseImage(image);
                    if (imageContent != null) {
                        output.output.add(imageContent);
                    }
                }
            }
            output.stopReason = StopReason.STOP;
            return output;
        } catch (Exception error) {
            output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
            return output;
        } finally {
            if (response != null) {
                response.close();
            }
        }
    }

    private static Map<String, Object> buildParams(ImagesModel model, ImagesContext context) {
        List<Map<String, Object>> content = new ArrayList<>();
        for (ContentPart part : context.input()) {
            if (part instanceof TextContent text) {
                content.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(text.text())));
            } else if (part instanceof ImageContent image) {
                content.add(Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:" + image.mimeType() + ";base64," + image.data())));
            }
        }

        List<String> modalities = model.output().contains("text")
                ? List.of("image", "text")
                : List.of("image");
        return Map.of(
                "model", model.id(),
                "messages", List.of(Map.of("role", "user", "content", content)),
                "stream", false,
                "modalities", modalities);
    }

    private static ImageContent parseImage(JsonNode image) {
        JsonNode urlNode = image.path("image_url");
        String url;
        if (urlNode.isTextual()) {
            url = urlNode.asText();
        } else {
            url = urlNode.path("url").asText(null);
        }
        if (url == null || !url.startsWith("data:")) {
            return null;
        }
        Matcher matcher = DATA_URL.matcher(url);
        if (!matcher.matches()) {
            return null;
        }
        return new ImageContent(matcher.group(2), matcher.group(1));
    }

    private static void parseUsage(JsonNode usageNode, ImagesModel model, AssistantImages output) {
        if (usageNode == null || usageNode.isMissingNode()) {
            return;
        }
        long promptTokens = usageNode.path("prompt_tokens").asLong(0);
        long reportedCached = usageNode.path("prompt_tokens_details").path("cached_tokens").asLong(0);
        long cacheWrite = usageNode.path("prompt_tokens_details").path("cache_write_tokens").asLong(0);
        long cacheRead = cacheWrite > 0 ? Math.max(0, reportedCached - cacheWrite) : reportedCached;
        long input = Math.max(0, promptTokens - cacheRead - cacheWrite);
        long completion = usageNode.path("completion_tokens").asLong(0);

        Usage usage = new Usage();
        usage.input = input;
        usage.output = completion;
        usage.cacheRead = cacheRead;
        usage.cacheWrite = cacheWrite;
        usage.totalTokens = input + completion + cacheRead + cacheWrite;
        usage.cost.input = model.cost().input() / 1_000_000 * input;
        usage.cost.output = model.cost().output() / 1_000_000 * completion;
        usage.cost.cacheRead = model.cost().cacheRead() / 1_000_000 * cacheRead;
        usage.cost.cacheWrite = model.cost().cacheWrite() / 1_000_000 * cacheWrite;
        usage.cost.total = usage.cost.input + usage.cost.output + usage.cost.cacheRead + usage.cost.cacheWrite;
        output.usage = usage;
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
