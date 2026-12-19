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
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.sse.SseDecoder;
import dev.pi.ai.util.ConstrainedSamplingUtil;
import dev.pi.ai.util.ContextLimits;
import dev.pi.ai.util.Costs;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * OpenAI Responses API adapter (port of pi-ai api/openai-responses.ts core).
 *
 * <p>Streams {@code /responses} SSE events into the unified assistant event
 * stream, covering text, reasoning summary/text, function calls, usage, and
 * status-to-stop-reason mapping. Advanced capabilities from the TS original
 * (strict schema tools, grammar tools, deferred/additional tools, service-tier
 * pricing) are not yet wired.</p>
 */
public final class OpenAiResponses {

    private static final long MIN_OUTPUT_TOKENS = 16;

    private final SseHttp http;

    public OpenAiResponses(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        return streamSimpleAt(model, context, options,
                trimTrailingSlash(model.baseUrl()) + "/responses");
    }

    public AssistantMessageEventStream streamSimpleAt(Model model, Context context, StreamOptions options,
            String endpoint) {
        if (options == null) {
            options = new StreamOptions();
        }
        if (options.apiKey() == null || options.apiKey().isBlank()) {
            return errorStream(model, "No API key for provider: " + model.provider());
        }
        long maxTokens = options.maxTokens() != null ? options.maxTokens() : model.maxTokens();
        maxTokens = ContextLimits.clampMaxTokensToContext(model, context, maxTokens);
        return streamAt(model, context, options.maxTokens(maxTokens), endpoint);
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        return streamAt(model, context, options,
                trimTrailingSlash(model.baseUrl()) + "/responses");
    }

