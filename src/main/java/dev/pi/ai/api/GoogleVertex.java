package dev.pi.ai.api;

import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.util.ContextLimits;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Google Vertex AI adapter.
 *
 * <p>Supports the Vertex API-key path ({@code x-goog-api-key}) and the
 * service-account Application Default Credentials path ({@code Authorization:
 * Bearer ...}). Request shaping and streaming event decoding are shared with
 * {@link GoogleGenerativeAi}; only auth and endpoint construction differ.</p>
 */
public final class GoogleVertex {

    private final SseHttp http;
    private final GoogleGenerativeAi gemini;

    public GoogleVertex(SseHttp http) {
        this.http = http;
        this.gemini = new GoogleGenerativeAi(http);
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        if (options == null) {
            options = new StreamOptions();
        }
        long maxTokens = options.maxTokens() != null ? options.maxTokens() : model.maxTokens();
        maxTokens = ContextLimits.clampMaxTokensToContext(model, context, maxTokens);

        StreamOptions effective = new StreamOptions()
                .apiKey(options.apiKey())
                .temperature(options.temperature())
                .signal(options.signal())
                .maxRetries(options.maxRetries())
                .timeoutMs(options.timeoutMs())
                .headers(options.headers())
                .toolChoice(options.toolChoice())
                .maxTokens(maxTokens)
                .project(options.project())
                .location(options.location())
                .reasoning(options.reasoning() == null
                        ? StreamOptions.ThinkingLevel.OFF
                        : options.reasoning());
        return stream(model, context, effective);
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        StreamOptions effective = options == null ? new StreamOptions() : options;
        CompletableFuture.runAsync(() -> runStream(model, context, effective, stream))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        AssistantMessage output = AssistantMessage.pending(
                                model.api(), model.provider(), model.id());
                        AbortSignal signal = effective.signal();
                        output.stopReason = signal != null && signal.isAborted()
                                ? StopReason.ABORTED : StopReason.ERROR;
                        output.errorMessage = error.getMessage() == null ? String.valueOf(error) : error.getMessage();
                        stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
                    }
                    stream.end(null);
                });
        return stream;
    }

    private void runStream(Model model, Context context, StreamOptions options,
            AssistantMessageEventStream stream) {
        AssistantMessage output = AssistantMessage.pending(model.api(), model.provider(), model.id());
        AbortSignal signal = options.signal();
        try {
            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            String apiKey = GoogleVertexAuth.resolveApiKey(options.apiKey());
            String project = apiKey == null ? GoogleVertexAuth.resolveProject(options.project()) : null;
            String location = apiKey == null ? GoogleVertexAuth.resolveLocation(options.location()) : null;
            String accessToken = apiKey == null ? GoogleVertexAuth.accessToken() : null;

            Map<String, Object> params = gemini.buildParams(model, context, options);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "text/event-stream");
            if (apiKey != null) {
                headers.put("x-goog-api-key", apiKey);
            } else {
                headers.put("authorization", "Bearer " + accessToken);
            }
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String base = endpointBase(model.baseUrl(), project, location);
            String url = trimTrailingSlash(base) + "/" + model.id() + ":streamGenerateContent?alt=sse";
            SseHttp.SseResponse response = http.post(url, headers, params, signal,
                    options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));
            GoogleGenerativeAi.processResponseEvents(response.events(signal), output, stream, model);

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("Google Vertex stream ended without a finish reason");
            }
            if (output.stopReason == StopReason.ERROR || output.stopReason == StopReason.ABORTED) {
                throw new IllegalStateException(output.rawStopReason != null
                        ? "Provider stopped with: " + output.rawStopReason
                        : "An unknown error occurred");
            }
            stream.push(new AssistantMessageEvent.Done(output.stopReason, output));
        } catch (Exception error) {
            output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            output.errorMessage = error.getMessage() == null ? String.valueOf(error) : error.getMessage();
            stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
        }
    }

    static String endpointBase(String baseUrl, String project, String location) {
        String base = baseUrl;
        if (base == null || base.isBlank() || base.contains("{location}")) {
            base = "https://{location}-aiplatform.googleapis.com/v1/projects/{project}/locations/{location}/publishers/google/models";
        }
        if (project != null) {
            base = base.replace("{project}", project);
        }
        if (location != null) {
            base = base.replace("{location}", location);
        }
        if (base.contains("{project}") || base.contains("{location}")) {
            throw new IllegalArgumentException("Vertex endpoint base URL still contains placeholders: " + base);
        }
        return base;
    }

    private static String trimTrailingSlash(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
