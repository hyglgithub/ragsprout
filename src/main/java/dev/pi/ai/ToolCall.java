package dev.pi.ai;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A tool invocation requested by the model.
 *
 * <p>Mutable: while streaming, providers append partial JSON which is parsed
 * into {@link #arguments} incrementally. {@code partialJson} is a scratch
 * buffer only and must never be persisted or replayed.</p>
 */
public final class ToolCall implements ContentPart {
    public String id;
    public String name;
    public Map<String, Object> arguments = new LinkedHashMap<>();
    /** Provider-specific opaque signature for reusing thought context. */
    public String thoughtSignature;
    /** OpenAI Responses namespace for namespaced tools. */
    public String namespace;
    /** Streaming scratch buffer; null once finalized. */
    public transient String partialJson;

    public ToolCall() {
    }

    public ToolCall(String id, String name, Map<String, Object> arguments) {
        this.id = id;
        this.name = name;
        this.arguments = arguments == null ? new LinkedHashMap<>() : new LinkedHashMap<>(arguments);
    }

    public ToolCall copy() {
        ToolCall copy = new ToolCall(id, name, arguments);
        copy.thoughtSignature = thoughtSignature;
        copy.namespace = namespace;
        return copy;
    }
}
