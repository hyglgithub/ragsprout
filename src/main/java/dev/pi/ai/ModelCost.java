package dev.pi.ai;

import java.util.List;

/**
 * Per-million-token pricing for a model.
 *
 * <p>Port of pi-ai ModelCost/ModelCostRates/ModelCostTier. Rates are USD per
 * million tokens. Optional tiers apply request-wide when total input usage
 * exceeds {@code inputTokensAbove}.</p>
 */
public record ModelCost(
        double input,
        double output,
        double cacheRead,
        double cacheWrite,
        List<Tier> tiers) {

    /** Request-wide pricing tier selected by total input usage. */
    public record Tier(double inputTokensAbove, double input, double output, double cacheRead, double cacheWrite) {
    }

    public static ModelCost of(double input, double output, double cacheRead, double cacheWrite) {
        return new ModelCost(input, output, cacheRead, cacheWrite, List.of());
    }

    public ModelCost {
        tiers = tiers == null ? List.of() : List.copyOf(tiers);
    }
}
