package dev.pi.ai;

import java.util.List;

/**
 * Refreshable model-catalog source (port of the dynamic provider contract in
 * pi-ai models-store.ts / images-models.ts).
 */
@FunctionalInterface
public interface DynamicModelProvider {

    List<Model> refresh() throws Exception;
}
