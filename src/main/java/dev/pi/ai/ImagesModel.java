package dev.pi.ai;

import java.util.List;
import java.util.Map;

/** Image-generation model descriptor (port of pi-ai ImagesModel). */
public record ImagesModel(
        String id,
        String name,
        String api,
        String provider,
        String baseUrl,
        List<String> input,
        List<String> output,
        ModelCost cost,
        Map<String, String> headers) {

    public ImagesModel {
        input = input == null ? List.of("text") : List.copyOf(input);
        output = output == null ? List.of("image") : List.copyOf(output);
        cost = cost == null ? ModelCost.of(0, 0, 0, 0) : cost;
        headers = headers == null ? Map.of() : Map.copyOf(headers);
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
        private List<String> input = List.of("text");
        private List<String> output = List.of("image");
        private ModelCost cost = ModelCost.of(0, 0, 0, 0);
        private Map<String, String> headers = Map.of();

        private Builder(String id, String name, String api, String provider, String baseUrl) {
            this.id = id;
            this.name = name;
            this.api = api;
            this.provider = provider;
            this.baseUrl = baseUrl;
        }

        public Builder input(List<String> value) {
            this.input = value;
            return this;
        }

        public Builder output(List<String> value) {
            this.output = value;
            return this;
        }

        public Builder cost(ModelCost value) {
            this.cost = value;
            return this;
        }

        public Builder headers(Map<String, String> value) {
            this.headers = value;
            return this;
        }

        public ImagesModel build() {
            return new ImagesModel(id, name, api, provider, baseUrl, input, output, cost, headers);
        }
    }
}
