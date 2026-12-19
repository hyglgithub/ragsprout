package dev.pi.ai;

import java.util.Map;

/**
 * LLM-visible tool definition.
 *
 * <p>Port of pi-ai {@code Tool}. {@code parameters} is a JSON-Schema object
 * map (see {@link Schema}).</p>
 */
public record Tool(String name, String description, Map<String, Object> parameters, ConstrainedSampling constrainedSampling) {

    public Tool {
        parameters = Map.copyOf(parameters);
    }

    public Tool(String name, String description, Map<String, Object> parameters) {
        this(name, description, parameters, null);
    }
}
