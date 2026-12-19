package dev.pi.ai;

import java.util.List;

/**
 * Refreshable image-model-catalog source (port of the dynamic image provider
 * contract in pi-ai images-models.ts).
 */
@FunctionalInterface
public interface DynamicImagesModelProvider {

    List<ImagesModel> refresh() throws Exception;
}
