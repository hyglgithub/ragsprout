package dev.pi.agent.harness;

import java.util.List;

/**
 * System-prompt formatting for skills (port of harness system-prompt.ts).
 */
public final class SkillPrompts {

    private SkillPrompts() {
    }

    /** Renders the agentskills.io-style available-skills block; empty when none. */
    public static String formatSkillsForSystemPrompt(List<Skill> skills) {
        List<Skill> visible = skills.stream().filter(skill -> !skill.disableModelInvocation()).toList();
        if (visible.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("The following skills provide specialized instructions for specific tasks.\n");
        sb.append("Read the full skill file when the task matches its description.\n");
        sb.append("When a skill file references a relative path, resolve it against the skill directory ");
        sb.append("(parent of SKILL.md / dirname of the path) and use that absolute path in tool commands.\n");
        sb.append("\n<available_skills>\n");
        for (Skill skill : visible) {
            sb.append("  <skill>\n");
            sb.append("    <name>").append(escapeXml(skill.name())).append("</name>\n");
            sb.append("    <description>").append(escapeXml(skill.description())).append("</description>\n");
            sb.append("    <location>").append(escapeXml(skill.filePath())).append("</location>\n");
            sb.append("  </skill>\n");
        }
        sb.append("</available_skills>");
        return sb.toString();
    }

    private static String escapeXml(String value) {
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
