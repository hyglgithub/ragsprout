package com.ragsprout.agent.core.tool;

import dev.pi.agent.AgentTool;

/**
 * Native tool contract for the Pi agent core.
 *
 * <p>Extends the upstream {@link AgentTool} with metadata used by the Pi
 * runtime and policy hooks (request-level web gating, category, read-only
 * flag). Application tools implement the single domain SPI
 * {@code com.ragsprout.agent.tool.ToolHandler} and are adapted to this
 * contract per request by {@link PiToolAdapter}.</p>
 */
public interface PiTool extends AgentTool {

    /** True for tools that require network access and are only visible when search=true. */
    default boolean requiresWebSearch() {
        return false;
    }

    /** Hint for policy hooks: read-only tools may run concurrently. */
    default boolean readOnly() {
        return true;
    }

    /** Grouping label (knowledge / business / web / system). */
    default String category() {
        return "general";
    }
}
