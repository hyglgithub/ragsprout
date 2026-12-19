package dev.pi.agent.harness;

/**
 * Skill loaded from a {@code SKILL.md} file or provided by an application
 * (port of harness types.ts Skill).
 *
 * @param name                  stable skill name used for lookup and model-visible listings
 * @param description           short model-visible description of when to use the skill
 * @param content               full skill instructions
 * @param filePath              absolute path of the skill file
 * @param disableModelInvocation exclude from model-visible skill lists while still allowing explicit invocation
 */
public record Skill(
        String name,
        String description,
        String content,
        String filePath,
        boolean disableModelInvocation) {

    public Skill(String name, String description, String content, String filePath) {
        this(name, description, content, filePath, false);
    }
}
