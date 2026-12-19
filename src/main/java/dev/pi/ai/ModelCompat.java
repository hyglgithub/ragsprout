package dev.pi.ai;

/**
 * Per-API compatibility overrides (port of pi-ai compat field subset).
 *
 * <p>Null fields use adapter defaults. {@code forceAdaptiveThinking} switches
 * the Anthropic adapter from budget-based thinking to
 * {@code thinking.type: "adaptive"} plus {@code output_config.effort}, which
 * modern Claude models require.</p>
 */
public record ModelCompat(
        Boolean forceAdaptiveThinking,
        Boolean supportsTemperature,
        Boolean supportsLongCacheRetention) {

    public static final ModelCompat DEFAULT = new ModelCompat(null, null, null);

    public static ModelCompat adaptive() {
        return new ModelCompat(true, null, null);
    }
}
