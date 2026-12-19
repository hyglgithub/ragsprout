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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Google Generative AI adapter (port of pi-ai api/google-generative-ai.ts core).
 *
 * <p>Uses the native Gemini REST endpoint
 * {@code POST {baseUrl}/models/{model}:streamGenerateContent?alt=sse} and
 * decodes each SSE {@code data:} payload as an incremental
 * {@code GenerateContentResponse}. Covers text, thought-tagged thinking,
 * function calls, usage metadata, and finish-reason mapping. Advanced strict
 * JSON-schema tools and grammar-constrained sampling are not yet wired.</p>
 */
public final class GoogleGenerativeAi {

    private static final Pattern GEMINI_MAJOR_VERSION = Pattern.compile("^gemini(?:-live)?-(\\d+)");
    private static final Pattern GEMINI_3_PRO = Pattern.compile("gemini-3(?:\\.\\d+)?-pro");
    private static final Pattern GEMINI_3_FLASH = Pattern.compile("gemini-3(?:\\.\\d+)?-flash");
    private static final Pattern GEMMA_4 = Pattern.compile("gemma-?4");
    private static final Pattern BASE64_SIGNATURE = Pattern.compile("^[A-Za-z0-9+/]+={0,2}$");

    private static final AtomicLong TOOL_CALL_COUNTER = new AtomicLong();

    private final SseHttp http;

    public GoogleGenerativeAi(SseHttp http) {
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

        // SimpleStreamOptions has no separate thinking struct; null reasoning means
        // "leave provider default disabled" in the TS streamSimple contract.
        StreamOptions effective = new StreamOptions()
                .apiKey(options.apiKey())
                .temperature(options.temperature())
                .signal(options.signal())
                .maxRetries(options.maxRetries())
                .timeoutMs(options.timeoutMs())
                .headers(options.headers())
                .toolChoice(options.toolChoice())
                .maxTokens(maxTokens)
                .reasoning(options.reasoning() == null
                        ? StreamOptions.ThinkingLevel.OFF
                        : options.reasoning());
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
            headers.put("x-goog-api-key", options.apiKey());
            headers.putAll(model.headers());
            if (options.headers() != null) {
                options.headers().forEach(headers::put);
            }

            String url = trimTrailingSlash(model.baseUrl()) + "/models/" + model.id()
                    + ":streamGenerateContent?alt=sse";
            response = http.post(url, headers, params, signal, options.timeoutMs(), options.maxRetries());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException(SseHttp.describeError(response));
            }

            stream.push(new AssistantMessageEvent.Start(output));
            processResponseEvents(response.events(signal), output, stream, model);

