package dev.pi.ai.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.ContentPart;
import dev.pi.ai.Context;
import dev.pi.ai.ImageContent;
import dev.pi.ai.Message;
import dev.pi.ai.Model;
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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Mistral Conversations adapter (port of pi-ai api/mistral-conversations.ts core).
 *
 * <p>Uses the native {@code /v1/chat/completions} SSE endpoint and covers
 * streamed text, thinking chunks, function calls, usage/cache accounting, and
 * stop-reason mapping. Advanced fields such as response format, prompt caching
 * affinity, and grammar-constrained tools are not yet wired.</p>
 */
public final class MistralConversations {

    private static final int TOOL_CALL_ID_LENGTH = 9;

    private final SseHttp http;

    public MistralConversations(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        if (options == null) {
            options = new StreamOptions();
        }
        if (options.apiKey() == null || options.apiKey().isBlank()) {
            return errorStream(model, "No API key for provider: " + model.provider());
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
                .reasoning(options.reasoning());
        return stream(model, context, effective);
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        CompletableFuture.runAsync(() -> runStream(model, context, options, stream))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        AssistantMessage output = AssistantMessage.pending(
                                model.api(), model.provider(), model.id());
                        AbortSignal signal = options == null ? null : options.signal();
                        output.stopReason = signal != null && signal.isAborted()
                                ? StopReason.ABORTED : StopReason.ERROR;
                        output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
                        stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
                    }
                    stream.end(null);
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
            headers.put("accept", "text/event-stream");
            headers.put("authorization", "Bearer " + options.apiKey());
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = trimTrailingSlash(model.baseUrl()) + "/v1/chat/completions";
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));
            consumeChatStream(response.events(signal), output, stream, model);

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("Mistral stream ended without a finish reason");
            }
            if (output.stopReason == StopReason.ERROR || output.stopReason == StopReason.ABORTED) {
                throw new IllegalStateException(output.errorMessage == null
                        ? "An unknown error occurred" : output.errorMessage);
            }
            stream.push(new AssistantMessageEvent.Done(output.stopReason, output));
        } catch (Exception error) {
            output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
            stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
        } finally {
            if (response != null) {
                response.close();
            }
        }
    }

    private static void consumeChatStream(Iterable<SseDecoder.SseEvent> events,
            AssistantMessage output, AssistantMessageEventStream stream, Model model) {
        CurrentBlock current = null;
        Map<String, ToolStreamSlot> toolSlots = new LinkedHashMap<>();

        for (SseDecoder.SseEvent sse : events) {
            String data = sse.data();
            if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
                continue;
            }
            JsonNode chunk = Json.parse(data);
            if (chunk.path("id").asText(null) != null) {
                output.responseId = chunk.path("id").asText();
            }

            JsonNode usage = chunk.path("usage");
            if (!usage.isMissingNode()) {
                long promptTokens = usage.path("prompt_tokens").asLong(0);
                long cachedTokens = cachedPromptTokens(usage, promptTokens);
                output.usage.input = Math.max(0, promptTokens - cachedTokens);
                output.usage.output = usage.path("completion_tokens").asLong(0);
                output.usage.cacheRead = cachedTokens;
                output.usage.cacheWrite = 0;
                output.usage.totalTokens = usage.path("total_tokens").asLong(
                        output.usage.input + output.usage.output + output.usage.cacheRead + output.usage.cacheWrite);
                Costs.calculateCost(model, output.usage);
            }

            JsonNode choice = chunk.path("choices").path(0);
            if (choice.isMissingNode()) {
                continue;
            }

            String finishReason = choice.path("finish_reason").asText(null);
            if (finishReason != null && !finishReason.isBlank()) {
                output.rawStopReason = finishReason;
                StopReason mapped = mapChatStopReason(finishReason);
                output.stopReason = mapped;
                if (mapped == StopReason.ERROR) {
                    output.errorMessage = finishReason.equals("error")
                            ? "Provider stopped with: error"
                            : "Provider stopped with: " + finishReason;
                }
            }

            JsonNode delta = choice.path("delta");
            if (delta.isMissingNode()) {
                continue;
            }

            JsonNode content = delta.path("content");
            if (!content.isMissingNode() && !content.isNull()) {
                if (content.isTextual()) {
                    current = appendTextBlock(current, content.asText(), output, stream);
                } else if (content.isArray()) {
                    for (JsonNode item : content) {
                        if (item.isTextual()) {
                            current = appendTextBlock(current, item.asText(), output, stream);
                        } else if ("text".equals(item.path("type").asText())) {
                            current = appendTextBlock(current, item.path("text").asText(""), output, stream);
                        } else if ("thinking".equals(item.path("type").asText())) {
                            StringBuilder thinking = new StringBuilder();
                            for (JsonNode part : item.path("thinking")) {
                                thinking.append(part.path("text").asText(""));
                            }
                            if (thinking.length() > 0) {
                                current = appendThinkingBlock(current, thinking.toString(), output, stream);
                            }
                        }
                    }
                }
            }

            JsonNode toolCalls = delta.path("tool_calls");
            if (toolCalls.isArray()) {
                for (JsonNode toolCall : toolCalls) {
                    if (current != null) {
                        finishCurrent(current, output, stream);
                        current = null;
                    }
                    appendToolCall(toolCall, toolSlots, output, stream);
                }
            }
        }

        if (current != null) {
            finishCurrent(current, output, stream);
        }
        for (ToolStreamSlot slot : toolSlots.values()) {
            ToolCall toolCall = (ToolCall) output.content.get(slot.index);
            toolCall.arguments = Json.parseStreamingJson(slot.partialJson.toString());
            stream.push(new AssistantMessageEvent.ToolCallEnd(slot.index, toolCall, output));
        }
    }

    private static CurrentBlock appendTextBlock(CurrentBlock current, String delta,
            AssistantMessage output, AssistantMessageEventStream stream) {
        String sanitized = Unicode.sanitizeSurrogates(delta);
        if (current == null || !"text".equals(current.kind)) {
            if (current != null) {
                finishCurrent(current, output, stream);
            }
            current = new CurrentBlock("text", output.content.size());
            output.content.add(new TextContent(""));
            stream.push(new AssistantMessageEvent.TextStart(current.index, output));
        }
        current.text.append(sanitized);
        output.content.set(current.index, new TextContent(current.text.toString()));
        stream.push(new AssistantMessageEvent.TextDelta(current.index, sanitized, output));
        return current;
    }

    private static CurrentBlock appendThinkingBlock(CurrentBlock current, String delta,
            AssistantMessage output, AssistantMessageEventStream stream) {
        String sanitized = Unicode.sanitizeSurrogates(delta);
        if (current == null || !"thinking".equals(current.kind)) {
            if (current != null) {
                finishCurrent(current, output, stream);
            }
            current = new CurrentBlock("thinking", output.content.size());
            output.content.add(new ThinkingContent("", null, false));
            stream.push(new AssistantMessageEvent.ThinkingStart(current.index, output));
        }
        current.text.append(sanitized);
        output.content.set(current.index, new ThinkingContent(current.text.toString(), null, false));
        stream.push(new AssistantMessageEvent.ThinkingDelta(current.index, sanitized, output));
        return current;
    }

    private static void finishCurrent(CurrentBlock current, AssistantMessage output,
            AssistantMessageEventStream stream) {
        if ("text".equals(current.kind)) {
            output.content.set(current.index, new TextContent(current.text.toString()));
            stream.push(new AssistantMessageEvent.TextEnd(current.index, current.text.toString(), output));
        } else {
            output.content.set(current.index, new ThinkingContent(current.text.toString(), null, false));
            stream.push(new AssistantMessageEvent.ThinkingEnd(current.index, output));
        }
    }

    private static void appendToolCall(JsonNode toolCall, Map<String, ToolStreamSlot> slots,
            AssistantMessage output, AssistantMessageEventStream stream) {
        String rawId = toolCall.path("id").asText(null);
        int index = toolCall.path("index").asInt(0);
        String callId = rawId != null && !rawId.isBlank() && !"null".equals(rawId)
                ? rawId : deriveToolCallId("toolcall:" + index);
        String key = callId + ":" + index;
        ToolStreamSlot slot = slots.get(key);
        if (slot == null) {
            ToolCall block = new ToolCall();
            block.id = callId;
            block.name = toolCall.path("function").path("name").asText("");
            block.arguments = new LinkedHashMap<>();
            output.content.add(block);
            slot = new ToolStreamSlot(output.content.size() - 1);
            slots.put(key, slot);
            stream.push(new AssistantMessageEvent.ToolCallStart(slot.index, output));
        }

        ToolCall block = (ToolCall) output.content.get(slot.index);
        JsonNode args = toolCall.path("function").path("arguments");
        String argsDelta = args.isTextual() ? args.asText() : Json.write(args.isMissingNode() || args.isNull()
                ? Map.of() : Json.toObjectMap(args));
        slot.partialJson.append(argsDelta);
        block.arguments = Json.parseStreamingJson(slot.partialJson.toString());
        stream.push(new AssistantMessageEvent.ToolCallDelta(slot.index, argsDelta, output));
    }

    private static long cachedPromptTokens(JsonNode usage, long promptTokens) {
        JsonNode details = usage.path("prompt_tokens_details").path("cached_tokens");
        if (details.isMissingNode()) {
            details = usage.path("prompt_token_details").path("cached_tokens");
        }
        if (details.isMissingNode()) {
            details = usage.path("num_cached_tokens");
        }
        long cached = details.isNumber() ? details.asLong(0) : 0;
        return Math.min(promptTokens, Math.max(0, cached));
    }

    private static StopReason mapChatStopReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return StopReason.STOP;
        }
        return switch (reason) {
            case "stop" -> StopReason.STOP;
            case "length", "model_length" -> StopReason.LENGTH;
            case "tool_calls" -> StopReason.TOOL_USE;
            default -> StopReason.ERROR;
        };
    }

    // ------------------------------------------------------------- payloads

    Map<String, Object> buildParams(Model model, Context context, StreamOptions options) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", model.id());
        params.put("stream", true);
        List<Map<String, Object>> messages = new ArrayList<>();
        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            messages.add(Map.of("role", "system",
                    "content", Unicode.sanitizeSurrogates(context.systemPrompt())));
        }
        messages.addAll(convertMessages(context, model.input().contains("image")));
        params.put("messages", messages);

        if (context.tools() != null && !context.tools().isEmpty()) {
            params.put("tools", convertTools(context.tools()));
        }
        if (options.temperature() != null) {
            params.put("temperature", options.temperature());
        }
        if (options.maxTokens() != null) {
            params.put("max_tokens", options.maxTokens());
        }
        if (options.toolChoice() != null) {
            params.put("tool_choice", options.toolChoice() == StreamOptions.ToolChoice.NONE
                    ? "none" : "auto");
        }

        if (model.reasoning() && options.reasoning() != null
                && options.reasoning() != StreamOptions.ThinkingLevel.OFF) {
            if (usesReasoningEffort(model)) {
                params.put("reasoning_effort", mapReasoningEffort(model, options.reasoning()));
            } else {
                params.put("prompt_mode", "reasoning");
            }
        }
        return params;
    }

    static List<Map<String, Object>> convertMessages(Context context, boolean supportsImages) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Message message : context.messages()) {
            if (message instanceof UserMessage user) {
                List<Map<String, Object>> chunks = new ArrayList<>();
                boolean hadImages = false;
                for (ContentPart part : user.content) {
                    if (part instanceof TextContent text) {
                        chunks.add(Map.of("type", "text",
                                "text", Unicode.sanitizeSurrogates(text.text())));
                    } else if (part instanceof ImageContent image) {
                        if (supportsImages) {
                            chunks.add(Map.of("type", "image_url",
                                    "imageUrl", "data:" + image.mimeType() + ";base64," + image.data()));
                        } else {
                            hadImages = true;
                        }
                    }
                }
                if (chunks.isEmpty() && hadImages) {
                    chunks.add(Map.of("type", "text",
                            "text", "(image omitted: model does not support images)"));
                }
                if (!chunks.isEmpty()) {
                    result.add(Map.of("role", "user", "content", chunks));
                }
            } else if (message instanceof AssistantMessage assistant) {
                List<Map<String, Object>> contentParts = new ArrayList<>();
                List<Map<String, Object>> toolCalls = new ArrayList<>();
                for (ContentPart block : assistant.content) {
                    if (block instanceof TextContent text && !text.text().isBlank()) {
                        contentParts.add(Map.of("type", "text",
                                "text", Unicode.sanitizeSurrogates(text.text())));
                    } else if (block instanceof ThinkingContent thinking && !thinking.thinking().isBlank()) {
                        contentParts.add(Map.of("type", "thinking", "thinking",
                                List.of(Map.of("type", "text",
                                        "text", Unicode.sanitizeSurrogates(thinking.thinking())))));
                    } else if (block instanceof ToolCall toolCall) {
                        toolCalls.add(Map.of(
                                "id", toolCall.id,
                                "type", "function",
                                "function", Map.of(
                                        "name", toolCall.name,
                                        "arguments", Json.write(toolCall.arguments == null
                                                ? Map.of() : toolCall.arguments)),
                                "index", 0));
                    }
                }
                if (!contentParts.isEmpty() || !toolCalls.isEmpty()) {
                    Map<String, Object> messageMap = new LinkedHashMap<>();
                    messageMap.put("role", "assistant");
                    messageMap.put("prefix", false);
                    if (!contentParts.isEmpty()) {
                        messageMap.put("content", contentParts);
                    }
                    if (!toolCalls.isEmpty()) {
                        messageMap.put("tool_calls", toolCalls);
                    }
                    result.add(messageMap);
                }
            } else if (message instanceof ToolResultMessage toolResult) {
                String textResult = toolResult.text();
                boolean hasImages = toolResult.content.stream().anyMatch(part -> part instanceof ImageContent);
                String toolText = buildToolResultText(textResult, hasImages, supportsImages, toolResult.isError);
                List<Map<String, Object>> content = new ArrayList<>();
                content.add(Map.of("type", "text", "text", Unicode.sanitizeSurrogates(toolText)));
                if (supportsImages) {
                    for (ContentPart part : toolResult.content) {
                        if (part instanceof ImageContent image) {
                            content.add(Map.of("type", "image_url",
                                    "imageUrl", "data:" + image.mimeType() + ";base64," + image.data()));
                        }
                    }
                }
                result.add(Map.of(
                        "role", "tool",
                        "toolCallId", toolResult.toolCallId,
                        "name", toolResult.toolName,
                        "content", content));
            }
        }
        return result;
    }

    private static String buildToolResultText(String text, boolean hasImages, boolean supportsImages,
            boolean isError) {
        String trimmed = text.trim();
        String errorPrefix = isError ? "[tool error] " : "";
        if (!trimmed.isEmpty()) {
            String imageSuffix = hasImages && !supportsImages
                    ? "\n[tool image omitted: model does not support images]" : "";
            return errorPrefix + trimmed + imageSuffix;
        }
        if (hasImages) {
            if (supportsImages) {
                return isError ? "[tool error] (see attached image)" : "(see attached image)";
            }
            return isError
                    ? "[tool error] (image omitted: model does not support images)"
                    : "(image omitted: model does not support images)";
        }
        return isError ? "[tool error] (no tool output)" : "(no tool output)";
    }

    private static List<Map<String, Object>> convertTools(List<Tool> tools) {
        List<Map<String, Object>> converted = new ArrayList<>();
        for (Tool tool : tools) {
            Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, true);
            Map<String, Object> parameters = new LinkedHashMap<>(
                    ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict));
            parameters.putIfAbsent("type", "object");
            converted.add(Map.of("type", "function", "function", Map.of(
                    "name", tool.name(),
                    "description", tool.description() == null ? "" : tool.description(),
                    "parameters", parameters,
                    "strict", Boolean.TRUE.equals(strict))));
        }
        return converted;
    }

    private static boolean usesReasoningEffort(Model model) {
        return model.id().equals("mistral-small-2603")
                || model.id().equals("mistral-small-latest")
                || model.id().equals("mistral-medium-3.5");
    }

    private static String mapReasoningEffort(Model model, StreamOptions.ThinkingLevel level) {
        String mapped = model.thinkingLevelMap().get(level.wireName());
        return mapped != null ? mapped : "high";
    }

    private static String deriveToolCallId(String seed) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString().substring(0, TOOL_CALL_ID_LENGTH);
        } catch (Exception e) {
            return Integer.toHexString(seed.hashCode()).substring(0, TOOL_CALL_ID_LENGTH);
        }
    }

    private static AssistantMessageEventStream errorStream(Model model, String message) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
        error.stopReason = StopReason.ERROR;
        error.errorMessage = message;
        stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, error));
        return stream;
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static final class CurrentBlock {
        private final String kind;
        private final int index;
        private final StringBuilder text = new StringBuilder();

        private CurrentBlock(String kind, int index) {
            this.kind = kind;
            this.index = index;
        }
    }

    private static final class ToolStreamSlot {
        private final int index;
        private final StringBuilder partialJson = new StringBuilder();

        private ToolStreamSlot(int index) {
            this.index = index;
        }
    }
}
