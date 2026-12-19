package dev.pi.ai.util;

import dev.pi.ai.Model;
import dev.pi.ai.ModelCost;
import dev.pi.ai.Usage;

/** Cost calculation (port of pi-ai models.ts calculateCost). */
public final class Costs {

    private Costs() {
    }

    public static void calculateCost(Model model, Usage usage) {
        long inputTokens = usage.input + usage.cacheRead + usage.cacheWrite;
        ModelCost rates = model.cost();
        double matchedThreshold = -1;
        for (ModelCost.Tier tier : model.cost().tiers()) {
            if (inputTokens > tier.inputTokensAbove() && tier.inputTokensAbove() > matchedThreshold) {
                rates = new ModelCost(tier.input(), tier.output(), tier.cacheRead(), tier.cacheWrite(), null);
                matchedThreshold = tier.inputTokensAbove();
            }
        }

        // Anthropic charges 2x base input for 1h cache writes.
        long longWrite = usage.cacheWrite1h == null ? 0 : usage.cacheWrite1h;
        long shortWrite = usage.cacheWrite - longWrite;
        usage.cost.input = rates.input() / 1_000_000 * usage.input;
        usage.cost.output = rates.output() / 1_000_000 * usage.output;
        usage.cost.cacheRead = rates.cacheRead() / 1_000_000 * usage.cacheRead;
        usage.cost.cacheWrite = (rates.cacheWrite() * shortWrite + rates.input() * 2 * longWrite) / 1_000_000;
        usage.cost.total = usage.cost.input + usage.cost.output + usage.cost.cacheRead + usage.cost.cacheWrite;
    }
}