            if (signal != null && signal.isAborted()) {
                throw new IllegalStateException("Request was aborted");
            }
            if (output.stopReason == StopReason.PENDING) {
                throw new IllegalStateException("Google stream ended without a finish reason");
            }
            if (output.stopReason == StopReason.ERROR || output.stopReason == StopReason.ABORTED) {
                throw new IllegalStateException(output.rawStopReason != null
                        ? "Provider stopped with: " + output.rawStopReason
                        : "An unknown error occurred");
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

    static void processResponseEvents(Iterable<SseDecoder.SseEvent> events,
            AssistantMessage output, AssistantMessageEventStream stream, Model model) {
        CurrentBlock current = null;
        for (SseDecoder.SseEvent sse : events) {
            String data = sse.data();
            if (data == null || data.isBlank()) {
                continue;
            }
            JsonNode event = Json.parse(data);
            JsonNode candidate = event.path("candidates").path(0);
            if (!candidate.isMissingNode()) {
                JsonNode parts = candidate.path("content").path("parts");
                if (parts.isArray()) {
                    for (JsonNode part : parts) {
                        if (part.hasNonNull("text")) {
                            String text = part.path("text").asText();
                            boolean thinking = part.path("thought").asBoolean(false);
                            String kind = thinking ? "thinking" : "text";
                            if (current == null || !kind.equals(current.kind)) {
                                if (current != null) {
                                    closeCurrent(current, output, stream);
                                }
                                current = startBlock(kind, output, stream);
                            }
                            appendText(current, text, nullableText(part, "thoughtSignature"),
                                    output, stream);
                        }

                        JsonNode functionCall = part.path("functionCall");
                        if (functionCall.isObject()) {
                            if (current != null) {
                                closeCurrent(current, output, stream);
                                current = null;
                            }
                            addToolCall(functionCall, nullableText(part, "thoughtSignature"), output, stream);
                        }
                    }
                }

                String finishReason = candidate.path("finishReason").asText(null);
                if (finishReason != null && !finishReason.isBlank()) {
                    output.rawStopReason = finishReason;
                    output.stopReason = mapStopReasonString(finishReason);
                    if (hasToolCall(output) && output.stopReason == StopReason.STOP) {
                        output.stopReason = StopReason.TOOL_USE;
                    }
                }
            }

            JsonNode usage = event.path("usageMetadata");
            if (!usage.isMissingNode()) {
                output.usage.input = Math.max(0,
                        usage.path("promptTokenCount").asLong(0) - usage.path("cachedContentTokenCount").asLong(0));
                output.usage.output = usage.path("candidatesTokenCount").asLong(0)
                        + usage.path("thoughtsTokenCount").asLong(0);
                output.usage.cacheRead = usage.path("cachedContentTokenCount").asLong(0);
                output.usage.cacheWrite = 0;
                output.usage.reasoning = usage.path("thoughtsTokenCount").asLong(0);
                output.usage.totalTokens = usage.path("totalTokenCount").asLong(0);
                Costs.calculateCost(model, output.usage);
            }
        }
        if (current != null) {
            closeCurrent(current, output, stream);
        }
    }

    private static CurrentBlock startBlock(String kind, AssistantMessage output,
            AssistantMessageEventStream stream) {
        CurrentBlock block = new CurrentBlock(kind, output.content.size());
        if ("thinking".equals(kind)) {
            output.content.add(new ThinkingContent("", null, false));
            stream.push(new AssistantMessageEvent.ThinkingStart(block.index, output));
        } else {
            output.content.add(new TextContent(""));
            stream.push(new AssistantMessageEvent.TextStart(block.index, output));
        }
        return block;
    }

    private static void appendText(CurrentBlock current, String delta, String signature,
            AssistantMessage output, AssistantMessageEventStream stream) {
        current.text.append(delta);
        if (signature != null && !signature.isEmpty()) {
            current.signature = signature;
        }
        if ("thinking".equals(current.kind)) {
            output.content.set(current.index,
                    new ThinkingContent(current.text.toString(), current.signature, false));
            stream.push(new AssistantMessageEvent.ThinkingDelta(current.index, delta, output));
        } else {
            output.content.set(current.index, new TextContent(current.text.toString(), current.signature));
            stream.push(new AssistantMessageEvent.TextDelta(current.index, delta, output));
        }
    }

    private static void closeCurrent(CurrentBlock current, AssistantMessage output,
            AssistantMessageEventStream stream) {
        if ("thinking".equals(current.kind)) {
            output.content.set(current.index,
                    new ThinkingContent(current.text.toString(), current.signature, false));
            stream.push(new AssistantMessageEvent.ThinkingEnd(current.index, output));
        } else {
            output.content.set(current.index, new TextContent(current.text.toString(), current.signature));
            stream.push(new AssistantMessageEvent.TextEnd(current.index, current.text.toString(), output));
        }
    }

    private static void addToolCall(JsonNode functionCall, String partSignature,
            AssistantMessage output, AssistantMessageEventStream stream) {
        String name = functionCall.path("name").asText("");
        String providedId = functionCall.path("id").asText(null);
        boolean needsNewId = providedId == null || providedId.isEmpty() || hasToolCallId(output, providedId);
        String toolCallId = needsNewId
                ? (name.isEmpty() ? "tool" : name) + "_" + System.currentTimeMillis()
                        + "_" + TOOL_CALL_COUNTER.incrementAndGet()
                : providedId;

        Map<String, Object> arguments = objectMap(functionCall.path("args"));
        ToolCall toolCall = new ToolCall(toolCallId, name, arguments);
        if (partSignature != null && !partSignature.isEmpty()) {
            toolCall.thoughtSignature = partSignature;
        }
        output.content.add(toolCall);
        int index = output.content.size() - 1;
        stream.push(new AssistantMessageEvent.ToolCallStart(index, output));
        stream.push(new AssistantMessageEvent.ToolCallDelta(index, Json.write(arguments), output));
        stream.push(new AssistantMessageEvent.ToolCallEnd(index, toolCall, output));
    }

    private static boolean hasToolCall(AssistantMessage output) {
        return output.content.stream().anyMatch(part -> part instanceof ToolCall);
    }

    private static boolean hasToolCallId(AssistantMessage output, String id) {
        for (ContentPart part : output.content) {
            if (part instanceof ToolCall toolCall && id.equals(toolCall.id)) {
                return true;
            }
        }
        return false;
    }

    private static StopReason mapStopReasonString(String reason) {
        return switch (reason) {
            case "STOP" -> StopReason.STOP;
            case "MAX_TOKENS" -> StopReason.LENGTH;
            default -> StopReason.ERROR;
        };
    }

    // ------------------------------------------------------------- payloads

    Map<String, Object> buildParams(Model model, Context context, StreamOptions options) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("contents", convertMessages(model, context));

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        if (options.temperature() != null) {
            generationConfig.put("temperature", options.temperature());
        }
        if (options.maxTokens() != null) {
            generationConfig.put("maxOutputTokens", options.maxTokens());
        }
        if (context.systemPrompt() != null && !context.systemPrompt().isBlank()) {
            params.put("systemInstruction", Map.of("parts",
                    List.of(Map.of("text", Unicode.sanitizeSurrogates(context.systemPrompt())))));
        }

        List<Map<String, Object>> tools = convertTools(context.tools(), model);
        if (tools != null) {
            params.put("tools", tools);
        }

        String functionCallingMode = resolveGoogleFunctionCallingMode(context.tools(), options.toolChoice());
        if (functionCallingMode != null) {
            params.put("toolConfig", Map.of("functionCallingConfig", Map.of("mode", functionCallingMode)));
        }

        if (model.reasoning()) {
            applyThinking(model, generationConfig, options);
        }
        if (!generationConfig.isEmpty()) {
            params.put("generationConfig", generationConfig);
        }
        return params;
    }

