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
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.UserMessage;
import dev.pi.ai.Usage;
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.sse.SseDecoder;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * pi-messages API adapter (port of pi-ai api/pi-messages.ts).
 *
 * <p>Streams pi's own message protocol to a backend: a single POST of
 * {@code { model, context, options }} to {@code <baseUrl>/messages}, decoded
 * as an SSE stream of serialized assistant-message events plus a terminal
 * {@code done}/{@code error} event. This is the wire protocol spoken by the
 * Radius gateway, but any backend implementing it can be used.</p>
 */
public final class PiMessages {

    private final SseHttp http;

    public PiMessages(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        return stream(model, context, options);
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        CompletableFuture.runAsync(() -> runStream(model, context, options, stream))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        AssistantMessage output = AssistantMessage.pending(model.api(), model.provider(), model.id());
                        AbortSignal signal = options == null ? null : options.signal();
                        output.stopReason = signal != null && signal.isAborted()
                                ? StopReason.ABORTED : StopReason.ERROR;
                        output.errorMessage = error.getMessage() == null
                                ? String.valueOf(error) : error.getMessage();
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
            String apiKey = options == null ? null : options.apiKey();
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("No API key provided for provider \"" + model.provider() + "\"");
            }

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "text/event-stream");
            headers.put("content-type", "application/json");
            headers.put("authorization", "Bearer " + apiKey);
            if (options.headers() != null) {
                options.headers().forEach(headers::putIfAbsent);
            }

            String endpoint = trimTrailingSlash(model.baseUrl()) + "/messages";
            response = http.post(endpoint, headers, buildPayload(model, context, options), signal,
                    options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));
            boolean terminal = processEvents(response.events(signal), output, stream);
            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (!terminal) {
                throw new IllegalStateException(model.provider() + " stream ended without a terminal event");
            }
        } catch (Exception error) {
            output.stopReason = signal != null && signal.isAborted() ? StopReason.ABORTED : StopReason.ERROR;
            output.errorMessage = error.getMessage() == null ? String.valueOf(error) : error.getMessage();
            stream.push(new AssistantMessageEvent.ErrorEvent(output.stopReason, output));
        } finally {
            if (response != null) {
                response.close();
            }
        }
    }

    private static boolean processEvents(Iterable<SseDecoder.SseEvent> events, AssistantMessage partial,
            AssistantMessageEventStream stream) {
        Map<Integer, StringBuilder> toolJson = new LinkedHashMap<>();
        for (SseDecoder.SseEvent sse : events) {
            String data = sse.data();
            if (data == null || data.isBlank() || "[DONE]".equals(data)) {
                continue;
            }
            JsonNode event = Json.parse(data);
            String type = event.path("type").asText();
            switch (type) {
                case "start" -> stream.push(new AssistantMessageEvent.Start(partial));
                case "text_start" -> {
                    int index = event.path("contentIndex").asInt();
                    setContent(partial, index, new TextContent(""));
                    stream.push(new AssistantMessageEvent.TextStart(index, partial));
                }
                case "text_delta" -> {
                    int index = event.path("contentIndex").asInt();
                    String delta = event.path("delta").asText();
                    TextContent current = asText(partial, index);
                    setContent(partial, index, new TextContent(current.text() + delta, current.signature()));
                    stream.push(new AssistantMessageEvent.TextDelta(index, delta, partial));
                }
                case "text_end" -> {
                    int index = event.path("contentIndex").asInt();
                    String content = event.path("content").asText();
                    String signature = event.hasNonNull("contentSignature")
                            ? event.path("contentSignature").asText() : null;
                    setContent(partial, index, new TextContent(content, signature));
                    stream.push(new AssistantMessageEvent.TextEnd(index, content, partial));
                }
                case "thinking_start" -> {
                    int index = event.path("contentIndex").asInt();
                    setContent(partial, index, ThinkingContent.of(""));
                    stream.push(new AssistantMessageEvent.ThinkingStart(index, partial));
                }
                case "thinking_delta" -> {
                    int index = event.path("contentIndex").asInt();
                    String delta = event.path("delta").asText();
                    ThinkingContent current = asThinking(partial, index);
                    setContent(partial, index, new ThinkingContent(current.thinking() + delta,
                            current.signature(), current.redacted()));
                    stream.push(new AssistantMessageEvent.ThinkingDelta(index, delta, partial));
                }
                case "thinking_end" -> {
                    int index = event.path("contentIndex").asInt();
                    String content = event.path("content").asText();
                    String signature = event.hasNonNull("contentSignature")
                            ? event.path("contentSignature").asText() : null;
                    boolean redacted = event.path("redacted").asBoolean(false);
                    setContent(partial, index, new ThinkingContent(content, signature, redacted));
                    stream.push(new AssistantMessageEvent.ThinkingEnd(index, partial));
                }
                case "toolcall_start" -> {
                    int index = event.path("contentIndex").asInt();
                    String id = event.path("id").asText();
                    String name = event.path("toolName").asText();
                    setContent(partial, index, new ToolCall(id, name, Map.of()));
                    toolJson.put(index, new StringBuilder());
                    stream.push(new AssistantMessageEvent.ToolCallStart(index, partial));
                }
                case "toolcall_delta" -> {
                    int index = event.path("contentIndex").asInt();
                    String delta = event.path("delta").asText();
                    StringBuilder buffer = toolJson.computeIfAbsent(index, k -> new StringBuilder());
                    buffer.append(delta);
                    ToolCall call = asToolCall(partial, index);
                    call.arguments = Json.parseStreamingJson(buffer.toString());
                    stream.push(new AssistantMessageEvent.ToolCallDelta(index, delta, partial));
                }
                case "toolcall_end" -> {
                    int index = event.path("contentIndex").asInt();
                    JsonNode toolCall = event.path("toolCall");
                    ToolCall call = asToolCall(partial, index);
                    if (toolCall.hasNonNull("id")) {
                        call.id = toolCall.path("id").asText();
                    }
                    if (toolCall.hasNonNull("name")) {
                        call.name = toolCall.path("name").asText();
                    }
                    if (toolCall.hasNonNull("arguments")) {
                        call.arguments = Json.toObjectMap(toolCall.get("arguments"));
                    }
                    toolJson.remove(index);
                    stream.push(new AssistantMessageEvent.ToolCallEnd(index, call, partial));
                }
                case "done" -> {
                    partial.stopReason = StopReason.fromWire(event.path("reason").asText());
                    applyUsage(partial.usage, event.path("usage"));
                    if (event.hasNonNull("responseId")) {
                        partial.responseId = event.path("responseId").asText();
                    }
                    stream.push(new AssistantMessageEvent.Done(partial.stopReason, partial));
                    return true;
                }
                case "error" -> {
                    partial.stopReason = StopReason.fromWire(event.path("reason").asText());
                    applyUsage(partial.usage, event.path("usage"));
                    if (event.hasNonNull("errorMessage")) {
                        partial.errorMessage = event.path("errorMessage").asText();
                    }
                    if (event.hasNonNull("responseId")) {
                        partial.responseId = event.path("responseId").asText();
                    }
                    stream.push(new AssistantMessageEvent.ErrorEvent(partial.stopReason, partial));
                    return true;
                }
                default -> {
                    // Unknown protocol events are ignored, matching the TS converter.
                }
            }
        }
        return false;
    }

    private static Map<String, Object> buildPayload(Model model, Context context, StreamOptions options) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model.id());
        payload.put("context", contextMap(context));
        payload.put("options", optionsMap(options));
        return payload;
    }

    private static Map<String, Object> contextMap(Context context) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            out.put("systemPrompt", context.systemPrompt());
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (dev.pi.ai.Message message : context.messages()) {
            messages.add(messageMap(message));
        }
        out.put("messages", messages);
        if (context.tools() != null && !context.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (Tool tool : context.tools()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", tool.name());
                item.put("description", tool.description());
                item.put("parameters", tool.parameters());
                tools.add(item);
            }
            out.put("tools", tools);
        }
        return out;
    }

    private static Map<String, Object> messageMap(dev.pi.ai.Message message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", message.role());
        if (message instanceof UserMessage user) {
            out.put("content", contentParts(user.content));
        } else if (message instanceof AssistantMessage assistant) {
            out.put("content", contentParts(assistant.content));
            out.put("api", assistant.api);
            out.put("provider", assistant.provider);
            out.put("model", assistant.model);
            if (assistant.responseId != null) {
                out.put("responseId", assistant.responseId);
            }
            out.put("usage", usageMap(assistant.usage));
            out.put("stopReason", assistant.stopReason.wireName());
            if (assistant.errorMessage != null) {
                out.put("errorMessage", assistant.errorMessage);
            }
        } else if (message instanceof ToolResultMessage result) {
            out.put("toolCallId", result.toolCallId);
            out.put("toolName", result.toolName);
            out.put("content", contentParts(result.content));
            if (result.details != null) {
                out.put("details", result.details);
            }
            if (result.usage != null) {
                out.put("usage", usageMap(result.usage));
            }
            if (!result.addedToolNames.isEmpty()) {
                out.put("addedToolNames", result.addedToolNames);
            }
            out.put("isError", result.isError);
        }
        out.put("timestamp", message.timestamp());
        return out;
    }

    private static List<Map<String, Object>> contentParts(List<ContentPart> parts) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ContentPart part : parts) {
            Map<String, Object> item = new LinkedHashMap<>();
            if (part instanceof TextContent text) {
                item.put("type", "text");
                item.put("text", text.text());
                if (text.signature() != null) {
                    item.put("textSignature", text.signature());
                }
            } else if (part instanceof ThinkingContent thinking) {
                item.put("type", "thinking");
                item.put("thinking", thinking.thinking());
                if (thinking.signature() != null) {
                    item.put("thinkingSignature", thinking.signature());
                }
                if (thinking.redacted()) {
                    item.put("redacted", true);
                }
            } else if (part instanceof ImageContent image) {
                item.put("type", "image");
                item.put("data", image.data());
                item.put("mimeType", image.mimeType());
            } else if (part instanceof ToolCall call) {
                item.put("type", "toolCall");
                item.put("id", call.id);
                item.put("name", call.name);
                item.put("arguments", call.arguments == null ? Map.of() : call.arguments);
                if (call.thoughtSignature != null) {
                    item.put("thoughtSignature", call.thoughtSignature);
                }
                if (call.namespace != null) {
                    item.put("namespace", call.namespace);
                }
            }
            out.add(item);
        }
        return out;
    }

    private static Map<String, Object> optionsMap(StreamOptions options) {
        if (options == null) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (options.temperature() != null) {
            out.put("temperature", options.temperature());
        }
        if (options.maxTokens() != null) {
            out.put("maxTokens", options.maxTokens());
        }
        if (options.reasoning() != null) {
            out.put("reasoning", options.reasoning().wireName());
        }
        if (options.cacheRetention() != null && options.cacheRetention() != StreamOptions.CacheRetention.NONE) {
            out.put("cacheRetention", options.cacheRetention().name().toLowerCase(Locale.ROOT));
        }
        if (options.toolChoice() != null) {
            out.put("toolChoice", options.toolChoice() == StreamOptions.ToolChoice.NONE ? "none" : "auto");
        }
        return out;
    }

    private static Map<String, Object> usageMap(Usage usage) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("input", usage.input);
        out.put("output", usage.output);
        out.put("cacheRead", usage.cacheRead);
        out.put("cacheWrite", usage.cacheWrite);
        out.put("totalTokens", usage.totalTokens);
        Map<String, Object> cost = new LinkedHashMap<>();
        cost.put("input", usage.cost.input);
        cost.put("output", usage.cost.output);
        cost.put("cacheRead", usage.cost.cacheRead);
        cost.put("cacheWrite", usage.cost.cacheWrite);
        cost.put("total", usage.cost.total);
        out.put("cost", cost);
        return out;
    }

    private static void applyUsage(Usage usage, JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return;
        }
        usage.input = node.path("input").asLong();
        usage.output = node.path("output").asLong();
        usage.cacheRead = node.path("cacheRead").asLong();
        usage.cacheWrite = node.path("cacheWrite").asLong();
        usage.totalTokens = node.path("totalTokens").asLong();
        JsonNode cost = node.path("cost");
        if (!cost.isMissingNode()) {
            usage.cost.input = cost.path("input").asDouble();
            usage.cost.output = cost.path("output").asDouble();
            usage.cost.cacheRead = cost.path("cacheRead").asDouble();
            usage.cost.cacheWrite = cost.path("cacheWrite").asDouble();
            usage.cost.total = cost.path("total").asDouble();
        }
    }

    private static void setContent(AssistantMessage partial, int index, ContentPart part) {
        while (partial.content.size() <= index) {
            partial.content.add(null);
        }
        partial.content.set(index, part);
    }

    private static TextContent asText(AssistantMessage partial, int index) {
        ContentPart part = index < partial.content.size() ? partial.content.get(index) : null;
        return part instanceof TextContent text ? text : new TextContent("");
    }

    private static ThinkingContent asThinking(AssistantMessage partial, int index) {
        ContentPart part = index < partial.content.size() ? partial.content.get(index) : null;
        return part instanceof ThinkingContent thinking ? thinking : ThinkingContent.of("");
    }

    private static ToolCall asToolCall(AssistantMessage partial, int index) {
        ContentPart part = index < partial.content.size() ? partial.content.get(index) : null;
        return part instanceof ToolCall toolCall ? toolCall : new ToolCall();
    }

    private static String trimTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}