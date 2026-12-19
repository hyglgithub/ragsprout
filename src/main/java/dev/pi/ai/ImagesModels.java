package dev.pi.ai;

import dev.pi.ai.api.OpenRouterImages;
import dev.pi.ai.http.SseHttp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Image-generation model registry and dispatch (port of pi-ai ImagesModels subset). */
public final class ImagesModels {

    public static final String API_OPENROUTER_IMAGES = "openrouter-images";

    private static final Map<String, ImagesModel> CATALOG = buildCatalog();
    private static final Map<String, DynamicImagesModelProvider> DYNAMIC_PROVIDERS = new ConcurrentHashMap<>();
    private static final Map<String, List<ImagesModel>> DYNAMIC_MODELS = new ConcurrentHashMap<>();
    private static final SseHttp SSE_HTTP = new SseHttp();
    private static final OpenRouterImages OPENROUTER = new OpenRouterImages(SSE_HTTP);

    private ImagesModels() {
    }

    public static List<ImagesModel> all() {
        return new ArrayList<>(CATALOG.values());
    }

    public static Optional<ImagesModel> get(String provider, String id) {
        return Optional.ofNullable(CATALOG.get(provider + "/" + id));
    }

    /** Registers a refreshable image-model source for a provider. */
    public static void registerDynamicProvider(String provider, DynamicImagesModelProvider source) {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("provider must not be blank");
        }
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }
        DYNAMIC_PROVIDERS.put(provider, source);
    }

    /** Last-known dynamically refreshed image models for one provider. */
    public static List<ImagesModel> dynamicModels(String provider) {
        List<ImagesModel> models = DYNAMIC_MODELS.get(provider);
        return models == null ? List.of() : List.copyOf(models);
    }

    /** Last-known dynamically refreshed image models for all providers. */
    public static List<ImagesModel> dynamicModels() {
        List<ImagesModel> result = new ArrayList<>();
        for (List<ImagesModel> models : DYNAMIC_MODELS.values()) {
            result.addAll(models);
        }
        return List.copyOf(result);
    }

    /** Refreshes one dynamic image-model provider and updates the catalog. */
    public static List<ImagesModel> refreshModels(String provider) {
        DynamicImagesModelProvider source = DYNAMIC_PROVIDERS.get(provider);
        if (source == null) {
            throw new IllegalArgumentException("No dynamic provider registered: " + provider);
        }
        final List<ImagesModel> refreshed;
        try {
            refreshed = List.copyOf(source.refresh());
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new RuntimeException("Image model refresh failed for " + provider, error);
        }
        DYNAMIC_MODELS.put(provider, refreshed);
        refreshed.forEach(model -> CATALOG.put(model.provider() + "/" + model.id(), model));
        return refreshed;
    }

    /** Refreshes every dynamic image-model provider best-effort. */
    public static Map<String, List<ImagesModel>> refreshAllModels() {
        Map<String, List<ImagesModel>> results = new LinkedHashMap<>();
        for (String provider : DYNAMIC_PROVIDERS.keySet()) {
            try {
                results.put(provider, refreshModels(provider));
            } catch (RuntimeException error) {
                results.put(provider, List.of());
            }
        }
        return Map.copyOf(results);
    }

    public static AssistantImages generateImages(ImagesModel model, ImagesContext context, ImagesOptions options) {
        ImagesOptions effective = options == null ? new ImagesOptions() : options;
        if (effective.apiKey() == null && API_OPENROUTER_IMAGES.equals(model.api())) {
            effective.apiKey(System.getenv("OPENROUTER_API_KEY"));
        }
        ImagesApiRegistry.ImagesApiFunction custom =
                ImagesApiRegistry.getImagesApiProvider(model.api());
        if (custom != null) {
            return custom.generateImages(model, context, effective);
        }
        return switch (model.api()) {
            case API_OPENROUTER_IMAGES -> OPENROUTER.generateImages(model, context, effective);
            default -> {
                AssistantImages error = AssistantImages.pending(model.api(), model.provider(), model.id());
                error.stopReason = StopReason.ERROR;
                error.errorMessage = "Unsupported image API: " + model.api();
                yield error;
            }
        };
    }

    private static Map<String, ImagesModel> buildCatalog() {
        Map<String, ImagesModel> models = new LinkedHashMap<>();
        String url = "https://openrouter.ai/api/v1";
        register(models, ImagesModel.builder("black-forest-labs/flux.2-flex", "Black Forest Labs: FLUX.2 Flex",
                        API_OPENROUTER_IMAGES, "openrouter", url)
                .input(List.of("text", "image")).output(List.of("image")).build());
        register(models, ImagesModel.builder("google/gemini-3-pro-image-preview", "Google: Nano Banana Pro",
                        API_OPENROUTER_IMAGES, "openrouter", url)
                .input(List.of("image", "text")).output(List.of("image", "text"))
                .cost(ModelCost.of(2, 12, 0.2, 0.375)).build());
        register(models, ImagesModel.builder("bytedance-seed/seedream-5-0-pro", "ByteDance Seed: Seedream 5.0 Pro",
                        API_OPENROUTER_IMAGES, "openrouter", url)
                .input(List.of("text", "image")).output(List.of("image")).build());
        return models;
    }

    private static void register(Map<String, ImagesModel> models, ImagesModel model) {
        models.put(model.provider() + "/" + model.id(), model);
    }
}