    public AssistantMessageEventStream streamAt(Model model, Context context, StreamOptions options,
            String endpoint) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        CompletableFuture.runAsync(() -> runStream(model, context, options, stream, endpoint))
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
            AssistantMessageEventStream stream, String endpoint) {
        AssistantMessage output = AssistantMessage.pending(model.api(), model.provider(), model.id());
        AbortSignal signal = options == null ? null : options.signal();
        SseHttp.SseResponse response = null;
        try {
            Map<String, String> grammarToolInputProperties = ConstrainedSamplingUtil.createGrammarToolInputProperties(context.tools(), true);
            Map<String, Object> params = buildParams(model, context, options, grammarToolInputProperties);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "application/json");
            headers.put("authorization", "Bearer " + options.apiKey());
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = endpoint;
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));
            processResponseEvents(response.events(signal), output, stream, model, grammarToolInputProperties);

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("OpenAI Responses stream ended without a stop reason");
            }
            if (output.stopReason == StopReason.ERROR || output.stopReason == StopReason.ABORTED) {
                throw new IllegalStateException(output.errorMessage == null ? "An unknown error occurred" : output.errorMessage);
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

    private static void processResponseEvents(Iterable<SseDecoder.SseEvent> events,
            AssistantMessage output, AssistantMessageEventStream stream, Model model,
            Map<String, String> grammarToolInputProperties) {
        Map<Integer, ResponseSlot> slots = new LinkedHashMap<>();
        boolean[] sawTerminal = { false };
        for (SseDecoder.SseEvent sse : events) {
            String data = sse.data();
            if (data == null || data.isBlank()) {
                continue;
            }
            JsonNode event = Json.parse(data);
            String type = event.path("type").asText();
            switch (type) {
                case "response.created" -> output.responseId = event.path("response").path("id").asText();
                case "response.output_item.added" -> {
                    int index = event.path("output_index").asInt();
                    JsonNode item = event.path("item");
                    createSlot(index, item, output, stream, slots, grammarToolInputProperties);
                }
                case "response.reasoning_summary_text.delta",
                        "response.reasoning_text.delta" -> {
                    ResponseSlot slot = getSlot(slots, event.path("output_index").asInt(), "thinking");
                    if (slot == null) {
                        continue;
                    }
                    String delta = event.path("delta").asText();
                    slot.text.append(delta);
                    stream.push(new AssistantMessageEvent.ThinkingDelta(slot.contentIndex, delta, output));
                }
                case "response.output_text.delta", "response.refusal.delta" -> {
                    ResponseSlot slot = getSlot(slots, event.path("output_index").asInt(), "text");
                    if (slot == null) {
                        continue;
                    }
                    String delta = event.path("delta").asText();
                    slot.text.append(delta);
                    stream.push(new AssistantMessageEvent.TextDelta(slot.contentIndex, delta, output));
                }
                case "response.function_call_arguments.delta" -> {
                    ResponseSlot slot = getSlot(slots, event.path("output_index").asInt(), "tool");
                    if (slot == null) {
                        continue;
                    }
                    String delta = event.path("delta").asText();
                    slot.partialJson.append(delta);
                    slot.toolCall.arguments = Json.parseStreamingJson(slot.partialJson.toString());
                    stream.push(new AssistantMessageEvent.ToolCallDelta(slot.contentIndex, delta, output));
                }
                case "response.custom_tool_call_input.delta" -> {
                    ResponseSlot slot = getSlot(slots, event.path("output_index").asInt(), "tool");
                    if (slot == null || slot.customInputBuffer == null) {
                        continue;
                    }
                    String nextInput = currentCustomInput(slot) + event.path("delta").asText();
                    String delta = ConstrainedSamplingUtil.appendGrammarToolInputJsonDelta(
                            slot.customInputBuffer, slot.customInputProperty, nextInput, false);
                    slot.toolCall.arguments.put(slot.customInputProperty, nextInput);
                    if (delta != null) {
                        stream.push(new AssistantMessageEvent.ToolCallDelta(slot.contentIndex, delta, output));
                    }
                }
                case "response.custom_tool_call_input.done" -> {
                    ResponseSlot slot = getSlot(slots, event.path("output_index").asInt(), "tool");
                    if (slot == null || slot.customInputBuffer == null) {
                        continue;
                    }
                    String nextInput = event.path("input").asText("");
                    String delta = ConstrainedSamplingUtil.appendGrammarToolInputJsonDelta(
                            slot.customInputBuffer, slot.customInputProperty, nextInput, true);
                    slot.toolCall.arguments.put(slot.customInputProperty, nextInput);
                    if (delta != null) {
                        stream.push(new AssistantMessageEvent.ToolCallDelta(slot.contentIndex, delta, output));
                    }
                }
                case "response.output_item.done" -> finishItem(event.path("item"), event.path("output_index").asInt(),
                        output, stream, slots, grammarToolInputProperties);
                case "response.completed", "response.incomplete" -> {
                    finalizeResponse(event.path("response"), output, model);
                    sawTerminal[0] = true;
                }
                case "response.failed" -> {
                    sawTerminal[0] = true;
                    JsonNode failed = event.path("response");
                    JsonNode error = failed.path("error");
                    String message = error.isMissingNode()
                            ? failed.path("incomplete_details").path("reason").asText("Unknown error (no error details in response)")
                            : error.path("code").asText("unknown") + ": " + error.path("message").asText("no message");
                    throw new IllegalStateException(message);
                }
                case "error" -> throw new IllegalStateException(
                        "Error Code " + event.path("code").asText("unknown") + ": " + event.path("message").asText("Unknown error"));
                default -> {
                }
            }
        }
        if (!sawTerminal[0]) {
            throw new IllegalStateException("OpenAI Responses stream ended before a terminal response event");
        }
    }

    private static void createSlot(int outputIndex, JsonNode item, AssistantMessage output,
            AssistantMessageEventStream stream, Map<Integer, ResponseSlot> slots,
            Map<String, String> grammarToolInputProperties) {
        String itemType = item.path("type").asText();
        ResponseSlot slot = new ResponseSlot();
        slot.contentIndex = output.content.size();
        if ("reasoning".equals(itemType)) {
            ThinkingContent thinking = new ThinkingContent("", null, false);
            output.content.add(thinking);
            slot.kind = "thinking";
            slots.put(outputIndex, slot);
            stream.push(new AssistantMessageEvent.ThinkingStart(slot.contentIndex, output));
        } else if ("message".equals(itemType)) {
            TextContent text = new TextContent("");
            output.content.add(text);
            slot.kind = "text";
            slots.put(outputIndex, slot);
            stream.push(new AssistantMessageEvent.TextStart(slot.contentIndex, output));
        } else if ("function_call".equals(itemType) || "custom_tool_call".equals(itemType)) {
            ToolCall toolCall = new ToolCall();
            toolCall.id = item.path("call_id").asText() + "|" + item.path("id").asText();
            toolCall.name = item.path("name").asText();
            if ("custom_tool_call".equals(itemType)) {
                String inputProperty = grammarToolInputProperties.getOrDefault(toolCall.name, "input");
                String input = item.path("input").asText("");
                toolCall.arguments = new LinkedHashMap<>();
                toolCall.arguments.put(inputProperty, input);
                slot.customInputProperty = inputProperty;
                slot.customInputBuffer = new ConstrainedSamplingUtil.GrammarToolInputJsonBuffer("");
            }
            output.content.add(toolCall);
            slot.kind = "tool";
            slot.toolCall = toolCall;
            slot.partialJson = new StringBuilder(item.path("arguments").asText(""));
            slots.put(outputIndex, slot);
            stream.push(new AssistantMessageEvent.ToolCallStart(slot.contentIndex, output));
        }
    }

    private static void finishItem(JsonNode item, int outputIndex, AssistantMessage output,
            AssistantMessageEventStream stream, Map<Integer, ResponseSlot> slots,
            Map<String, String> grammarToolInputProperties) {
        String itemType = item.path("type").asText();
        ResponseSlot slot = slots.get(outputIndex);
        if (slot == null) {
            slot = new ResponseSlot();
            slot.contentIndex = output.content.size();
            slots.put(outputIndex, slot);
        }
        if ("reasoning".equals(itemType)) {
            String summary = joinTexts(item.path("summary"));
            String content = joinTexts(item.path("content"));
            ThinkingContent thinking = (ThinkingContent) output.content.get(slot.contentIndex);
            ThinkingContent updated = new ThinkingContent(
                    summary.isEmpty() && content.isEmpty() ? thinking.thinking() : (summary.isEmpty() ? content : summary),
                    Json.write(item), false);
            output.content.set(slot.contentIndex, updated);
            stream.push(new AssistantMessageEvent.ThinkingEnd(slot.contentIndex, output));
        } else if ("message".equals(itemType)) {
            String content = joinOutputText(item.path("content"));
            output.content.set(slot.contentIndex, new TextContent(content));
            stream.push(new AssistantMessageEvent.TextEnd(slot.contentIndex, content, output));
        } else if ("function_call".equals(itemType)) {
            ToolCall toolCall = slot.toolCall;
            toolCall.arguments = Json.parseStreamingJson(item.path("arguments").asText(
                    slot.partialJson == null ? "{}" : slot.partialJson.toString()));
            if (!item.path("namespace").isMissingNode()) {
                toolCall.namespace = item.path("namespace").asText();
            }
            stream.push(new AssistantMessageEvent.ToolCallEnd(slot.contentIndex, toolCall, output));
        } else if ("custom_tool_call".equals(itemType)) {
            ToolCall toolCall = slot.toolCall;
            if (slot.customInputBuffer != null) {
                String nextInput = item.path("input").asText("");
                String delta = ConstrainedSamplingUtil.appendGrammarToolInputJsonDelta(
                        slot.customInputBuffer, slot.customInputProperty, nextInput, true);
                toolCall.arguments.put(slot.customInputProperty, nextInput);
                if (delta != null) {
                    stream.push(new AssistantMessageEvent.ToolCallDelta(slot.contentIndex, delta, output));
                }
            } else {
                toolCall.arguments = new LinkedHashMap<>();
                toolCall.arguments.put("input", item.path("input").asText(""));
            }
            if (!item.path("namespace").isMissingNode()) {
                toolCall.namespace = item.path("namespace").asText();
            }
            stream.push(new AssistantMessageEvent.ToolCallEnd(slot.contentIndex, toolCall, output));
        }
        slots.remove(outputIndex);
    }

    private static ResponseSlot getSlot(Map<Integer, ResponseSlot> slots, int index, String kind) {
        ResponseSlot slot = slots.get(index);
        return slot != null && kind.equals(slot.kind) ? slot : null;
    }

    private static String currentCustomInput(ResponseSlot slot) {
        Object value = slot.toolCall.arguments.get(slot.customInputProperty);
        return value instanceof String string ? string : "";
    }

    private static void finalizeResponse(JsonNode response, AssistantMessage output, Model model) {
        String id = response.path("id").asText();
        if (!id.isEmpty()) {
            output.responseId = id;
        }
        JsonNode usageNode = response.path("usage");
        if (!usageNode.isMissingNode()) {
            JsonNode inputDetails = usageNode.path("input_tokens_details");
            long cachedTokens = inputDetails.path("cached_tokens").asLong(0);
            long cacheWriteTokens = inputDetails.path("cache_write_tokens").asLong(0);
            output.usage.input = Math.max(0, usageNode.path("input_tokens").asLong(0) - cachedTokens - cacheWriteTokens);
            output.usage.output = usageNode.path("output_tokens").asLong(0);
            output.usage.cacheRead = cachedTokens;
            output.usage.cacheWrite = cacheWriteTokens;
            output.usage.reasoning = usageNode.path("output_tokens_details").path("reasoning_tokens").asLong(0);
            output.usage.totalTokens = usageNode.path("total_tokens").asLong(0);
            Costs.calculateCost(model, output.usage);
        }

        String status = response.path("status").asText();
        String incompleteReason = response.path("incomplete_details").path("reason").asText();
        output.rawStopReason = incompleteReason.isEmpty() ? status : status + "." + incompleteReason;
        StopReason mapped = mapStopReason(status, incompleteReason);
        output.stopReason = mapped;
        if (output.content.stream().anyMatch(part -> part instanceof ToolCall) && output.stopReason == StopReason.STOP) {
            output.stopReason = StopReason.TOOL_USE;
        }
    }

    private static StopReason mapStopReason(String status, String incompleteReason) {
        if (status == null || status.isEmpty()) {
            return StopReason.STOP;
        }
        return switch (status) {
            case "completed" -> StopReason.STOP;
            case "incomplete" -> "max_output_tokens".equals(incompleteReason) ? StopReason.LENGTH : StopReason.ERROR;
            case "failed", "cancelled" -> StopReason.ERROR;
            default -> StopReason.STOP;
        };
    }

    private static String joinTexts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                texts.add(item.path("text").asText());
            }
        }
        return String.join("\n\n", texts);
    }

    private static String joinOutputText(JsonNode array) {
        StringBuilder text = new StringBuilder();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                if ("output_text".equals(item.path("type").asText())) {
                    text.append(item.path("text").asText());
                } else if (item.has("refusal")) {
                    text.append(item.path("refusal").asText());
                }
            }
        }
        return text.toString();
    }

    // ------------------------------------------------------------- payloads

    static Map<String, Object> buildParams(Model model, Context context, StreamOptions options,
            Map<String, String> grammarToolInputProperties) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", model.id());
        params.put("input", convertResponsesMessages(model, context, grammarToolInputProperties));
        params.put("stream", true);
        params.put("store", false);
        long maxTokens = options.maxTokens() != null ? options.maxTokens() : model.maxTokens();
        params.put("max_output_tokens", Math.max(MIN_OUTPUT_TOKENS, maxTokens));
        if (options.temperature() != null) {
            params.put("temperature", options.temperature());
        }
        if (model.reasoning() && options.reasoning() != null
                && options.reasoning() != StreamOptions.ThinkingLevel.OFF) {
            String wireLevel = options.reasoning().wireName();
            String effort = model.thinkingLevelMap().getOrDefault(wireLevel, wireLevel);
            params.put("reasoning", Map.of("effort", clampEffort(effort), "summary", "auto"));
        }
        if (context.tools() != null && !context.tools().isEmpty()) {
            params.put("tools", convertResponsesTools(context.tools()));
            if (options.toolChoice() != null) {
                params.put("tool_choice", options.toolChoice() == StreamOptions.ToolChoice.NONE
                        ? "none" : "auto");
            }
        }
        return params;
    }

    static List<Map<String, Object>> convertResponsesMessages(Model model, Context context,
            Map<String, String> grammarToolInputProperties) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            Map<String, Object> system = new LinkedHashMap<>();
            system.put("role", model.reasoning() ? "developer" : "system");
            system.put("content", context.systemPrompt());
            items.add(system);
        }
        for (dev.pi.ai.Message message : context.messages()) {
            if (message instanceof UserMessage user) {
                List<Map<String, Object>> content = new ArrayList<>();
                for (ContentPart part : user.content) {
                    if (part instanceof TextContent text) {
                        content.add(Map.of("type", "input_text", "text", text.text()));
                    } else if (part instanceof ImageContent image) {
                        content.add(Map.of("type", "input_image", "detail", "auto",
                                "image_url", "data:" + image.mimeType() + ";base64," + image.data()));
                    }
                }
                if (!content.isEmpty()) {
                    items.add(Map.of("role", "user", "content", content));
                }
            } else if (message instanceof AssistantMessage assistant) {
                for (ContentPart part : assistant.content) {
                    if (part instanceof TextContent text && !text.text().isEmpty()) {
                        Map<String, Object> content = new LinkedHashMap<>();
                        content.put("type", "output_text");
                        content.put("text", text.text());
                        content.put("annotations", List.of());
                        items.add(Map.of("type", "message", "role", "assistant", "content", List.of(content)));
                    } else if (part instanceof ToolCall toolCall) {
                        String[] ids = toolCall.id.split("\\|", 2);
                        Map<String, Object> call = new LinkedHashMap<>();
                        String customInputProperty = grammarToolInputProperties.get(toolCall.name);
                        if (customInputProperty != null) {
                            call.put("type", "custom_tool_call");
                            call.put("call_id", normalizeIdPart(ids[0]));
                            call.put("name", toolCall.name);
                            call.put("input", ConstrainedSamplingUtil.getGrammarToolInput(
                                    toolCall.name, toolCall.arguments, customInputProperty));
                        } else {
                            call.put("type", "function_call");
                            call.put("call_id", normalizeIdPart(ids[0]));
                            call.put("name", toolCall.name);
                            call.put("arguments", Json.write(toolCall.arguments == null ? Map.of() : toolCall.arguments));
                        }
                        if (ids.length == 2 && !ids[1].isBlank()) {
                            call.put("id", normalizeIdPart(ids[1]));
                        }
                        items.add(call);
                    }
                }
            } else if (message instanceof ToolResultMessage toolResult) {
                String callId = toolResult.toolCallId.split("\\|", 2)[0];
                String outputType = grammarToolInputProperties.containsKey(toolResult.toolName)
                        ? "custom_tool_call_output" : "function_call_output";
                items.add(Map.of("type", outputType, "call_id", callId,
                        "output", convertToolResultOutput(toolResult)));
            }
        }
        return items;
    }

    private static Object convertToolResultOutput(ToolResultMessage toolResult) {
        boolean hasImages = toolResult.content.stream().anyMatch(part -> part instanceof ImageContent);
        String text = toolResult.text();
        if (!hasImages) {
            return text.isEmpty() ? "(no tool output)" : text;
        }
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (!text.isEmpty()) {
            blocks.add(Map.of("type", "input_text", "text", text));
        }
        for (ContentPart part : toolResult.content) {
            if (part instanceof ImageContent image) {
                blocks.add(Map.of("type", "input_image", "detail", "auto",
                        "image_url", "data:" + image.mimeType() + ";base64," + image.data()));
            }
        }
        return blocks;
    }

    private static List<Map<String, Object>> convertResponsesTools(List<Tool> tools) {
        List<Map<String, Object>> converted = new ArrayList<>();
        for (Tool tool : tools) {
            ConstrainedSamplingUtil.GrammarConstrainedSampling grammar =
                    ConstrainedSamplingUtil.resolveGrammarConstrainedSampling(tool, true);
            if (grammar != null) {
                Map<String, Object> custom = new LinkedHashMap<>();
                custom.put("type", "custom");
                custom.put("name", tool.name());
                custom.put("description", tool.description());
                custom.put("format", Map.of("type", "grammar",
                        "syntax", grammar.format(), "definition", grammar.definition()));
                converted.add(custom);
                continue;
            }

            Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, true);
            Map<String, Object> parameters = new LinkedHashMap<>(
                    ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict));
            parameters.putIfAbsent("type", "object");
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("type", "function");
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.put("parameters", parameters);
            function.put("strict", Boolean.TRUE.equals(strict));
            converted.add(function);
        }
        return converted;
    }

    private static String normalizeIdPart(String id) {
        String sanitized = id.replaceAll("[^a-zA-Z0-9_-]", "_");
        String normalized = sanitized.length() > 64 ? sanitized.substring(0, 64) : sanitized;
        return normalized.replaceAll("_+$", "");
    }

    private static String clampEffort(String effort) {
        return switch (effort) {
            case "minimal", "low" -> "low";
            case "medium" -> "medium";
            default -> "high";
        };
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

    private static final class ResponseSlot {
        private String kind;
        private int contentIndex;
        private final StringBuilder text = new StringBuilder();
        private ToolCall toolCall;
        private StringBuilder partialJson;
        private String customInputProperty;
        private ConstrainedSamplingUtil.GrammarToolInputJsonBuffer customInputBuffer;
    }
}
