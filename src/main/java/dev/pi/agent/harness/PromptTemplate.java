package dev.pi.agent.harness;

/**
 * Prompt template that can be formatted into a prompt for explicit invocation
 * (port of harness types.ts PromptTemplate).
 *
 * @param name        stable template name used for lookup or command routing
 * @param description optional description for command lists or autocomplete
 * @param content     template content; argument placeholders are substituted by
 *                    {@code PromptTemplates.formatInvocation}
 */
public record PromptTemplate(String name, String description, String content) {
}
