package dev.pi.ai;

import java.util.Map;

/**
 * Provider-side constrained-sampling configuration for a tool.
 *
 * <p>Port of pi-ai {@code ConstrainedSamplingConfig}. {@link JsonSchema} maps
 * to strict JSON-schema tools, and {@link Grammar} carries OpenAI grammar
 * variants for grammar-constrained tools.</p>
 */
public interface ConstrainedSampling {

    record JsonSchema(String strict) implements ConstrainedSampling {
        public static final String PREFER = "prefer";
        public static final String REQUIRE = "require";

        public JsonSchema {
            if (!PREFER.equals(strict) && !REQUIRE.equals(strict)) {
                throw new IllegalArgumentException("Unsupported strict mode: " + strict);
            }
        }
    }

    record Grammar(Map<String, String> variants) implements ConstrainedSampling {
        public Grammar {
            variants = Map.copyOf(variants);
        }
    }
}
