package dev.pi.ai;

import java.util.List;
import java.util.Map;

/**
 * Unified model descriptor.
 *
 * <p>Port of pi-ai {@code Model}. {@code api} selects the wire protocol
 * adapter ("anthropic-messages" or "openai-completions" in this port);
 * {@code provider} is the account/billing identity.</p>
 */
public record Model(
        String id,
        String name,
        String api,
        String provider,
        String baseUrl,
        boolean reasoning,
        Map<String, String> thinkingLevelMap,
        List<String> input,
        ModelCost cost,
        long contextWindow,
        long maxTokens,
        Map<String, String> headers,
        ModelCompat compat) {

    public Model {
        thinkingLevelMap = thinkingLevelMap == null ? Map.of() : Map.copyOf(thinkingLevelMap);
        input = input == null ? List.of("text") : List.copyOf(input);
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        compat = compat == null ? ModelCompat.DEFAULT : compat;
    }

    public static Builder builder(String id, String name, String api, String provider, String baseUrl) {
        return new Builder(id, name, api, provider, baseUrl);
    }

    public static final class Builder {
        private final String id;
        private final String name;
        private final String api;
        private final String provider;
        private final String baseUrl;
        private boolean reasoning;
        private Map<String, String> thinkingLevelMap = Map.of();
        private List<String> input = List.of("text");
        private ModelCost cost = ModelCost.of(0, 0, 0, 0);
        private long contextWindow = 128_000;
        private long maxTokens = 8_192;
        private Map<String, String> headers = Map.of();
        private ModelCompat compat = ModelCompat.DEFAULT;

        private Builder(String id, String name, String api, String provider, String baseUrl) {
            this.id = id;
            this.name = name;
            this.api = api;
            this.provider = provider;
            this.baseUrl = baseUrl;
        }

        public Builder reasoning(boolean value) {
            this.reasoning = value;
            return this;
        }

        public Builder thinkingLevelMap(Map<String, String> value) {
            this.thinkingLevelMap = value;
            return this;
        }

        public Builder input(List<String> value) {
            this.input = value;
            return this;
        }

        public Builder cost(ModelCost value) {
            this.cost = value;
            return this;
        }

        public Builder contextWindow(long value) {
            this.contextWindow = value;
            return this;
        }

        public Builder maxTokens(long value) {
            this.maxTokens = value;
            return this;
        }

        public Builder headers(Map<String, String> value) {
            this.headers = value;
            return this;
        }

        public Builder compat(ModelCompat value) {
            this.compat = value;
            return this;
        }

        public Model build() {
            return new Model(id, name, api, provider, baseUrl, reasoning, thinkingLevelMap,
                    input, cost, contextWindow, maxTokens, headers, compat);
        }
    }
}
