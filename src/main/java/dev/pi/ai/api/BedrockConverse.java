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
import dev.pi.ai.util.ConstrainedSamplingUtil;
import dev.pi.ai.util.ContextLimits;
import dev.pi.ai.util.Costs;
import dev.pi.ai.util.Json;
import dev.pi.ai.util.Unicode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Amazon Bedrock Converse adapter (port of pi-ai
 * {@code api/bedrock-converse-stream.ts} core request/response shape).
 *
 * <p>The bearer-token path uses the non-streaming
 * {@code POST {baseUrl}/model/{modelId}/converse}; AWS SigV4-authenticated
 * requests use {@code /converse-stream} with AWS event-stream decoding.</p>
 */
public final class BedrockConverse {

    private static final String EMPTY_TEXT_PLACEHOLDER = "<empty>";
    private static final String REDACTED_THINKING_PLACEHOLDER = "[Reasoning redacted]";

    private final SseHttp http;

    public BedrockConverse(SseHttp http) {
        this.http = http;
    }

    public AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        if (options == null) {
            options = new StreamOptions();
        }
        if ((options.apiKey() == null || options.apiKey().isBlank())
                && !BedrockSigV4.hasEnvironmentCredentials()) {
            return errorStream(model, "No API key or AWS credentials for provider: " + model.provider());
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
                .cacheRetention(options.cacheRetention())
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
            if (options == null || (options.apiKey() == null || options.apiKey().isBlank())) {
                if (!BedrockSigV4.hasEnvironmentCredentials()) {
                    throw new IllegalStateException("No API key or AWS credentials for provider: " + model.provider());
                }
                runSignedConverseStream(model, context, options, output, stream, signal,
                        BedrockSigV4.environmentCredentials());
                return;
            }

            Map<String, Object> params = buildParams(model, context, options);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("accept", "application/json");
            headers.put("authorization", "Bearer " + options.apiKey());
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = trimTrailingSlash(model.baseUrl()) + "/model/" + model.id() + "/converse";
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            parseResponse(Json.parse(response.bodyText()), output, stream, model);

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("Bedrock stream ended without a stop reason");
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


    void runSignedConverseStream(Model model, Context context, StreamOptions options,
            AssistantMessage output, AssistantMessageEventStream stream, AbortSignal signal,
            BedrockSigV4.Credentials credentials) throws Exception {
        if (options == null) {
            options = new StreamOptions();
        }
        String url = trimTrailingSlash(model.baseUrl()) + "/model/" + model.id() + "/converse-stream";
        Map<String, Object> params = buildParams(model, context, options);
        params.remove("modelId");
        byte[] payload = Json.write(params).getBytes(StandardCharsets.UTF_8);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        headers.put("x-amzn-bedrock-content-type", "application/json");
        headers.put("accept", "application/vnd.amazon.bedrock.conversestream");
        headers.putAll(model.headers());
        if (options.headers() != null) {
            options.headers().forEach(headers::put);
        }

        String region = BedrockSigV4.resolveRegion(model.baseUrl());
        Map<String, String> signedHeaders = BedrockSigV4.sign("POST", url, region, credentials, payload, headers);

        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("POST");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(options.timeoutMs() == null ? 0
                : Math.toIntExact(Math.min(options.timeoutMs(), Integer.MAX_VALUE)));
        connection.setDoOutput(true);
        signedHeaders.forEach((name, value) -> {
            if (!name.equalsIgnoreCase("content-length") && !name.equalsIgnoreCase("host")) {
                connection.setRequestProperty(name, value);
            }
        });
        connection.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(payload);
        }
        int statusCode = connection.getResponseCode();
        InputStream responseStream;
        try {
            responseStream = connection.getInputStream();
        } catch (IOException errorBody) {
            InputStream error = connection.getErrorStream();
            responseStream = error == null ? InputStream.nullInputStream() : error;
        }
        if (statusCode >= 400) {
            String errorBody = new String(responseStream.readAllBytes(), StandardCharsets.UTF_8);
            connection.disconnect();
            throw new IllegalStateException("HTTP " + statusCode
                    + (errorBody.isBlank() ? "" : ": " + errorBody));
        }

        InputStream input = responseStream;
        if (signal != null) {
            signal.addListener(s -> closeQuietly(input));
        }

        Map<Integer, Integer> blockPositions = new LinkedHashMap<>();
        Iterator<AwsEventStream.Event> events = AwsEventStream.decode(input);
        while (events.hasNext()) {
            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            dispatchSignedEvent(events.next(), output, stream, blockPositions, model);
        }

        if (signal != null && signal.isAborted()) {
            throw new IllegalStateException("Request was aborted");
        }
        if (output.stopReason == StopReason.PENDING) {
            throw new IllegalStateException("Bedrock stream ended without a stop reason");
        }
        if (output.stopReason == StopReason.ERROR || output.stopReason == StopReason.ABORTED) {
            throw new IllegalStateException(output.errorMessage == null
                    ? "An unknown error occurred" : output.errorMessage);
        }
        stream.push(new AssistantMessageEvent.Done(output.stopReason, output));
    }