    static List<Map<String, Object>> convertMessages(Model model, Context context) {
        List<Map<String, Object>> contents = new ArrayList<>();
        for (Message message : context.messages()) {
            if (message instanceof UserMessage user) {
                List<Map<String, Object>> parts = new ArrayList<>();
                boolean previousPlaceholder = false;
                for (ContentPart part : user.content) {
                    if (part instanceof TextContent text) {
                        parts.add(Map.of("text", Unicode.sanitizeSurrogates(text.text())));
                        previousPlaceholder = false;
                    } else if (part instanceof ImageContent image) {
                        if (model.input().contains("image")) {
                            parts.add(Map.of("inlineData", Map.of(
                                    "mimeType", image.mimeType(), "data", image.data())));
                            previousPlaceholder = false;
                        } else if (!previousPlaceholder) {
                            parts.add(Map.of("text", "(image omitted: model does not support images)"));
                            previousPlaceholder = true;
                        }
                    }
                }
                if (!parts.isEmpty()) {
                    contents.add(Map.of("role", "user", "parts", parts));
                }
            } else if (message instanceof AssistantMessage assistant) {
                boolean sameProviderAndModel = assistant.provider.equals(model.provider())
                        && assistant.model.equals(model.id());
                List<Map<String, Object>> parts = new ArrayList<>();
                for (ContentPart block : assistant.content) {
                    if (block instanceof TextContent text) {
                        String signature = resolveThoughtSignature(sameProviderAndModel, text.signature());
                        if ((text.text() == null || text.text().isBlank()) && signature == null) {
                            continue;
                        }
                        Map<String, Object> part = new LinkedHashMap<>();
                        part.put("text", Unicode.sanitizeSurrogates(text.text() == null ? "" : text.text()));
                        if (signature != null) {
                            part.put("thoughtSignature", signature);
                        }
                        parts.add(part);
                    } else if (block instanceof ThinkingContent thinking) {
                        if (sameProviderAndModel) {
                            String signature = resolveThoughtSignature(sameProviderAndModel, thinking.signature());
                            if ((thinking.thinking() == null || thinking.thinking().isBlank()) && signature == null) {
                                continue;
                            }
                            Map<String, Object> part = new LinkedHashMap<>();
                            part.put("thought", true);
                            part.put("text", Unicode.sanitizeSurrogates(
                                    thinking.thinking() == null ? "" : thinking.thinking()));
                            if (signature != null) {
                                part.put("thoughtSignature", signature);
                            }
                            parts.add(part);
                        } else {
                            if (thinking.thinking() == null || thinking.thinking().isBlank()) {
                                continue;
                            }
                            parts.add(Map.of("text", Unicode.sanitizeSurrogates(thinking.thinking())));
                        }
                    } else if (block instanceof ToolCall toolCall) {
                        String signature = resolveThoughtSignature(sameProviderAndModel, toolCall.thoughtSignature);
                        Map<String, Object> functionCall = new LinkedHashMap<>();
                        functionCall.put("name", toolCall.name);
                        functionCall.put("args", toolCall.arguments == null ? Map.of() : toolCall.arguments);
                        if (requiresToolCallId(model.id())) {
                            functionCall.put("id", toolCall.id);
                        }
                        Map<String, Object> part = new LinkedHashMap<>();
                        part.put("functionCall", functionCall);
                        if (signature != null) {
                            part.put("thoughtSignature", signature);
                        }
                        parts.add(part);
                    }
                }
                if (!parts.isEmpty()) {
                    contents.add(Map.of("role", "model", "parts", parts));
                }
            } else if (message instanceof ToolResultMessage toolResult) {
                String textResult = toolResult.text();
                boolean hasText = !textResult.isEmpty();
                List<Map<String, Object>> imageParts = new ArrayList<>();
                if (model.input().contains("image")) {
                    for (ContentPart part : toolResult.content) {
                        if (part instanceof ImageContent image) {
                            imageParts.add(Map.of("inlineData", Map.of(
                                    "mimeType", image.mimeType(), "data", image.data())));
                        }
                    }
                }
                boolean hasImages = !imageParts.isEmpty();
                boolean supportsMultimodal = supportsMultimodalFunctionResponse(model.id());
                String responseValue = hasText ? Unicode.sanitizeSurrogates(textResult)
                        : hasImages ? "(see attached image)" : "";

                Map<String, Object> response = toolResult.isError
                        ? Map.of("error", responseValue)
                        : Map.of("output", responseValue);
                Map<String, Object> functionResponsePart = new LinkedHashMap<>();
                Map<String, Object> functionResponse = new LinkedHashMap<>();
                functionResponse.put("name", toolResult.toolName);
                functionResponse.put("response", response);
                if (hasImages && supportsMultimodal) {
                    functionResponse.put("parts", imageParts);
                }
                if (requiresToolCallId(model.id())) {
                    functionResponse.put("id", toolResult.toolCallId);
                }
                functionResponsePart.put("functionResponse", functionResponse);

                boolean merged = false;
                if (!contents.isEmpty()) {
                    Map<String, Object> last = contents.get(contents.size() - 1);
                    if ("user".equals(last.get("role"))) {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> existingParts = (List<Map<String, Object>>) last.get("parts");
                        boolean hasFunctionResponse = existingParts.stream()
                                .anyMatch(part -> part.containsKey("functionResponse"));
                        if (hasFunctionResponse) {
                            existingParts.add(functionResponsePart);
                            merged = true;
                        }
                    }
                }
                if (!merged) {
                    List<Map<String, Object>> parts = new ArrayList<>();
                    parts.add(functionResponsePart);
                    contents.add(Map.of("role", "user", "parts", parts));
                }

                if (hasImages && !supportsMultimodal) {
                    List<Map<String, Object>> parts = new ArrayList<>();
                    parts.add(Map.of("text", "Tool result image:"));
                    parts.addAll(imageParts);
                    contents.add(Map.of("role", "user", "parts", parts));
                }
            }
        }
        return contents;
    }

