package dev.pi.ai.util;

import dev.pi.ai.Context;
import dev.pi.ai.Model;

/**
 * Response-ceiling helpers (port of pi-ai simple-options.ts).
 *
 * <p>{@link #clampMaxTokensToContext} keeps a request's max_tokens inside the
 * context window minus an estimate of the prompt and a safety margin, so long
 * conversations fail less often at the provider.</p>
 */
public final class ContextLimits {

    /** Tokens always reserved for the prompt when clamping the response ceiling. */
    public static final long CONTEXT_SAFETY_TOKENS = 4096;

    /** Tokens always left for the answer when a thinking budget shares the ceiling. */
    public static final long MIN_ANSWER_TOKENS = 1024;

    /** Default thinking budgets per level (port of DEFAULT_THINKING_BUDGETS). */
    public static final long BUDGET_MINIMAL = 1024;
    public static final long BUDGET_LOW = 2048;
    public static final long BUDGET_MEDIUM = 8192;
    public static final long BUDGET_HIGH = 16384;

    private ContextLimits() {
    }

    public static long clampMaxTokensToContext(Model model, Context context, long maxTokens) {
        if (model.contextWindow() <= 0) {
            return Math.max(1, maxTokens);
        }
        long available = model.contextWindow() - Tokens.estimateContextTokens(context) - CONTEXT_SAFETY_TOKENS;
        return Math.min(maxTokens, Math.max(1, available));
    }

    /**
     * Maps a thinking level to its budget. Levels beyond "high" (xhigh, max)
     * clamp to "high" for budget-based providers (port of clampReasoning).
     */
    public static long thinkingBudgetForLevel(dev.pi.ai.StreamOptions.ThinkingLevel level) {
        return switch (level) {
            case MINIMAL -> BUDGET_MINIMAL;
            case LOW -> BUDGET_LOW;
            case MEDIUM -> BUDGET_MEDIUM;
            case HIGH, XHIGH, MAX -> BUDGET_HIGH;
            case OFF -> 0;
        };
    }

    /** Clamps a thinking budget so at least {@link #MIN_ANSWER_TOKENS} remain. */
    public static long clampThinkingBudgetToAnswerRoom(long thinkingBudget, long ceiling) {
        return Math.min(thinkingBudget, Math.max(0, ceiling - MIN_ANSWER_TOKENS));
    }
}
