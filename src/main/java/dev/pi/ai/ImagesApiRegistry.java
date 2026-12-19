package dev.pi.ai;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry for image-generation API implementations (port of pi-ai
 * {@code images-api-registry.ts}).
 */
public final class ImagesApiRegistry {

    private static final Map<String, Entry> PROVIDERS = new ConcurrentHashMap<>();

    private ImagesApiRegistry() {
    }

    @FunctionalInterface
    public interface ImagesApiFunction {
        AssistantImages generateImages(ImagesModel model, ImagesContext context, ImagesOptions options);
    }

    public record ImagesApiProvider(String api, ImagesApiFunction generateImages, String sourceId) {
        public ImagesApiProvider {
            if (api == null || api.isBlank()) {
                throw new IllegalArgumentException("Images API id must not be blank");
            }
            if (generateImages == null) {
                throw new IllegalArgumentException("generateImages must not be null");
            }
        }
    }

    private record Entry(ImagesApiFunction generateImages, String sourceId) {
    }

    public static void registerImagesApiProvider(String api, ImagesApiFunction generateImages, String sourceId) {
        if (api == null || api.isBlank()) {
            throw new IllegalArgumentException("Images API id must not be blank");
        }
        if (generateImages == null) {
            throw new IllegalArgumentException("generateImages must not be null");
        }
        PROVIDERS.put(api, new Entry(generateImages, sourceId));
    }

    public static ImagesApiFunction getImagesApiProvider(String api) {
        Entry entry = PROVIDERS.get(api);
        return entry == null ? null : entry.generateImages();
    }

    public static String sourceId(String api) {
        Entry entry = PROVIDERS.get(api);
        return entry == null ? null : entry.sourceId();
    }
}