    private static List<Map<String, Object>> convertTools(List<Tool> tools, Model model) {
        if (tools == null || tools.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> declarations = new ArrayList<>();
        boolean supportsStrictMode = supportsGoogleStrictToolSampling(model.id());
        for (Tool tool : tools) {
            Boolean strict = ConstrainedSamplingUtil.resolveJsonSchemaStrictSampling(tool, supportsStrictMode);
            Map<String, Object> schema = new LinkedHashMap<>(
                    ConstrainedSamplingUtil.getJsonSchemaToolParameters(tool, strict));
            schema.putIfAbsent("type", "object");
            declarations.add(Map.of(
                    "name", tool.name(),
                    "description", tool.description() == null ? "" : tool.description(),
                    "parametersJsonSchema", schema));
        }
        return List.of(Map.of("functionDeclarations", declarations));
    }

    private static boolean supportsGoogleStrictToolSampling(String modelId) {
        Integer major = geminiMajorVersion(modelId);
        return major != null && major >= 3;
    }

    private static String resolveGoogleFunctionCallingMode(List<Tool> tools, StreamOptions.ToolChoice toolChoice) {
        if (tools == null || tools.isEmpty() || toolChoice == null) {
            return null;
        }
        return switch (toolChoice) {
            case NONE -> "NONE";
            case AUTO -> "AUTO";
        };
    }

    private static void applyThinking(Model model, Map<String, Object> generationConfig, StreamOptions options) {
        StreamOptions.ThinkingLevel level = options.reasoning();
        if (level == null || level == StreamOptions.ThinkingLevel.OFF) {
            generationConfig.put("thinkingConfig", disabledThinkingConfig(model));
            return;
        }
        String resolved = resolveGoogleThinkingLevel(model, level);
        if (isGemini3ProModel(model) || isGemini3FlashModel(model) || isGemma4Model(model)) {
            generationConfig.put("thinkingConfig", Map.of(
                    "includeThoughts", true,
                    "thinkingLevel", thinkingLevel(resolved, model)));
        } else {
            generationConfig.put("thinkingConfig", Map.of(
                    "includeThoughts", true,
                    "thinkingBudget", googleBudget(model, resolved)));
        }
    }

    private static Map<String, Object> disabledThinkingConfig(Model model) {
        if (isGemini3ProModel(model)) {
            return Map.of("thinkingLevel", "LOW");
        }
        if (isGemini3FlashModel(model) || isGemma4Model(model)) {
            return Map.of("thinkingLevel", "MINIMAL");
        }
        return Map.of("thinkingBudget", 0);
    }

    private static String resolveGoogleThinkingLevel(Model model, StreamOptions.ThinkingLevel level) {
        String mapped = model.thinkingLevelMap().get(level.wireName());
        String resolved = mapped != null ? mapped.toLowerCase() : level.wireName();
        return switch (resolved) {
            case "minimal", "low", "medium", "high" -> resolved;
            case "xhigh", "max", "off" -> "high";
            default -> throw new IllegalArgumentException(
                    "Unsupported Google thinking level mapping for " + model.provider() + "/" + model.id()
                            + ": " + level + " -> " + mapped);
        };
    }

    private static String thinkingLevel(String resolved, Model model) {
        if (isGemini3ProModel(model)) {
            return switch (resolved) {
                case "minimal", "low" -> "LOW";
                default -> "HIGH";
            };
        }
        if (isGemma4Model(model)) {
            return switch (resolved) {
                case "minimal", "low" -> "MINIMAL";
                default -> "HIGH";
            };
        }
        return switch (resolved) {
            case "minimal" -> "MINIMAL";
            case "low" -> "LOW";
            case "medium" -> "MEDIUM";
            case "high" -> "HIGH";
            default -> throw new IllegalArgumentException("Unsupported Google thinking level: " + resolved);
        };
    }

    private static long googleBudget(Model model, String level) {
        if (model.id().contains("2.5-pro")) {
            return switch (level) {
                case "minimal" -> 128;
                case "low" -> 2048;
                case "medium" -> 8192;
                case "high" -> 32768;
                default -> -1;
            };
        }
        if (model.id().contains("2.5-flash-lite")) {
            return switch (level) {
                case "minimal" -> 512;
                case "low" -> 2048;
                case "medium" -> 8192;
                case "high" -> 24576;
                default -> -1;
            };
        }
        if (model.id().contains("2.5-flash")) {
            return switch (level) {
                case "minimal" -> 128;
                case "low" -> 2048;
                case "medium" -> 8192;
                case "high" -> 24576;
                default -> -1;
            };
        }
        return -1;
    }

    private static boolean isGemini3ProModel(Model model) {
        return GEMINI_3_PRO.matcher(model.id().toLowerCase()).find();
    }

    private static boolean isGemini3FlashModel(Model model) {
        String id = model.id().toLowerCase();
        return GEMINI_3_FLASH.matcher(id).find()
                || id.equals("gemini-flash-latest")
                || id.equals("gemini-flash-lite-latest");
    }

    private static boolean isGemma4Model(Model model) {
        return GEMMA_4.matcher(model.id().toLowerCase()).find();
    }

    private static boolean requiresToolCallId(String modelId) {
        String lower = modelId.toLowerCase();
        if (lower.startsWith("claude-") || lower.startsWith("gpt-oss-")) {
            return true;
        }
        Integer major = geminiMajorVersion(modelId);
        return major != null && major >= 3;
    }

    private static boolean supportsMultimodalFunctionResponse(String modelId) {
        Integer major = geminiMajorVersion(modelId);
        return major == null || major >= 3;
    }

    private static Integer geminiMajorVersion(String modelId) {
        Matcher matcher = GEMINI_MAJOR_VERSION.matcher(modelId.toLowerCase());
        if (!matcher.find()) {
            return null;
        }
        return Integer.parseInt(matcher.group(1));
    }

    private static String resolveThoughtSignature(boolean sameProviderAndModel, String signature) {
        return sameProviderAndModel && isValidThoughtSignature(signature) ? signature : null;
    }

    private static boolean isValidThoughtSignature(String signature) {
        if (signature == null || signature.isEmpty() || signature.length() % 4 != 0) {
            return false;
        }
        return BASE64_SIGNATURE.matcher(signature).matches();
    }

    private static Map<String, Object> objectMap(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isObject()) {
            return new LinkedHashMap<>();
        }
        return Json.toObjectMap(node);
    }

    private static String nullableText(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asText() : null;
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
        private String signature;

        private CurrentBlock(String kind, int index) {
            this.kind = kind;
            this.index = index;
        }
    }
}
