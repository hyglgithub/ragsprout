package dev.pi.ai;

import dev.pi.ai.api.AzureOpenAiResponses;
import dev.pi.ai.api.AnthropicMessages;
import dev.pi.ai.api.BedrockConverse;
import dev.pi.ai.api.GoogleGenerativeAi;
import dev.pi.ai.api.GoogleVertex;
import dev.pi.ai.api.MistralConversations;
import dev.pi.ai.api.OpenAiCompletions;
import dev.pi.ai.api.OpenAiResponses;
import dev.pi.ai.api.PiMessages;
import dev.pi.ai.http.SseHttp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Model registry and stream dispatch (port of pi-ai models.ts core).
 *
 * <p>Ships a small curated catalog of Anthropic and OpenAI models. Unlike the
 * TS original (whose full generated catalog lives outside the repo and is
 * hydrated separately), custom models can be registered or built from
 * environment configuration at any time.</p>
 */
public final class Models {

    public static final String API_ANTHROPIC = "anthropic-messages";
    public static final String API_OPENAI = "openai-completions";
    public static final String API_OPENAI_RESPONSES = "openai-responses";
    public static final String API_GOOGLE_GENERATIVE_AI = "google-generative-ai";
    public static final String API_GOOGLE_VERTEX = "google-vertex";
    public static final String API_MISTRAL_CONVERSATIONS = "mistral-conversations";
    public static final String API_BEDROCK_CONVERSE = "bedrock-converse-stream";
    public static final String API_AZURE_OPENAI_RESPONSES = "azure-openai-responses";
    public static final String API_PI_MESSAGES = "pi-messages";

    private static final Map<String, Model> CATALOG = buildCatalog();
    private static final Map<String, DeferredApi> DEFERRED_APIS = new ConcurrentHashMap<>();
    private static final Map<String, DynamicModelProvider> DYNAMIC_PROVIDERS = new ConcurrentHashMap<>();
    private static final Map<String, List<Model>> DYNAMIC_MODELS = new ConcurrentHashMap<>();
    private static final Map<String, CustomStreamFn> CUSTOM_STREAMS = new ConcurrentHashMap<>();
    private static final SseHttp SSE_HTTP = new SseHttp();
    private static final AnthropicMessages ANTHROPIC = new AnthropicMessages(SSE_HTTP);
    private static final OpenAiCompletions OPENAI = new OpenAiCompletions(SSE_HTTP);
    private static final OpenAiResponses RESPONSES = new OpenAiResponses(SSE_HTTP);
    private static final GoogleGenerativeAi GOOGLE = new GoogleGenerativeAi(SSE_HTTP);
    private static final GoogleVertex GOOGLE_VERTEX = new GoogleVertex(SSE_HTTP);
    private static final MistralConversations MISTRAL = new MistralConversations(SSE_HTTP);
    private static final BedrockConverse BEDROCK = new BedrockConverse(SSE_HTTP);
    private static final AzureOpenAiResponses AZURE = new AzureOpenAiResponses(RESPONSES);
    private static final PiMessages PIMESSAGES = new PiMessages(SSE_HTTP);

    private Models() {
    }

    public static List<Model> all() {
        return new ArrayList<>(CATALOG.values());
    }

    public static Optional<Model> get(String provider, String id) {
        return Optional.ofNullable(CATALOG.get(key(provider, id)));
    }

    /** Registers (or replaces) a model in the process-local catalog. */
    public static void register(Model model) {
        CATALOG.put(key(model.provider(), model.id()), model);
    }

    /** Registers (or replaces) a custom stream implementation for an API key. */
    public static void registerCustomStream(String api, CustomStreamFn stream) {
        if (api == null || api.isBlank()) {
            throw new IllegalArgumentException("api must not be blank");
        }
        if (stream == null) {
            throw new IllegalArgumentException("stream must not be null");
        }
        CUSTOM_STREAMS.put(api, stream);
    }

    /** Removes a custom stream implementation previously registered for an API. */
    public static void unregisterCustomStream(String api) {
        if (api != null) {
            CUSTOM_STREAMS.remove(api);
        }
    }

