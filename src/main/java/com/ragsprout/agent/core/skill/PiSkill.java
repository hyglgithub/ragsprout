package com.ragsprout.agent.core.skill;

import java.util.List;

/**
 * A Pi skill loaded from a {@code classpath*:pi/skills/&lt;name&gt;/SKILL.md} resource.
 *
 * @param name         stable skill name (lowercase a-z, 0-9, hyphens)
 * @param description  model-visible description of when to use this skill
 * @param content      full skill instructions injected into context
 * @param autoLoad     when true the instructions are always part of the system prompt
 * @param allowedTools optional informational list of preferred tool names
 * @param source       origin path/resource for diagnostics
 */
public record PiSkill(
        String name,
        String description,
        String content,
        boolean autoLoad,
        List<String> allowedTools,
        String source) {

    public PiSkill {
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
    }
}