    private static void dispatchSignedEvent(AwsEventStream.Event event, AssistantMessage output,
            AssistantMessageEventStream stream, Map<Integer, Integer> blockPositions, Model model) {
        String eventType = event.headers().get(":event-type");
        if (eventType == null) {
            return;
        }
        String text = new String(event.payload(), StandardCharsets.UTF_8);
        JsonNode json = Json.tryParse(text);
        if (json == null) {
            return;
        }

        switch (eventType) {
            case "messageStart" -> stream.push(new AssistantMessageEvent.Start(output));
            case "contentBlockStart" -> {
                int blockIndex = json.path("contentBlockIndex").asInt(-1);
                JsonNode toolUse = json.path("start").path("toolUse");
                if (blockIndex >= 0 && !toolUse.isMissingNode() && !toolUse.isNull()) {
                    ToolCall block = new ToolCall();
                    block.id = toolUse.path("toolUseId").asText("");
                    block.name = toolUse.path("name").asText("");
                    int contentIndex = output.content.size();
                    output.content.add(block);
                    blockPositions.put(blockIndex, contentIndex);
                    stream.push(new AssistantMessageEvent.ToolCallStart(contentIndex, output));
                }
            }
            case "contentBlockDelta" -> {
                int blockIndex = json.path("contentBlockIndex").asInt(-1);
                JsonNode delta = json.path("delta");
                if (blockIndex < 0) {
                    return;
                }
                String deltaText = delta.path("text").asText(null);
                if (deltaText != null) {
                    Integer contentIndex = blockPositions.get(blockIndex);
                    if (contentIndex == null) {
                        contentIndex = output.content.size();
                        output.content.add(new TextContent(""));
                        blockPositions.put(blockIndex, contentIndex);
                        stream.push(new AssistantMessageEvent.TextStart(contentIndex, output));
                    }
                    ContentPart part = output.content.get(contentIndex);
                    if (part instanceof TextContent current) {
                        String combined = current.text() + deltaText;
                        output.content.set(contentIndex, new TextContent(combined, current.signature()));
                        stream.push(new AssistantMessageEvent.TextDelta(contentIndex, deltaText, output));
                    }
                    return;
                }

                JsonNode toolUseDelta = delta.path("toolUse");
                if (!toolUseDelta.isMissingNode() && !toolUseDelta.isNull()) {
                    Integer contentIndex = blockPositions.get(blockIndex);
                    if (contentIndex != null && output.content.get(contentIndex) instanceof ToolCall block) {
                        String inputDelta = toolUseDelta.path("input").asText("");
                        block.partialJson = (block.partialJson == null ? "" : block.partialJson) + inputDelta;
                        block.arguments = Json.parseStreamingJson(block.partialJson);
                        stream.push(new AssistantMessageEvent.ToolCallDelta(contentIndex, inputDelta, output));
                    }
                    return;
                }

                JsonNode reasoning = delta.path("reasoningContent");
                if (!reasoning.isMissingNode() && !reasoning.isNull()) {
                    Integer contentIndex = blockPositions.get(blockIndex);
                    if (contentIndex == null) {
                        contentIndex = output.content.size();
                        output.content.add(new ThinkingContent("", null, false));
                        blockPositions.put(blockIndex, contentIndex);
                        stream.push(new AssistantMessageEvent.ThinkingStart(contentIndex, output));
                    }
                    if (output.content.get(contentIndex) instanceof ThinkingContent current) {
                        String thinkingDelta = reasoning.path("text").asText(null);
                        String signatureDelta = reasoning.path("signature").asText(null);
                        String redacted = reasoning.path("redactedContent").asText(null);
                        String newText = current.thinking();
                        String newSignature = current.signature();
                        boolean newRedacted = current.redacted();
                        if (thinkingDelta != null) {
                            newText = newText + thinkingDelta;
                            stream.push(new AssistantMessageEvent.ThinkingDelta(contentIndex,
                                    thinkingDelta, output));
                        }
                        if (signatureDelta != null && !newRedacted) {
                            newSignature = (newSignature == null ? "" : newSignature) + signatureDelta;
                        }
                        if (redacted != null) {
                            newRedacted = true;
                            newSignature = redacted;
                            newText = REDACTED_THINKING_PLACEHOLDER;
                            stream.push(new AssistantMessageEvent.ThinkingDelta(contentIndex,
                                    REDACTED_THINKING_PLACEHOLDER, output));
                        }
                        output.content.set(contentIndex, new ThinkingContent(newText, newSignature, newRedacted));
                    }
                }
            }
            case "contentBlockStop" -> {
                int blockIndex = json.path("contentBlockIndex").asInt(-1);
                Integer contentIndex = blockPositions.remove(blockIndex);
                if (contentIndex == null || contentIndex >= output.content.size()) {
                    return;
                }
                ContentPart part = output.content.get(contentIndex);
                if (part instanceof TextContent current) {
                    stream.push(new AssistantMessageEvent.TextEnd(contentIndex, current.text(), output));
                } else if (part instanceof ThinkingContent) {
                    stream.push(new AssistantMessageEvent.ThinkingEnd(contentIndex, output));
                } else if (part instanceof ToolCall block) {
                    block.arguments = Json.parseStreamingJson(block.partialJson);
                    block.partialJson = null;
                    stream.push(new AssistantMessageEvent.ToolCallEnd(contentIndex, block, output));
                }
            }
            case "messageStop" -> {
                String rawReason = json.path("stopReason").asText(null);
                if (rawReason != null) {
                    output.rawStopReason = rawReason;
                    StopReason mapped = mapStopReason(rawReason);
                    output.stopReason = mapped;
                    if (mapped == StopReason.ERROR) {
                        output.errorMessage = "Provider stopped with: " + rawReason;
                    }
                }
            }
            case "metadata" -> {
                JsonNode usage = json.path("usage");
                if (!usage.isMissingNode() && !usage.isNull()) {
                    output.usage.input = usage.path("inputTokens").asLong(0);
                    output.usage.output = usage.path("outputTokens").asLong(0);
                    output.usage.cacheRead = usage.path("cacheReadInputTokens").asLong(0);
                    output.usage.cacheWrite = usage.path("cacheWriteInputTokens").asLong(0);
                    output.usage.totalTokens = usage.path("totalTokens").asLong(
                            output.usage.input + output.usage.output + output.usage.cacheRead + output.usage.cacheWrite);
                    Costs.calculateCost(model, output.usage);
                }
            }
            case "internalServerException", "modelStreamErrorException", "validationException",
                    "throttlingException", "serviceUnavailableException" -> {
                String message = json.path("message").asText(eventType);
                throw new IllegalStateException(message);
            }
            default -> {
            }
        }
    }