    /**
     * Removes all process-local catalog models, dynamic refresh state, and
     * custom streams associated with a provider. Built-in catalog entries are
     * not removed because they are restored from the immutable base catalog on
     * the next process start; runtime removal only applies to this JVM.
     */
    public static void unregisterProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return;
        }
        DYNAMIC_PROVIDERS.remove(provider);
        DYNAMIC_MODELS.remove(provider);
        CATALOG.values().removeIf(model -> provider.equals(model.provider()));
        CUSTOM_STREAMS.remove(provider);
    }

    /**
     * Registers a refreshable model source for a provider. The last-known
     * models are exposed through {@link #dynamicModels(String)} until the
     * first successful {@link #refreshModels(String)} call.
     */
    public static void registerDynamicProvider(String provider, DynamicModelProvider source) {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("provider must not be blank");
        }
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }
        DYNAMIC_PROVIDERS.put(provider, source);
    }

    /** Last-known dynamically refreshed models for one provider. */
    public static List<Model> dynamicModels(String provider) {
        List<Model> models = DYNAMIC_MODELS.get(provider);
        return models == null ? List.of() : List.copyOf(models);
    }

    /** Last-known dynamically refreshed models for every registered provider. */
    public static List<Model> dynamicModels() {
        List<Model> result = new ArrayList<>();
        for (List<Model> models : DYNAMIC_MODELS.values()) {
            result.addAll(models);
        }
        return List.copyOf(result);
    }

    /**
     * Refreshes one dynamic provider and updates both the dynamic snapshot and
     * the process-local catalog. Failures leave the last-known list untouched
     * and are rethrown so callers can retry later, mirroring
     * {@code ImagesModels.refresh(provider)} in pi-ai.
     */
    public static List<Model> refreshModels(String provider) {
        DynamicModelProvider source = DYNAMIC_PROVIDERS.get(provider);
        if (source == null) {
            throw new IllegalArgumentException("No dynamic provider registered: " + provider);
        }
        final List<Model> refreshed;
        try {
            refreshed = List.copyOf(source.refresh());
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new RuntimeException("Model refresh failed for " + provider, error);
        }
        DYNAMIC_MODELS.put(provider, refreshed);
        refreshed.forEach(Models::register);
        return refreshed;
    }

    /**
     * Refreshes every dynamic provider best-effort. Failures are captured in
     * the returned map and never thrown, matching the all-provider refresh
     * behavior in pi-ai.
     */
    public static Map<String, List<Model>> refreshAllModels() {
        Map<String, List<Model>> results = new LinkedHashMap<>();
        for (String provider : DYNAMIC_PROVIDERS.keySet()) {
            try {
                results.put(provider, refreshModels(provider));
            } catch (RuntimeException error) {
                results.put(provider, List.of());
            }
        }
        return Map.copyOf(results);
    }

    /**
     * Resolves the default API key for a provider from the environment.
     * Priority: {@code {PROVIDER}_API_KEY}, the well-known provider variables
     * (ANTHROPIC_API_KEY, OPENAI_API_KEY), then the pi-wide {@code PI_API_KEY}
     * (used for custom OpenAI-compatible endpoints).
     */
    public static String envApiKey(String provider) {
        String prefix = provider.toUpperCase().replace('-', '_');
        String specific = System.getenv(prefix + "_API_KEY");
        if (specific != null) {
            return specific;
        }
        return switch (provider) {
            case "anthropic" -> System.getenv("ANTHROPIC_API_KEY");
            case "openai" -> System.getenv("OPENAI_API_KEY");
            case "google" -> System.getenv("GEMINI_API_KEY");
            case "google-vertex" -> System.getenv("GOOGLE_VERTEX_API_KEY");
            case "mistral" -> System.getenv("MISTRAL_API_KEY");
            case "amazon-bedrock" -> System.getenv("AWS_BEARER_TOKEN_BEDROCK");
            case "azure", "azure-openai" -> System.getenv("AZURE_OPENAI_API_KEY");
            default -> null;
        };
    }

    /** Same as {@link #envApiKey(String)} with the pi-wide key as fallback. */
    public static String resolveApiKey(String provider) {
        String key = envApiKey(provider);
        if (key != null) {
            return key;
        }
        return System.getenv("PI_API_KEY");
    }

    /** Registers (or replaces) the deferred-response implementation for an API. */
    public static void registerDeferredApi(String api, DeferredApi implementation) {
        DEFERRED_APIS.put(api, implementation);
    }

    /** Resumes a deferred response through the registered API implementation. */
    public static AssistantMessageEventStream fetchDeferred(Model model, DeferredHandle handle,
            DeferredFetchOptions options) {
        DeferredApi api = DEFERRED_APIS.get(model.api());
        if (api == null) {
            return unsupportedDeferredStream(model);
        }
        return api.fetchDeferred(model, handle, options);
    }

    /** Best-effort cancellation through the registered API implementation. */
    public static CompletableFuture<Void> cancelDeferred(Model model, DeferredHandle handle,
            DeferredCancelOptions options) {
        DeferredApi api = DEFERRED_APIS.get(model.api());
        if (api == null) {
            return CompletableFuture.failedFuture(
                    new UnsupportedOperationException("API cannot cancel deferred responses"));
        }
        return api.cancelDeferred(model, handle, options);
    }

    private static AssistantMessageEventStream unsupportedDeferredStream(Model model) {
        AssistantMessageEventStream stream = new AssistantMessageEventStream();
        AssistantMessage error = AssistantMessage.pending(model.api(), model.provider(), model.id());
        error.stopReason = StopReason.ERROR;
        error.errorMessage = "API does not support deferred responses";
        stream.push(new AssistantMessageEvent.ErrorEvent(StopReason.ERROR, error));
        return stream;
    }

    /** Dispatches to the adapter selected by {@link Model#api()}. */
    public static AssistantMessageEventStream streamSimple(Model model, Context context, StreamOptions options) {
        StreamOptions effective = options == null ? new StreamOptions() : options;
        if (effective.apiKey() == null) {
            effective.apiKey(envApiKey(model.provider()));
        }
        CustomStreamFn custom = CUSTOM_STREAMS.get(model.api());
        if (custom != null) {
            return custom.stream(model, context, effective);
        }
        return switch (model.api()) {
            case API_ANTHROPIC -> ANTHROPIC.streamSimple(model, context, effective);
            case API_OPENAI -> OPENAI.streamSimple(model, context, effective);
            case API_OPENAI_RESPONSES -> RESPONSES.streamSimple(model, context, effective);
            case API_GOOGLE_GENERATIVE_AI -> GOOGLE.streamSimple(model, context, effective);
            case API_GOOGLE_VERTEX -> GOOGLE_VERTEX.streamSimple(model, context, effective);
            case API_MISTRAL_CONVERSATIONS -> MISTRAL.streamSimple(model, context, effective);
            case API_BEDROCK_CONVERSE -> BEDROCK.streamSimple(model, context, effective);
            case API_AZURE_OPENAI_RESPONSES -> AZURE.streamSimple(model, context, effective);
            case API_PI_MESSAGES -> PIMESSAGES.streamSimple(model, context, effective);
            default -> throw new IllegalArgumentException("Unsupported API: " + model.api());
        };
    }

    private static String key(String provider, String id) {
        return provider + "/" + id;
    }

    private static Map<String, Model> buildCatalog() {
        Map<String, Model> models = new LinkedHashMap<>();
        String anthropicUrl = "https://api.anthropic.com";
        register(models, Model.builder("claude-opus-4-5", "Claude Opus 4.5", API_ANTHROPIC, "anthropic", anthropicUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(5, 25, 0.5, 6.25))
                .contextWindow(200_000).maxTokens(32_000)
                .compat(ModelCompat.adaptive()).build());
        register(models, Model.builder("claude-sonnet-4-5", "Claude Sonnet 4.5", API_ANTHROPIC, "anthropic", anthropicUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(3, 15, 0.3, 3.75))
                .contextWindow(200_000).maxTokens(64_000)
                .compat(ModelCompat.adaptive()).build());
        register(models, Model.builder("claude-haiku-4-5", "Claude Haiku 4.5", API_ANTHROPIC, "anthropic", anthropicUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1, 5, 0.1, 1.25))
                .contextWindow(200_000).maxTokens(32_000)
                .compat(ModelCompat.adaptive()).build());
        register(models, Model.builder("claude-opus-4-1", "Claude Opus 4.1", API_ANTHROPIC, "anthropic", anthropicUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(15, 75, 1.5, 18.75))
                .contextWindow(200_000).maxTokens(32_000).build());
        register(models, Model.builder("claude-3-5-haiku-latest", "Claude 3.5 Haiku", API_ANTHROPIC, "anthropic", anthropicUrl)
                .input(List.of("text", "image"))
                .cost(ModelCost.of(0.8, 4, 0.08, 1))
                .contextWindow(200_000).maxTokens(32_000).build());

        String openaiUrl = "https://api.openai.com/v1";
        register(models, Model.builder("gpt-5.1", "GPT-5.1", API_OPENAI_RESPONSES, "openai", openaiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1.25, 10, 0, 0))
                .contextWindow(400_000).maxTokens(128_000).build());
        register(models, Model.builder("gpt-5.1-mini", "GPT-5.1 Mini", API_OPENAI_RESPONSES, "openai", openaiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.25, 2, 0, 0))
                .contextWindow(400_000).maxTokens(128_000).build());
        register(models, Model.builder("gpt-5.1-codex", "GPT-5.1 Codex", API_OPENAI_RESPONSES, "openai", openaiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1.25, 10, 0, 0))
                .contextWindow(400_000).maxTokens(128_000).build());
        register(models, Model.builder("gpt-4o", "GPT-4o", API_OPENAI, "openai", openaiUrl)
                .input(List.of("text", "image"))
                .cost(ModelCost.of(2.5, 10, 1.25, 0))
                .contextWindow(128_000).maxTokens(16_384).build());
        register(models, Model.builder("gpt-4o-mini", "GPT-4o Mini", API_OPENAI, "openai", openaiUrl)
                .input(List.of("text", "image"))
                .cost(ModelCost.of(0.15, 0.6, 0.075, 0))
                .contextWindow(128_000).maxTokens(16_384).build());

        // DeepSeek (OpenAI-compatible endpoint; effort levels accepted as-is).
        String deepseekUrl = "https://api.deepseek.com";
        Map<String, String> deepseekThinking = Map.of("low", "low", "high", "high", "max", "max");
        register(models, Model.builder("deepseek-v4-flash", "DeepSeek V4 Flash", API_OPENAI, "deepseek", deepseekUrl)
                .reasoning(true).input(List.of("text"))
                .cost(ModelCost.of(0.14, 0.28, 0.0028, 0))
                .contextWindow(1_000_000).maxTokens(384_000)
                .thinkingLevelMap(deepseekThinking).build());
        register(models, Model.builder("deepseek-v4-flash-vision-exp",
                        "DeepSeek V4 Flash Vision Exp", API_OPENAI, "deepseek", deepseekUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.14, 0.28, 0.0028, 0))
                .contextWindow(1_000_000).maxTokens(384_000)
                .thinkingLevelMap(deepseekThinking).build());
        register(models, Model.builder("deepseek-v4-pro", "DeepSeek V4 Pro", API_OPENAI, "deepseek", deepseekUrl)
                .reasoning(true).input(List.of("text"))
                .cost(ModelCost.of(0.435, 0.87, 0.003625, 0))
                .contextWindow(1_000_000).maxTokens(384_000)
                .thinkingLevelMap(Map.of("high", "high", "max", "max")).build());

        String googleUrl = "https://generativelanguage.googleapis.com/v1beta";
        register(models, Model.builder("gemini-3-pro-preview", "Gemini 3 Pro", API_GOOGLE_GENERATIVE_AI, "google", googleUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(2, 12, 0, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-3-flash-preview", "Gemini 3 Flash", API_GOOGLE_GENERATIVE_AI, "google", googleUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.5, 3, 0, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-2.5-pro", "Gemini 2.5 Pro", API_GOOGLE_GENERATIVE_AI, "google", googleUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1.25, 10, 0.3125, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-2.5-flash", "Gemini 2.5 Flash", API_GOOGLE_GENERATIVE_AI, "google", googleUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.3, 2.5, 0.075, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-2.5-flash-lite", "Gemini 2.5 Flash Lite", API_GOOGLE_GENERATIVE_AI, "google", googleUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.1, 0.4, 0.025, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());

        String vertexUrl = "https://{location}-aiplatform.googleapis.com/v1/projects/{project}/locations/{location}/publishers/google/models";
        register(models, Model.builder("gemini-3-pro-preview", "Gemini 3 Pro Vertex", API_GOOGLE_VERTEX, "google-vertex", vertexUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(2, 12, 0, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-2.5-pro", "Gemini 2.5 Pro Vertex", API_GOOGLE_VERTEX, "google-vertex", vertexUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1.25, 10, 0.3125, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());
        register(models, Model.builder("gemini-2.5-flash", "Gemini 2.5 Flash Vertex", API_GOOGLE_VERTEX, "google-vertex", vertexUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.3, 2.5, 0.075, 0))
                .contextWindow(1_000_000).maxTokens(65_536).build());

        String mistralUrl = "https://api.mistral.ai";
        register(models, Model.builder("mistral-large-latest", "Mistral Large", API_MISTRAL_CONVERSATIONS, "mistral", mistralUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(2, 6, 0, 0))
                .contextWindow(128_000).maxTokens(32_768).build());
        register(models, Model.builder("mistral-small-latest", "Mistral Small", API_MISTRAL_CONVERSATIONS, "mistral", mistralUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.1, 0.3, 0, 0))
                .contextWindow(128_000).maxTokens(32_768).build());
        register(models, Model.builder("mistral-medium-3.5", "Mistral Medium 3.5", API_MISTRAL_CONVERSATIONS, "mistral", mistralUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.3, 1, 0, 0))
                .contextWindow(128_000).maxTokens(32_768).build());

        String bedrockUrl = "https://bedrock-runtime.us-east-1.amazonaws.com";
        register(models, Model.builder("global.anthropic.claude-sonnet-4-5-20250929-v1:0",
                        "Claude Sonnet 4.5 Bedrock", API_BEDROCK_CONVERSE, "amazon-bedrock", bedrockUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(3, 15, 0.3, 0))
                .contextWindow(200_000).maxTokens(64_000).build());

        // OpenAI-compatible providers (curated catalog entries; all route through
        // the OpenAI chat-completions adapter with provider-specific endpoints).
        String openrouterUrl = "https://openrouter.ai/api/v1";
        register(models, Model.builder("anthropic/claude-sonnet-4-5", "Claude Sonnet 4.5 (OpenRouter)", API_OPENAI, "openrouter", openrouterUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(3, 15, 0.3, 0))
                .contextWindow(200_000).maxTokens(64_000).build());
        register(models, Model.builder("openai/gpt-5.1", "GPT-5.1 (OpenRouter)", API_OPENAI, "openrouter", openrouterUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(1.25, 10, 0, 0))
                .contextWindow(400_000).maxTokens(128_000).build());

        String groqUrl = "https://api.groq.com/openai/v1";
        register(models, Model.builder("llama-3.3-70b-versatile", "Llama 3.3 70B", API_OPENAI, "groq", groqUrl)
                .input(List.of("text")).cost(ModelCost.of(0.59, 0.79, 0, 0))
                .contextWindow(128_000).maxTokens(32_768).build());
        register(models, Model.builder("mixtral-8x7b-32768", "Mixtral 8x7B", API_OPENAI, "groq", groqUrl)
                .input(List.of("text")).cost(ModelCost.of(0.24, 0.24, 0, 0))
                .contextWindow(32_000).maxTokens(32_768).build());

        String fireworksUrl = "https://api.fireworks.ai/inference/v1";
        register(models, Model.builder("accounts/fireworks/models/deepseek-v3", "DeepSeek V3 (Fireworks)", API_OPENAI, "fireworks", fireworksUrl)
                .reasoning(true).input(List.of("text")).cost(ModelCost.of(0.9, 0.9, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String togetherUrl = "https://api.together.xyz/v1";
        register(models, Model.builder("meta-llama/Llama-3.3-70B-Instruct-Turbo", "Llama 3.3 70B Turbo", API_OPENAI, "together", togetherUrl)
                .input(List.of("text")).cost(ModelCost.of(0.88, 0.88, 0, 0))
                .contextWindow(131_072).maxTokens(8_192).build());

        String xaiUrl = "https://api.x.ai/v1";
        register(models, Model.builder("grok-4", "Grok 4", API_OPENAI, "xai", xaiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(3, 15, 0, 0)).contextWindow(1_000_000).maxTokens(128_000).build());

        String kimiUrl = "https://api.moonshot.cn/v1";
        register(models, Model.builder("kimi-k2.5", "Kimi K2.5", API_OPENAI, "kimi", kimiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.5, 1, 0, 0)).contextWindow(256_000).maxTokens(64_000).build());

        String moonshotUrl = "https://api.moonshot.cn/v1";
        register(models, Model.builder("moonshot-v1-128k", "Moonshot V1 128K", API_OPENAI, "moonshot", moonshotUrl)
                .input(List.of("text")).cost(ModelCost.of(0.6, 0.6, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String qwenUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        register(models, Model.builder("qwen3-max", "Qwen 3 Max", API_OPENAI, "qwen", qwenUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.8, 3.2, 0, 0)).contextWindow(1_000_000).maxTokens(128_000).build());

        String miniMaxUrl = "https://api.minimax.chat/v1";
        register(models, Model.builder("MiniMax-M2", "MiniMax M2", API_OPENAI, "minimax", miniMaxUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.4, 2, 0, 0)).contextWindow(1_000_000).maxTokens(64_000).build());

        String zaiUrl = "https://api.z.ai/api/anthropic";
        register(models, Model.builder("glm-4.5", "GLM 4.5", API_OPENAI, "zai", zaiUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0.5, 2, 0, 0)).contextWindow(128_000).maxTokens(64_000).build());

        String cloudflareUrl = "https://api.cloudflare.com/client/v4/accounts/{account}/ai/v1";
        register(models, Model.builder("@cf/meta/llama-3.3-70b-instruct", "Llama 3.3 70B (Cloudflare)", API_OPENAI, "cloudflare", cloudflareUrl)
                .input(List.of("text")).cost(ModelCost.of(0, 0, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String cerebrasUrl = "https://api.cerebras.ai/v1";
        register(models, Model.builder("llama-3.3-70b", "Llama 3.3 70B (Cerebras)", API_OPENAI, "cerebras", cerebrasUrl)
                .input(List.of("text")).cost(ModelCost.of(0.85, 1.2, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String basetenUrl = "https://model-xxxx.api.baseten.co/v1";
        register(models, Model.builder("meta-llama/Llama-3.3-70B-Instruct", "Llama 3.3 70B (Baseten)", API_OPENAI, "baseten", basetenUrl)
                .input(List.of("text")).cost(ModelCost.of(0.88, 0.88, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String nvidiaUrl = "https://integrate.api.nvidia.com/v1";
        register(models, Model.builder("meta/llama-3.3-70b-instruct", "Llama 3.3 70B (NVIDIA)", API_OPENAI, "nvidia", nvidiaUrl)
                .input(List.of("text")).cost(ModelCost.of(0, 0, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String huggingfaceUrl = "https://router.huggingface.co/v1";
        register(models, Model.builder("meta-llama/Llama-3.3-70B-Instruct", "Llama 3.3 70B (HuggingFace)", API_OPENAI, "huggingface", huggingfaceUrl)
                .input(List.of("text")).cost(ModelCost.of(0, 0, 0, 0))
                .contextWindow(128_000).maxTokens(8_192).build());

        String githubCopilotUrl = "https://api.githubcopilot.com";
        register(models, Model.builder("gpt-5-codex", "GPT-5 Codex (Copilot)", API_OPENAI, "github-copilot", githubCopilotUrl)
                .reasoning(true).input(List.of("text", "image"))
                .cost(ModelCost.of(0, 0, 0, 0)).contextWindow(400_000).maxTokens(128_000).build());

        return models;
    }

    private static void register(Map<String, Model> models, Model model) {
        models.put(key(model.provider(), model.id()), model);
    }
}
