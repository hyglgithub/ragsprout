package dev.pi.ai.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.ContentPart;
import dev.pi.ai.Context;
import dev.pi.ai.ImageContent;
import dev.pi.ai.Model;
import dev.pi.ai.ModelCompat;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.UserMessage;
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.sse.SseDecoder;
import dev.pi.ai.util.ConstrainedSamplingUtil;
import dev.pi.ai.util.ContextLimits;
import dev.pi.ai.util.Costs;
import dev.pi.ai.util.Json;
import dev.pi.ai.util.Unicode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Anthropic Messages API adapter (port of pi-ai api/anthropic-messages.ts core).
 *
 * <p>Covers the API-key path against {@code POST {baseUrl}/v1/messages} with
 * SSE streaming: system prompts, tools, budget-based and adaptive thinking
 * (selected by {@link ModelCompat#forceAdaptiveThinking()}), per-level effort
 * mapping via {@link Model#thinkingLevelMap()}, prompt-cache markers
 * (system + last tool + last user message, none/short/long retention), usage
 * and cost accounting, and the unified stop-reason mapping.</p>
 */
public final class AnthropicMessages {

    private static final Set<String> MESSAGE_EVENTS = Set.of(
            "message_start", "message_delta", "message_stop",
            "content_block_start", "content_block_delta", "content_block_stop");

    private final SseHttp http;

    public AnthropicMessages(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        if (options == null) {
            options = new StreamOptions();
        }
        if (options.apiKey() == null || options.apiKey().isBlank()) {
            // Contract: failures are encoded in the stream, never thrown.
            return errorStream(model, "No API key for provider: " + model.provider());
        }

        // Undefined caller cap means the model cap, then fit inside the context window.
        long maxTokens = options.maxTokens() != null ? options.maxTokens() : model.maxTokens();
        maxTokens = ContextLimits.clampMaxTokensToContext(model, context, maxTokens);

        StreamOptions effective = new StreamOptions()
                .apiKey(options.apiKey())
                .temperature(options.temperature())
                .signal(options.signal())
                .maxRetries(options.maxRetries())
                .timeoutMs(options.timeoutMs())
                .headers(options.headers())
                .cacheRetention(options.cacheRetention())
                .toolChoice(options.toolChoice())
                .maxTokens(maxTokens)
                .reasoning(options.reasoning());
        return stream(model, context, effective);
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        CompletableFuture.runAsync(() -> runStream(model, context, options, stream))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        // runStream handles its own errors; this guards unexpected throws.
                        emitError(stream, options,
                                AssistantMessage.pending(model.api(), model.provider(), model.id()), error);
                    } else {
                        stream.end(null);
                    }
                });
        return stream;
    }

    private void runStream(Model model, Context context, StreamOptions options,
            AssistantMessageEventStream stream) {
        AssistantMessage output = AssistantMessage.pending(model.api(), model.provider(), model.id());
        AbortSignal signal = options == null ? null : options.signal();
        SseHttp.SseResponse response = null;
        try {
            if (options == null || options.apiKey() == null || options.apiKey().isBlank()) {
                throw new IllegalStateException("No API key for provider: " + model.provider());
            }

            Map<String, Object> params = buildParams(model, context, options);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "application/json");
            headers.put("anthropic-version", "2023-06-01");
            boolean isOAuth = options.apiKey().contains("sk-ant-oat");
            if (isOAuth) {
                headers.put("authorization", "Bearer " + options.apiKey());
            } else {
                headers.put("x-api-key", options.apiKey());
            }
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = trimTrailingSlash(model.baseUrl()) + "/v1/messages";
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));

            List<Block> blocks = new ArrayList<>();
            for (SseDecoder.SseEvent sse : response.events(signal)) {
                if ("error".equals(sse.event())) {
                    throw new IllegalStateException("Anthropic stream error: " + sse.data());
                }
                if (sse.event() == null || !MESSAGE_EVENTS.contains(sse.event())) {
                    continue;
                }
                JsonNode event;
                try {
                    event = Json.parse(sse.data());
                } catch (RuntimeException e) {
                    throw new IllegalStateException(
                            "Could not parse Anthropic SSE event " + sse.event() + ": " + sse.data(), e);
                }
                handleEvent(model, output, stream, blocks, event);
            }

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("Anthropic stream ended without a stop reason");
            }
            if (output.stopReason == StopReason.ABORTED || output.stopReason == StopReason.ERROR) {
                throw new IllegalStateException(
                        output.errorMessage != null ? output.errorMessage : "An unknown error occurred");
            }

            stream.push(new AssistantMessageEvent.Done(output.stopReason, output));
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
            stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
        } finally {
            if (response != null) {
                response.close();
            }
        }
    }

    // ---------------------------------------------------------------- events

    private void handleEvent(Model model, AssistantMessage output, AssistantMessageEventStream stream,
            List<Block> blocks, JsonNode event) {
        String type = event.path("type").asText("");
        switch (type) {
            case "message_start" -> {
                JsonNode message = event.path("message");
                output.responseId = textOrNull(message.path("id"));
                output.model = message.path("model").asText(output.model);
                JsonNode usage = message.path("usage");
                output.usage.input = usage.path("input_tokens").asLong(0);
                output.usage.output = usage.path("output_tokens").asLong(0);
                output.usage.cacheRead = usage.path("cache_read_input_tokens").asLong(0);
                output.usage.cacheWrite = usage.path("cache_creation_input_tokens").asLong(0);
                long oneHour = usage.path("cache_creation").path("ephemeral_1h_input_tokens").asLong(0);
                output.usage.cacheWrite1h = oneHour;
                output.usage.totalTokens = output.usage.input + output.usage.output
                        + output.usage.cacheRead + output.usage.cacheWrite;
                Costs.calculateCost(model, output.usage);
            }
            case "content_block_start" -> {
                int index = event.path("index").asInt();
                JsonNode block = event.path("content_block");
                String blockType = block.path("type").asText("");
                switch (blockType) {
                    case "text" -> {
                        output.content.add(new TextContent(block.path("text").asText("")));
                        blocks.add(new Block(index, output.content.size() - 1));
                        stream.push(new AssistantMessageEvent.TextStart(output.content.size() - 1, output));
                    }
                    case "thinking" -> {
                        output.content.add(new ThinkingContent(
                                block.path("thinking").asText(""),
                                textOrNull(block.path("signature")), false));
                        blocks.add(new Block(index, output.content.size() - 1));
                        stream.push(new AssistantMessageEvent.ThinkingStart(output.content.size() - 1, output));
                    }
                    case "redacted_thinking" -> {
                        output.content.add(new ThinkingContent(
                                "[Reasoning redacted]", block.path("data").asText(""), true));
                        blocks.add(new Block(index, output.content.size() - 1));
                        stream.push(new AssistantMessageEvent.ThinkingStart(output.content.size() - 1, output));
                    }
                    case "tool_use" -> {
                        ToolCall toolCall = new ToolCall(
                                block.path("id").asText(),
                                block.path("name").asText(),
                                Json.toObjectMap(block.path("input")));
                        output.content.add(toolCall);
                        blocks.add(new Block(index, output.content.size() - 1));
                        stream.push(new AssistantMessageEvent.ToolCallStart(output.content.size() - 1, output));
                    }
                    default -> {
                        // Unknown block types are ignored.
                    }
                }
            }
            case "content_block_delta" -> {
                int index = findBlock(blocks, event.path("index").asInt());
                JsonNode delta = event.path("delta");
                String deltaType = delta.path("type").asText("");
                if (index >= 0) {
                    ContentPart part = output.content.get(index);
                    switch (deltaType) {
                        case "text_delta" -> {
                            if (part instanceof TextContent) {
                                String appended = delta.path("text").asText();
                                output.content.set(index,
                                        new TextContent(((TextContent) part).text() + appended));
                                stream.push(new AssistantMessageEvent.TextDelta(index, appended, output));
                            }
                        }
                        case "thinking_delta" -> {
                            if (part instanceof ThinkingContent thinking) {
                                String appended = delta.path("thinking").asText();
                                output.content.set(index, new ThinkingContent(
                                        thinking.thinking() + appended, thinking.signature(), false));
                                stream.push(new AssistantMessageEvent.ThinkingDelta(index, appended, output));
                            }
                        }
                        case "input_json_delta" -> {
                            if (part instanceof ToolCall toolCall) {
                                String chunk = delta.path("partial_json").asText();
                                toolCall.partialJson = (toolCall.partialJson == null ? "" : toolCall.partialJson) + chunk;
                                toolCall.arguments = Json.parseStreamingJson(toolCall.partialJson);
                                stream.push(new AssistantMessageEvent.ToolCallDelta(index, chunk, output));
                            }
                        }
                        case "signature_delta" -> {
                            if (part instanceof ThinkingContent thinking
                                    && thinking.signature() != null) {
                                output.content.set(index, new ThinkingContent(
                                        thinking.thinking(),
                                        thinking.signature() + delta.path("signature").asText(),
                                        false));
                            }
                        }
                        default -> {
                        }
                    }
                }
            }
            case "content_block_stop" -> {
                int index = findBlock(blocks, event.path("index").asInt());
                if (index >= 0) {
                    ContentPart part = output.content.get(index);
                    if (part instanceof TextContent text) {
                        stream.push(new AssistantMessageEvent.TextEnd(index, text.text(), output));
                    } else if (part instanceof ThinkingContent) {
                        stream.push(new AssistantMessageEvent.ThinkingEnd(index, output));
                    } else if (part instanceof ToolCall toolCall) {
                        toolCall.arguments = Json.parseStreamingJson(toolCall.partialJson);
                        toolCall.partialJson = null;
                        stream.push(new AssistantMessageEvent.ToolCallEnd(index, toolCall, output));
                    }
                }
            }
            case "message_delta" -> {
                JsonNode delta = event.path("delta");
                String stopReason = textOrNull(delta.path("stop_reason"));
                if (stopReason != null) {
                    output.rawStopReason = stopReason;
                    MappedStop mapped = mapStopReason(stopReason,
                            delta.path("stop_details").path("explanation").asText(null));
                    output.stopReason = mapped.stopReason();
                    if (mapped.errorMessage() != null) {
                        output.errorMessage = mapped.errorMessage();
                    }
                }
                JsonNode usage = event.path("usage");
                if (!usage.isMissingNode()) {
                    if (usage.hasNonNull("input_tokens")) {
                        output.usage.input = usage.path("input_tokens").asLong();
                    }
                    if (usage.hasNonNull("output_tokens")) {
                        output.usage.output = usage.path("output_tokens").asLong();
                    }
                    if (usage.hasNonNull("cache_read_input_tokens")) {
                        output.usage.cacheRead = usage.path("cache_read_input_tokens").asLong();
                    }
                    if (usage.hasNonNull("cache_creation_input_tokens")) {
                        output.usage.cacheWrite = usage.path("cache_creation_input_tokens").asLong();
                    }
                    long thinkingTokens = usage.path("output_tokens_details").path("thinking_tokens").asLong(-1);
                    if (thinkingTokens >= 0) {
                        output.usage.reasoning = thinkingTokens;
                    }
                }
                output.usage.totalTokens = output.usage.input + output.usage.output
                        + output.usage.cacheRead + output.usage.cacheWrite;
                Costs.calculateCost(model, output.usage);
            }
            case "message_stop" -> {
                // Terminal SSE marker; finalization happens after the loop.
            }
            default -> {
            }
        }
    }

    /** Maps provider block indices onto output.content positions. */
    private record Block(int providerIndex, int contentIndex) {
    }

    private static int findBlock(List<Block> blocks, int providerIndex) {
        for (Block block : blocks) {
            if (block.providerIndex() == providerIndex) {
                return block.contentIndex();
            }
        }
        return -1;
    }

    private record MappedStop(StopReason stopReason, String errorMessage) {
    }

    private static MappedStop mapStopReason(String reason, String refusalExplanation) {
        return switch (reason) {
            case "end_turn" -> new MappedStop(StopReason.STOP, null);
            case "max_tokens" -> new MappedStop(StopReason.LENGTH, null);
            case "tool_use" -> new MappedStop(StopReason.TOOL_USE, null);
            case "refusal" -> new MappedStop(StopReason.ERROR,
                    refusalExplanation != null ? refusalExplanation : "The model refused to complete the request");
            case "pause_turn" -> new MappedStop(StopReason.STOP, null);
            case "stop_sequence" -> new MappedStop(StopReason.STOP, null);
            case "sensitive" -> new MappedStop(StopReason.ERROR, "Provider stopped with: sensitive");
            default -> throw new IllegalStateException("Unhandled stop reason: " + reason);
        };
    }

    // ------------------------------------------------------------- payloads

    Map<String, Object> buildParams(Model model, Context context, StreamOptions options) {
        CacheMarker cache = CacheMarker.resolve(model, options);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", model.id());
        params.put("max_tokens", options.maxTokens() != null ? options.maxTokens() : model.maxTokens());
        params.put("stream", true);
        params.put("messages", convertMessages(context.messages(), cache.marker()));

        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            Map<String, Object> systemBlock = new LinkedHashMap<>();
            systemBlock.put("type", "text");
            systemBlock.put("text", Unicode.sanitizeSurrogates(context.systemPrompt()));
            params.put("system", List.of(cache.annotate(systemBlock)));
        }

        boolean thinkingEnabled = options.reasoning() != null
                && options.reasoning() != StreamOptions.ThinkingLevel.OFF;
        boolean supportsTemperature = model.compat().supportsTemperature() == null
                || model.compat().supportsTemperature();
        if (options.temperature() != null && !thinkingEnabled && supportsTemperature) {
            params.put("temperature", options.temperature());
        }

        if (context.tools() != null && !context.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (int i = 0; i < context.tools().size(); i++) {
                Tool tool = context.tools().get(i);
                Map<String, Object> converted = new LinkedHashMap<>();
                converted.put("name", tool.name());
                converted.put("description", tool.description());
                Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, false);
                Map<String, Object> inputSchema = new LinkedHashMap<>(
                        ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict));
                inputSchema.putIfAbsent("type", "object");
                converted.put("input_schema", inputSchema);
                if (Boolean.TRUE.equals(strict)) {
                    converted.put("strict", true);
                }
                // Cache marker rides on the last tool definition.
                if (cache.marker() != null && i == context.tools().size() - 1) {
                    converted.put("cache_control", cache.marker());
                }
                tools.add(converted);
            }
            params.put("tools", tools);
            if (options.toolChoice() != null) {
                params.put("tool_choice", Map.of("type", options.toolChoice() == StreamOptions.ToolChoice.NONE
                        ? "none" : "auto"));
            }
        }

        if (model.reasoning()) {
            applyThinking(model, params, options, thinkingEnabled);
        }

        return params;
    }

    /** Configures adaptive or budget-based thinking (port of buildParams thinking branch). */
    private static void applyThinking(Model model, Map<String, Object> params,
            StreamOptions options, boolean thinkingEnabled) {
        boolean adaptive = model.compat().forceAdaptiveThinking() != null
                && model.compat().forceAdaptiveThinking();
        if (thinkingEnabled) {
            if (adaptive) {
                params.put("thinking", Map.of("type", "adaptive", "display", "summarized"));
                String effort = mapThinkingLevelToEffort(model, options.reasoning());
                if (effort != null) {
                    params.put("output_config", Map.of("effort", effort));
                }
            } else {
                long ceiling = ((Number) params.get("max_tokens")).longValue();
                long budget = ContextLimits.thinkingBudgetForLevel(options.reasoning());
                params.put("thinking", Map.of(
                        "type", "enabled",
                        "budget_tokens", ContextLimits.clampThinkingBudgetToAnswerRoom(budget, ceiling),
                        "display", "summarized"));
            }
        } else if (options.reasoning() == StreamOptions.ThinkingLevel.OFF) {
            params.put("thinking", Map.of("type", "disabled"));
        }
    }

    /**
     * Maps a pi thinking level to an Anthropic adaptive effort, honoring the
     * model's thinkingLevelMap. Levels beyond "high" clamp to "high"
     * (port of clampReasoning).
     */
    static String mapThinkingLevelToEffort(Model model, StreamOptions.ThinkingLevel level) {
        String mapped = model.thinkingLevelMap().get(level.wireName());
        if (mapped != null) {
            return mapped;
        }
        return switch (level) {
            case MINIMAL, LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH, XHIGH, MAX -> "high";
            case OFF -> null;
        };
    }

    /** Prompt-cache retention and marker payload. */
    private record CacheMarker(StreamOptions.CacheRetention retention, Map<String, Object> marker) {

        static CacheMarker resolve(Model model, StreamOptions options) {
            StreamOptions.CacheRetention retention = options.cacheRetention() != null
                    ? options.cacheRetention()
                    : StreamOptions.CacheRetention.SHORT;
            if (retention == StreamOptions.CacheRetention.NONE) {
                return new CacheMarker(retention, null);
            }
            boolean longOk = model.compat().supportsLongCacheRetention() == null
                    || model.compat().supportsLongCacheRetention();
            if (retention == StreamOptions.CacheRetention.LONG && longOk) {
                return new CacheMarker(retention, Map.of("type", "ephemeral", "ttl", "1h"));
            }
            return new CacheMarker(retention, Map.of("type", "ephemeral"));
        }

        /** Returns a copy of the block with the cache_control marker applied. */
        Map<String, Object> annotate(Map<String, Object> block) {
            if (marker == null) {
                return block;
            }
            Map<String, Object> annotated = new LinkedHashMap<>(block);
            annotated.put("cache_control", marker);
            return annotated;
        }
    }

    static List<Map<String, Object>> convertMessages(List<dev.pi.ai.Message> messages,
            Map<String, Object> cacheControl) {
        List<Map<String, Object>> params = new ArrayList<>();
        int i = 0;
        while (i < messages.size()) {
            dev.pi.ai.Message msg = messages.get(i);
            if (msg instanceof UserMessage user) {
                List<Map<String, Object>> blocks = new ArrayList<>();
                for (ContentPart part : user.content) {
                    if (part instanceof TextContent text && !text.text().isBlank()) {
                        blocks.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(text.text())));
                    } else if (part instanceof ImageContent image) {
                        blocks.add(Map.of("type", "image", "source", Map.of(
                                "type", "base64", "media_type", image.mimeType(), "data", image.data())));
                    }
                }
                if (!blocks.isEmpty()) {
                    params.add(Map.of("role", "user", "content", blocks));
                }
                i++;
            } else if (msg instanceof AssistantMessage assistant) {
                List<Map<String, Object>> blocks = new ArrayList<>();
                for (ContentPart part : assistant.content) {
                    if (part instanceof TextContent text) {
                        if (!text.text().isBlank()) {
                            blocks.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(text.text())));
                        }
                    } else if (part instanceof ThinkingContent thinking) {
                        if (thinking.redacted()) {
                            blocks.add(Map.of("type", "redacted_thinking", "data", thinking.signature()));
                        } else if (thinking.signature() != null && !thinking.signature().isBlank()) {
                            blocks.add(Map.of("type", "thinking",
                                    "thinking", Unicode.sanitizeSurrogates(thinking.thinking()),
                                    "signature", thinking.signature()));
                        } else if (!thinking.thinking().isBlank()) {
                            // Missing signature (e.g. aborted stream): replay as plain text.
                            blocks.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(thinking.thinking())));
                        }
                    } else if (part instanceof ToolCall toolCall) {
                        Map<String, Object> use = new LinkedHashMap<>();
                        use.put("type", "tool_use");
                        use.put("id", normalizeToolCallId(toolCall.id));
                        use.put("name", toolCall.name);
                        use.put("input", toolCall.arguments == null ? Map.of() : toolCall.arguments);
                        blocks.add(use);
                    }
                }
                if (!blocks.isEmpty()) {
                    params.add(Map.of("role", "assistant", "content", blocks));
                }
                i++;
            } else if (msg instanceof ToolResultMessage toolResult) {
                // Group consecutive tool results into one user message.
                List<Map<String, Object>> blocks = new ArrayList<>();
                while (i < messages.size() && messages.get(i) instanceof ToolResultMessage result) {
                    Map<String, Object> converted = new LinkedHashMap<>();
                    converted.put("type", "tool_result");
                    converted.put("tool_use_id", normalizeToolCallId(result.toolCallId));
                    Object content = convertToolResultContent(result.content);
                    if (content != null) {
                        converted.put("content", content);
                    }
                    converted.put("is_error", result.isError);
                    blocks.add(converted);
                    i++;
                }
                params.add(Map.of("role", "user", "content", blocks));
            } else {
                i++;
            }
        }

        // Cache the conversation prefix: marker on the last user message's last block.
        if (cacheControl != null && !params.isEmpty()) {
            Map<String, Object> last = params.get(params.size() - 1);
            if ("user".equals(last.get("role"))) {
                @SuppressWarnings("unchecked")
                List<Object> content = (List<Object>) last.get("content");
                if (!content.isEmpty() && content.get(content.size() - 1) instanceof Map<?, ?> lastBlock) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> annotated = new LinkedHashMap<>((Map<String, Object>) lastBlock);
                    annotated.put("cache_control", cacheControl);
                    content.set(content.size() - 1, annotated);
                }
            }
        }
        return params;
    }

    private static Object convertToolResultContent(List<ContentPart> content) {
        boolean hasImages = content.stream().anyMatch(part -> part instanceof ImageContent);
        if (!hasImages) {
            String joined = content.stream()
                    .filter(part -> part instanceof TextContent)
                    .map(part -> ((TextContent) part).text())
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("");
            return joined.isEmpty() ? null : joined;
        }
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (ContentPart part : content) {
            if (part instanceof TextContent text && !text.text().isBlank()) {
                blocks.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(text.text())));
            } else if (part instanceof ImageContent image) {
                blocks.add(Map.of("type", "image", "source", Map.of(
                        "type", "base64", "media_type", image.mimeType(), "data", image.data())));
            }
        }
        return blocks;
    }

    /** Normalizes tool call IDs to Anthropic's [a-zA-Z0-9_-]{1,64} pattern. */
    static String normalizeToolCallId(String id) {
        String normalized = id.replaceAll("[^a-zA-Z0-9_-]", "_");
        return normalized.length() > 64 ? normalized.substring(0, 64) : normalized;
    }

    private static String textOrNull(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static AssistantMessageEventStream errorStream(Model model, String message) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
        error.stopReason = StopReason.ERROR;
        error.errorMessage = message;
        stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, error));
        return stream;
    }

    private static void emitError(AssistantMessageEventStream stream, StreamOptions options,
            AssistantMessage output, Throwable error) {
        AbortSignal signal = options == null ? null : options.signal();
        output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
        output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
        stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
        stream.end(null);
    }
}
