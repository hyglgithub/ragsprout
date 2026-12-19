package dev.pi.ai.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.AssistantMessageEvent;
import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.ContentPart;
import dev.pi.ai.ImageContent;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.StopReason;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.UserMessage;
import dev.pi.ai.http.SseHttp;
import dev.pi.ai.sse.SseDecoder;
import dev.pi.ai.util.ConstrainedSamplingUtil;
import dev.pi.ai.util.Costs;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenAI Chat Completions adapter (port of pi-ai api/openai-completions.ts core).
 *
 * <p>Works against any OpenAI-compatible {@code /chat/completions} endpoint via
 * {@code baseUrl}. Streams text/reasoning/tool-call deltas, maps
 * {@code finish_reason} to unified stop reasons, and reads usage from the
 * terminal chunk ({@code stream_options.include_usage}).</p>
 */
public final class OpenAiCompletions {

    private final SseHttp http;

    public OpenAiCompletions(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        if (options == null) {
            options = new StreamOptions();
        }
        if (options.apiKey() == null || options.apiKey().isBlank()) {
            AssistantMessageEventStream stream = new AssistantMessageEventStream();
            AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
            error.stopReason = StopReason.ERROR;
            error.errorMessage = "No API key for provider: " + model.provider();
            stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, error));
            stream.end(null);
            return stream;
        }
        // Undefined caller cap means the model cap, clamped to the context window.
        long maxTokens = options.maxTokens() != null ? options.maxTokens() : model.maxTokens();
        maxTokens = dev.pi.ai.util.ContextLimits.clampMaxTokensToContext(model, context, maxTokens);
        return stream(model, context, options.maxTokens(maxTokens));
    }

    public AssistantMessageEventStream stream(Model model, Context context, StreamOptions options) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        CompletableFuture.runAsync(() -> runStream(model, context, options, stream))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        AssistantMessage output = AssistantMessage.pending(
                                model.api(), model.provider(), model.id());
                        output.stopReason = StopReason.ERROR;
                        output.errorMessage = error.getMessage() != null ? error.getMessage() : String.valueOf(error);
                        stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, output));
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
            Map<String, Object> params = buildParams(model, context, options);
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

            stream.push(new AssistantMessageEvent.Start(output));

            // Tool calls stream by index; this map tracks index -> content position.
            Map<Integer, Integer> toolCallIndexToContent = new ConcurrentHashMap<>();
            String finishReason = null;

            for (SseDecoder.SseEvent sse : response.events(signal)) {
                String data = sse.data();
                if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
                    continue;
                }
                JsonNode chunk;
                try {
                    chunk = Json.parse(data);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("Could not parse OpenAI SSE chunk: " + data, e);
                }
                JsonNode choice = chunk.path("choices").path(0);
                JsonNode delta = choice.path("delta");

                if (delta.hasNonNull("content")) {
                    String text = delta.path("content").asText();
                    if (output.content.isEmpty() || !(output.content.get(output.content.size() - 1)
                            instanceof TextContent)) {
                        output.content.add(new TextContent(""));
                        stream.push(new AssistantMessageEvent.TextStart(output.content.size() - 1, output));
                    }
                    int index = output.content.size() - 1;
                    output.content.set(index,
                            new TextContent(((TextContent) output.content.get(index)).text() + text));
                    stream.push(new AssistantMessageEvent.TextDelta(index, text, output));
                }

                if (delta.hasNonNull("reasoning_content")) {
                    String reasoning = delta.path("reasoning_content").asText();
                    if (output.content.isEmpty() || !(output.content.get(output.content.size() - 1)
                            instanceof ThinkingContent)) {
                        output.content.add(ThinkingContent.of(""));
                        stream.push(new AssistantMessageEvent.ThinkingStart(output.content.size() - 1, output));
                    }
                    int index = output.content.size() - 1;
                    ThinkingContent thinking = (ThinkingContent) output.content.get(index);
                    output.content.set(index, ThinkingContent.of(thinking.thinking() + reasoning));
                    stream.push(new AssistantMessageEvent.ThinkingDelta(index, reasoning, output));
                }

                if (delta.has("tool_calls") && delta.path("tool_calls").isArray()) {
                    for (JsonNode callNode : delta.path("tool_calls")) {
                        int callIndex = callNode.path("index").asInt(0);
                        int contentIndex = toolCallIndexToContent.computeIfAbsent(callIndex, idx -> {
                            ToolCall toolCall = new ToolCall(
                                    callNode.path("id").asText("call_" + idx), "", new LinkedHashMap<>());
                            output.content.add(toolCall);
                            int position = output.content.size() - 1;
                            stream.push(new AssistantMessageEvent.ToolCallStart(position, output));
                            return position;
                        });
                        ToolCall toolCall = (ToolCall) output.content.get(contentIndex);
                        JsonNode function = callNode.path("function");
                        if (function.hasNonNull("name")) {
                            toolCall.name = toolCall.name + function.path("name").asText();
                        }
                        if (function.hasNonNull("arguments")) {
                            String args = function.path("arguments").asText();
                            toolCall.partialJson = (toolCall.partialJson == null ? "" : toolCall.partialJson) + args;
                            stream.push(new AssistantMessageEvent.ToolCallDelta(contentIndex, args, output));
                        }
                    }
                }

                if (choice.hasNonNull("finish_reason")) {
                    finishReason = choice.path("finish_reason").asText();
                }

                JsonNode usageNode = chunk.path("usage");
                if (!usageNode.isMissingNode()) {
                    // Port of openai-completions.ts usage handling: prompt_tokens
                    // includes cached reads (and some providers cached writes), so
                    // both are split out. Field fallbacks cover OpenAI
                    // (prompt_tokens_details.cached_tokens), DeepSeek
                    // (prompt_cache_hit_tokens), and Kimi (top-level cached_tokens).
                    long promptTokens = usageNode.path("prompt_tokens").asLong(0);
                    long cacheRead = firstNonNull(
                            usageNode.path("prompt_tokens_details").path("cached_tokens"),
                            usageNode.path("prompt_cache_hit_tokens"),
                            usageNode.path("cached_tokens"));
                    long cacheWrite = usageNode.path("prompt_tokens_details").path("cache_write_tokens").asLong(0);
                    output.usage.input = Math.max(0, promptTokens - cacheRead - cacheWrite);
                    output.usage.output = usageNode.path("completion_tokens").asLong(output.usage.output);
                    output.usage.cacheRead = cacheRead;
                    output.usage.cacheWrite = cacheWrite;
                    output.usage.totalTokens = output.usage.input + output.usage.output
                            + output.usage.cacheRead + output.usage.cacheWrite;
                    Costs.calculateCost(model, output.usage);
                }
            }

            // Finalize tool calls.
            for (Map.Entry<Integer, Integer> entry : toolCallIndexToContent.entrySet()) {
                ToolCall toolCall = (ToolCall) output.content.get(entry.getValue());
                if (toolCall.partialJson != null) {
                    toolCall.arguments = Json.parseStreamingJson(toolCall.partialJson);
                    toolCall.partialJson = null;
                }
                stream.push(new AssistantMessageEvent.ToolCallEnd(entry.getValue(), toolCall, output));
            }
            for (ContentPart part : output.content) {
                if (part instanceof TextContent text) {
                    stream.push(new AssistantMessageEvent.TextEnd(-1, text.text(), output));
                } else if (part instanceof ThinkingContent) {
                    stream.push(new AssistantMessageEvent.ThinkingEnd(-1, output));
                }
            }

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            output.stopReason = mapFinishReason(finishReason, !toolCallIndexToContent.isEmpty());
            Costs.calculateCost(model, output.usage);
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

    private static long firstNonNull(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            if (node != null && !node.isMissingNode() && !node.isNull()) {
                return node.asLong(0);
            }
        }
        return 0;
    }

    private static StopReason mapFinishReason(String finishReason, boolean hasToolCalls) {
        if (finishReason == null) {
            return hasToolCalls ? StopReason.TOOL_USE : StopReason.STOP;
        }
        return switch (finishReason) {
            case "stop" -> StopReason.STOP;
            case "length" -> StopReason.LENGTH;
            case "tool_calls", "function_call" -> StopReason.TOOL_USE;
            case "content_filter" -> StopReason.ERROR;
            default -> StopReason.STOP;
        };
    }

    // ------------------------------------------------------------- payloads

    Map<String, Object> buildParams(Model model, Context context, StreamOptions options) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", model.id());
        params.put("messages", convertMessages(context));
        params.put("stream", true);
        params.put("stream_options", Map.of("include_usage", true));
        params.put("max_tokens", options.maxTokens() != null ? options.maxTokens() : model.maxTokens());
        if (options.temperature() != null) {
            params.put("temperature", options.temperature());
        }
        if (options.reasoning() != null && options.reasoning() != StreamOptions.ThinkingLevel.OFF && model.reasoning()) {
            // Effort levels beyond "high" clamp down (port of clampReasoning).
            String effort = switch (options.reasoning()) {
                case MEDIUM -> "medium";
                case HIGH, XHIGH, MAX -> "high";
                default -> "low";
            };
            params.put("reasoning_effort", effort);
        }

        if (isSiliconFlow(model)) {
            // Local patch (wok-rag-agent): SiliconFlow / Qwen3 uses enable_thinking instead of reasoning_effort.
            boolean enableThinking = options.reasoning() != null
                    && options.reasoning() != StreamOptions.ThinkingLevel.OFF;
            params.put("enable_thinking", enableThinking);
        }

        if (context.tools() != null && !context.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (Tool tool : context.tools()) {
                ConstrainedSamplingUtil.GrammarConstrainedSampling grammar =
                        ConstrainedSamplingUtil.resolveGrammarConstrainedSampling(tool, true);
                if (grammar != null) {
                    Map<String, Object> custom = new LinkedHashMap<>();
                    custom.put("name", tool.name());
                    custom.put("description", tool.description() == null ? "" : tool.description());
                    custom.put("format", Map.of("type", "grammar", "grammar", Map.of(
                            "syntax", grammar.format(), "definition", grammar.definition())));
                    tools.add(Map.of("type", "custom", "custom", custom));
                    continue;
                }

                Map<String, Object> function = new LinkedHashMap<>();
                function.put("name", tool.name());
                function.put("description", tool.description());
                Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, true);
                Map<String, Object> schema = new LinkedHashMap<>(
                        ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict));
                schema.putIfAbsent("type", "object");
                function.put("parameters", schema);
                function.put("strict", Boolean.TRUE.equals(strict));
                tools.add(Map.of("type", "function", "function", function));
            }
            params.put("tools", tools);
            if (options.toolChoice() != null) {
                params.put("tool_choice", options.toolChoice() == StreamOptions.ToolChoice.NONE
                        ? "none" : "auto");
            }
        }
        return params;
    }

    static boolean isSiliconFlow(Model model) {
        if (model == null) {
            return false;
        }
        if (model.provider() != null && "siliconflow".equalsIgnoreCase(model.provider())) {
            return true;
        }
        String baseUrl = model.baseUrl();
        return baseUrl != null && baseUrl.toLowerCase(java.util.Locale.ROOT).contains("siliconflow");
    }

    static List<Map<String, Object>> convertMessages(Context context) {
        List<Map<String, Object>> params = new ArrayList<>();
        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            params.add(Map.of("role", "system", "content", context.systemPrompt()));
        }
        for (dev.pi.ai.Message msg : context.messages()) {
            if (msg instanceof UserMessage user) {
                params.add(Map.of("role", "user", "content", user.text()));
            } else if (msg instanceof AssistantMessage assistant) {
                Map<String, Object> message = new LinkedHashMap<>();
                message.put("role", "assistant");
                List<Map<String, Object>> calls = new ArrayList<>();
                StringBuilder text = new StringBuilder();
                for (ContentPart part : assistant.content) {
                    if (part instanceof TextContent t) {
                        text.append(t.text());
                    } else if (part instanceof ToolCall toolCall) {
                        Map<String, Object> call = new LinkedHashMap<>();
                        call.put("id", toolCall.id);
                        call.put("type", "function");
                        call.put("function", Map.of(
                                "name", toolCall.name,
                                "arguments", Json.write(toolCall.arguments == null ? Map.of() : toolCall.arguments)));
                        calls.add(call);
                    }
                }
                if (text.length() > 0 || calls.isEmpty()) {
                    message.put("content", text.toString());
                } else {
                    message.put("content", null);
                }
                if (!calls.isEmpty()) {
                    message.put("tool_calls", calls);
                }
                params.add(message);
            } else if (msg instanceof ToolResultMessage toolResult) {
                params.add(Map.of(
                        "role", "tool",
                        "tool_call_id", toolResult.toolCallId,
                        "content", toolResult.text()));
            }
        }
        return params;
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
