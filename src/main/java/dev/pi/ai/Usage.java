package dev.pi.ai;

/**
 * Token usage and cost for one assistant message.
 *
 * <p>Port of pi-ai Usage. Mutable because provider adapters fill fields as
 * streaming events arrive; the message that carries it is also partial while
 * streaming.</p>
 */
public final class Usage {
    public long input;
    public long output;
    public long cacheRead;
    public long cacheWrite;
    /** Subset of {@link #cacheWrite} written with 1h retention; only Anthropic reports it. */
    public Long cacheWrite1h;
    /** Subset of {@link #output}; null when the provider has no reasoning breakdown. */
    public Long reasoning;
    public long totalTokens;
    public final Cost cost = new Cost();

    /** USD cost breakdown; mutated in place by cost calculation. */
    public static final class Cost {
        public double input;
        public double output;
        public double cacheRead;
        public double cacheWrite;
        public double total;
    }

    public Usage copy() {
        Usage copy = new Usage();
        copy.input = input;
        copy.output = output;
        copy.cacheRead = cacheRead;
        copy.cacheWrite = cacheWrite;
        copy.cacheWrite1h = cacheWrite1h;
        copy.reasoning = reasoning;
        copy.totalTokens = totalTokens;
        copy.cost.input = cost.input;
        copy.cost.output = cost.output;
        copy.cost.cacheRead = cost.cacheRead;
        copy.cost.cacheWrite = cost.cacheWrite;
        copy.cost.total = cost.total;
        return copy;
    }

    @Override
    public String toString() {
        return "Usage{in=" + input + ", out=" + output + ", cacheRead=" + cacheRead
                + ", cacheWrite=" + cacheWrite + ", total=" + totalTokens
                + ", cost=" + String.format("$%.6f", cost.total) + "}";
    }
}