    private static void closeQuietly(InputStream input) {
        try {
            if (input != null) {
                input.close();
            }
        } catch (IOException ignored) {
            // Best-effort abort close.
        }
    }
    // ---------------------------------------------------------------- parse

    private static void parseResponse(JsonNode json, AssistantMessage output,
            AssistantMessageEventStream stream, Model model) {
        stream.push(new AssistantMessageEvent.Start(output));

        JsonNode message = json.path("output").path("message");
        JsonNode content = message.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if (block.path("text").isTextual()) {
                    appendTextBlock(block.path("text").asText(), output, stream);
                } else if (block.hasNonNull("toolUse")) {
                    appendToolUseBlock(block.path("toolUse"), output, stream);
                } else if (block.hasNonNull("reasoningContent")) {
                    appendReasoningBlock(block.path("reasoningContent"), output, stream);
                }
            }
        }

        JsonNode stop = json.path("stopReason");
        if (stop.isTextual()) {
            output.rawStopReason = stop.asText();
            StopReason mapped = mapStopReason(stop.asText());
            output.stopReason = mapped;
            if (mapped == StopReason.ERROR) {
                output.errorMessage = "Provider stopped with: " + stop.asText();
            }
        }

        JsonNode usage = json.path("usage");
        if (!usage.isMissingNode() && !usage.isNull()) {
            output.usage.input = usage.path("inputTokens").asLong(0);
            output.usage.output = usage.path("outputTokens").asLong(0);
            output.usage.cacheRead = usage.path("cacheReadInputTokens").asLong(0);
            output.usage.cacheWrite = usage.path("cacheWriteInputTokens").asLong(0);
            output.usage.totalTokens = usage.path("totalTokens").asLong(
                    output.usage.input + output.usage.output + output.usage.cacheRead + output.usage.cacheWrite);
            Costs.calculateCost(model, output.usage);
        }
    }

    private static void appendTextBlock(String text, AssistantMessage output,
            AssistantMessageEventStream stream) {
        String sanitized = Unicode.sanitizeSurrogates(text);
        int index = output.content.size();
        output.content.add(new TextContent(sanitized));
        stream.push(new AssistantMessageEvent.TextStart(index, output));
        stream.push(new AssistantMessageEvent.TextEnd(index, sanitized, output));
    }

    private static void appendThinkingBlock(String thinking, String signature, boolean redacted,
            AssistantMessage output, AssistantMessageEventStream stream) {
        int index = output.content.size();
        output.content.add(new ThinkingContent(thinking, signature, redacted));
        stream.push(new AssistantMessageEvent.ThinkingStart(index, output));
        stream.push(new AssistantMessageEvent.ThinkingEnd(index, output));
    }

    private static void appendToolUseBlock(JsonNode toolUse, AssistantMessage output,
            AssistantMessageEventStream stream) {
        ToolCall block = new ToolCall();
        block.id = toolUse.path("toolUseId").asText("");
        block.name = toolUse.path("name").asText("");
        block.arguments = objectMap(toolUse.path("input"));
        int index = output.content.size();
        output.content.add(block);
        stream.push(new AssistantMessageEvent.ToolCallStart(index, output));
        stream.push(new AssistantMessageEvent.ToolCallEnd(index, block, output));
    }

    private static void appendReasoningBlock(JsonNode reasoningContent, AssistantMessage output,
            AssistantMessageEventStream stream) {
        JsonNode reasoningText = reasoningContent.path("reasoningText");
        if (!reasoningText.isMissingNode() && !reasoningText.isNull()) {
            String text = Unicode.sanitizeSurrogates(reasoningText.path("text").asText(""));
            String signature = reasoningText.path("signature").asText(null);
            appendThinkingBlock(text, signature, false, output, stream);
            return;
        }
        JsonNode redactedContent = reasoningContent.path("redactedContent");
        if (!redactedContent.isMissingNode() && !redactedContent.isNull()) {
            String signature = redactedContent.isTextual() ? redactedContent.asText() : null;
            appendThinkingBlock(REDACTED_THINKING_PLACEHOLDER, signature, true, output, stream);
        }
    }

    private static StopReason mapStopReason(String reason) {
        return switch (reason) {
            case "end_turn", "stop_sequence" -> StopReason.STOP;
            case "max_tokens", "model_context_window_exceeded" -> StopReason.LENGTH;
            case "tool_use" -> StopReason.TOOL_USE;
            default -> StopReason.ERROR;
        };
    }

    // -------------------------------------------------------------- payload

    Map<String, Object> buildParams(Model model, Context context, StreamOptions options) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("modelId", model.id());
        params.put("messages", convertMessages(context, model, resolveCacheRetention(options)));

        List<Map<String, Object>> system = buildSystemPrompt(context.systemPrompt(), model,
                resolveCacheRetention(options));
        if (system != null) {
            params.put("system", system);
        }

        Map<String, Object> inferenceConfig = new LinkedHashMap<>();
        if (options.maxTokens() != null) {
            inferenceConfig.put("maxTokens", options.maxTokens());
        }
        if (options.temperature() != null) {
            inferenceConfig.put("temperature", options.temperature());
        }
        if (!inferenceConfig.isEmpty()) {
            params.put("inferenceConfig", inferenceConfig);
        }

        Map<String, Object> toolConfig = convertToolConfig(context.tools(), options.toolChoice());
        if (toolConfig != null) {
            params.put("toolConfig", toolConfig);
        }
        return params;
    }

    private static List<Map<String, Object>> buildSystemPrompt(String systemPrompt, Model model,
            StreamOptions.CacheRetention cacheRetention) {
        if (systemPrompt == null || systemPrompt.isBlank()) {
            return null;
        }
        List<Map<String, Object>> blocks = new ArrayList<>();
        blocks.add(Map.of("text", Unicode.sanitizeSurrogates(systemPrompt)));
        if (cacheRetention != StreamOptions.CacheRetention.NONE && supportsPromptCaching(model)) {
            Map<String, Object> cachePoint = new LinkedHashMap<>();
            cachePoint.put("type", "default");
            if (cacheRetention == StreamOptions.CacheRetention.LONG) {
                cachePoint.put("ttl", "1h");
            }
            blocks.add(Map.of("cachePoint", cachePoint));
        }
        return blocks;
    }

    private static StreamOptions.CacheRetention resolveCacheRetention(StreamOptions options) {
        if (options != null && options.cacheRetention() != null) {
            return options.cacheRetention();
        }
        return "long".equals(System.getenv("PI_CACHE_RETENTION"))
                ? StreamOptions.CacheRetention.LONG
                : StreamOptions.CacheRetention.SHORT;
    }

    private static List<Map<String, Object>> convertMessages(Context context, Model model,
            StreamOptions.CacheRetention cacheRetention) {
        List<Map<String, Object>> result = new ArrayList<>();
        List<Message> messages = context.messages();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message instanceof UserMessage user) {
                List<Map<String, Object>> content = new ArrayList<>();
                for (ContentPart part : user.content) {
                    if (part instanceof TextContent text) {
                        Map<String, Object> block = createNonBlankTextBlock(text.text());
                        if (block != null) {
                            content.add(block);
                        }
                    } else if (part instanceof ImageContent image) {
                        content.add(createImageBlock(image.mimeType(), image.data()));
                    }
                }
                if (content.isEmpty()) {
                    content.add(Map.of("text", EMPTY_TEXT_PLACEHOLDER));
                }
                result.add(Map.of("role", "user", "content", content));
            } else if (message instanceof AssistantMessage assistant) {
                if (assistant.content.isEmpty()) {
                    continue;
                }
                List<Map<String, Object>> contentBlocks = new ArrayList<>();
                for (ContentPart block : assistant.content) {
                    if (block instanceof TextContent text) {
                        Map<String, Object> converted = createNonBlankTextBlock(text.text());
                        if (converted != null) {
                            contentBlocks.add(converted);
                        }
                    } else if (block instanceof ToolCall toolCall) {
                        Map<String, Object> toolUse = new LinkedHashMap<>();
                        toolUse.put("toolUseId", toolCall.id);
                        toolUse.put("name", toolCall.name);
                        toolUse.put("input", sanitizeDocument(toolCall.arguments == null
                                ? Map.of() : toolCall.arguments));
                        contentBlocks.add(Map.of("toolUse", toolUse));
                    } else if (block instanceof ThinkingContent thinking) {
                        String text = Unicode.sanitizeSurrogates(thinking.thinking());
                        if (thinking.redacted()) {
                            // Encrypted reasoning replay is not wired in the non-stream port.
                            continue;
                        }
                        if (text.isBlank()) {
                            continue;
                        }
                        String signature = thinking.signature();
                        if (supportsThinkingSignature(model) && signature != null && !signature.isBlank()) {
                            contentBlocks.add(Map.of("reasoningContent", Map.of("reasoningText",
                                    Map.of("text", text, "signature", signature))));
                        } else if (supportsThinkingSignature(model)) {
                            contentBlocks.add(Map.of("text", text));
                        } else {
                            contentBlocks.add(Map.of("reasoningContent", Map.of("reasoningText",
                                    Map.of("text", text))));
                        }
                    }
                }
                if (!contentBlocks.isEmpty()) {
                    result.add(Map.of("role", "assistant", "content", contentBlocks));
                }
            } else if (message instanceof ToolResultMessage toolResult) {
                List<Map<String, Object>> toolResults = new ArrayList<>();
                toolResults.add(convertToolResult(toolResult));
                int j = i + 1;
                while (j < messages.size() && messages.get(j) instanceof ToolResultMessage next) {
                    toolResults.add(convertToolResult(next));
                    j++;
                }
                i = j - 1;
                result.add(Map.of("role", "user", "content", toolResults));
            }
        }

        if (cacheRetention != StreamOptions.CacheRetention.NONE && supportsPromptCaching(model)
                && !result.isEmpty()) {
            Map<String, Object> lastMessage = result.get(result.size() - 1);
            if ("user".equals(lastMessage.get("role"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> content = (List<Map<String, Object>>) lastMessage.get("content");
                Map<String, Object> cachePoint = new LinkedHashMap<>();
                cachePoint.put("type", "default");
                if (cacheRetention == StreamOptions.CacheRetention.LONG) {
                    cachePoint.put("ttl", "1h");
                }
                content.add(Map.of("cachePoint", cachePoint));
            }
        }
        return result;
    }

    private static Map<String, Object> convertToolResult(ToolResultMessage toolResult) {
        List<Map<String, Object>> content = new ArrayList<>();
        for (ContentPart part : toolResult.content) {
            if (part instanceof TextContent text) {
                Map<String, Object> block = createNonBlankTextBlock(text.text());
                if (block != null) {
                    content.add(block);
                }
            } else if (part instanceof ImageContent image) {
                content.add(createImageBlock(image.mimeType(), image.data()));
            }
        }
        if (content.isEmpty()) {
            content.add(Map.of("text", EMPTY_TEXT_PLACEHOLDER));
        }

        Map<String, Object> toolResultBlock = new LinkedHashMap<>();
        toolResultBlock.put("toolUseId", toolResult.toolCallId);
        toolResultBlock.put("content", content);
        toolResultBlock.put("status", toolResult.isError ? "error" : "success");
        return Map.of("toolResult", toolResultBlock);
    }

    private static Map<String, Object> convertToolConfig(List<Tool> tools,
            StreamOptions.ToolChoice toolChoice) {
        if (tools == null || tools.isEmpty() || toolChoice == StreamOptions.ToolChoice.NONE) {
            return null;
        }

        List<Map<String, Object>> bedrockTools = new ArrayList<>();
        for (Tool tool : tools) {
            Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, false);
            Map<String, Object> toolSpec = new LinkedHashMap<>();
            toolSpec.put("name", tool.name());
            toolSpec.put("description", tool.description() == null ? "" : tool.description());
            toolSpec.put("inputSchema", Map.of("json", sanitizeDocument(
                    ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict))));
            if (Boolean.TRUE.equals(strict)) {
                toolSpec.put("strict", true);
            }
            bedrockTools.add(Map.of("toolSpec", toolSpec));
        }

        Map<String, Object> toolConfig = new LinkedHashMap<>();
        toolConfig.put("tools", bedrockTools);
        if (toolChoice == StreamOptions.ToolChoice.AUTO) {
            toolConfig.put("toolChoice", Map.of("auto", Map.of()));
        }
        return toolConfig;
    }

    private static Map<String, Object> createNonBlankTextBlock(String text) {
        String sanitized = Unicode.sanitizeSurrogates(text);
        return sanitized.trim().isEmpty() ? null : Map.of("text", sanitized);
    }

    private static Map<String, Object> createImageBlock(String mimeType, String data) {
        String format = switch (mimeType) {
            case "image/jpeg", "image/jpg" -> "jpeg";
            case "image/png" -> "png";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            default -> throw new IllegalArgumentException("Unknown image type: " + mimeType);
        };
        return Map.of("image", Map.of(
                "format", format,
                "source", Map.of("bytes", data)));
    }

    private static boolean supportsPromptCaching(Model model) {
        String id = model.id().toLowerCase();
        String name = model.name() == null ? "" : model.name().toLowerCase();
        return id.contains("claude") || name.contains("claude");
    }

    private static boolean supportsThinkingSignature(Model model) {
        String id = model.id().toLowerCase();
        String name = model.name() == null ? "" : model.name().toLowerCase();
        return id.contains("anthropic.claude") || id.contains("anthropic/claude")
                || name.contains("anthropic.claude") || name.contains("anthropic/claude") || name.contains("claude");
    }

    private static Object sanitizeDocument(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().toString().isEmpty()) {
                    result.put(entry.getKey().toString(), sanitizeDocument(entry.getValue()));
                }
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(sanitizeDocument(item));
            }
            return result;
        }
        return value;
    }

    private static Map<String, Object> objectMap(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isObject()) {
            return new LinkedHashMap<>();
        }
        return Json.toObjectMap(node);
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
}
