package com.ragsprout.agent.core.skill;

import dev.pi.agent.harness.Frontmatter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Discovers and parses {@code SKILL.md} skills for the Pi core.
 *
 * <p>All skills live in one place: {@code classpath*:pi/skills/*}{@code /SKILL.md}
 * (source location {@code src/main/resources/pi/skills/<name>/SKILL.md}; plugin
 * JARs can contribute additional resources under the same classpath pattern).
 * Each file uses the upstream harness frontmatter format: {@code name},
 * {@code description}, optional {@code auto-load} and {@code allowed-tools}
 * (comma-separated).</p>
 */
@Slf4j
@Component
public class PiSkillRegistry {

    private static final String CLASSPATH_PATTERN = "classpath*:pi/skills/*/SKILL.md";

    private final Map<String, PiSkill> skills;

    public PiSkillRegistry() {
        this.skills = loadAll();
        if (!skills.isEmpty()) {
            log.info("Loaded Pi skills: {}", skills.keySet());
        }
    }

    /** Constructor for tests / programmatic registries. */
    public PiSkillRegistry(List<PiSkill> provided) {
        Map<String, PiSkill> map = new LinkedHashMap<>();
        for (PiSkill skill : provided == null ? List.<PiSkill>of() : provided) {
            map.put(skill.name(), skill);
        }
        this.skills = map;
    }

    public List<PiSkill> all() {
        return new ArrayList<>(skills.values());
    }

    public List<PiSkill> autoLoadSkills() {
        List<PiSkill> result = new ArrayList<>();
        for (PiSkill skill : skills.values()) {
            if (skill.autoLoad()) {
                result.add(skill);
            }
        }
        return result;
    }

    public List<PiSkill> optionalSkills() {
        List<PiSkill> result = new ArrayList<>();
        for (PiSkill skill : skills.values()) {
            if (!skill.autoLoad()) {
                result.add(skill);
            }
        }
        return result;
    }

    public Optional<PiSkill> find(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(skills.get(name.trim()));
    }

    public boolean isEmpty() {
        return skills.isEmpty();
    }

    /** Concatenated instructions of auto-loaded skills, ready to append to the system prompt. */
    public String autoLoadInstructions() {
        StringBuilder sb = new StringBuilder();
        for (PiSkill skill : autoLoadSkills()) {
            if (skill.content() == null || skill.content().isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append("## 技能 ").append(skill.name()).append('\n').append(skill.content().strip());
        }
        return sb.toString();
    }

    /** Model-visible catalog listing optional skills the agent can load with {@code use_skill}. */
    public String catalogPrompt() {
        return catalogPrompt(true);
    }

    /**
     * Catalog for the current request. Web-only skills are hidden when network
     * tools are disabled for this request ({@code search=false}).
     */
    public String catalogPrompt(boolean webEnabled) {
        List<PiSkill> optional = optionalSkills();
        List<PiSkill> visible = new ArrayList<>();
        for (PiSkill skill : optional) {
            if (!webEnabled && isWebOnlySkill(skill)) {
                continue;
            }
            visible.add(skill);
        }
        if (visible.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("# 可用技能（Skills）\n")
                .append("以下技能包含特定场景的完整工作方法。当任务与技能描述匹配时，先调用 `use_skill` 工具加载该技能\n")
                .append("（参数 `{\"name\":\"技能名\"}`），阅读返回的指令后再继续执行；也可以直接按需组合多个技能：\n");
        for (PiSkill skill : visible) {
            sb.append("- ").append(skill.name()).append("：").append(skill.description());
            if (!skill.allowedTools().isEmpty()) {
                sb.append("（适用工具：").append(String.join(", ", skill.allowedTools())).append("）");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static boolean isWebOnlySkill(PiSkill skill) {
        if (skill.allowedTools().isEmpty()) {
            return false;
        }
        boolean hasWeb = false;
        for (String tool : skill.allowedTools()) {
            boolean web = "web_search".equals(tool) || "fetch_url".equals(tool);
            if (!web) {
                return false;
            }
            hasWeb = true;
        }
        return hasWeb;
    }

    private static Map<String, PiSkill> loadAll() {
        Map<String, PiSkill> loaded = new LinkedHashMap<>();
        loadClasspath(loaded);
        List<PiSkill> sorted = new ArrayList<>(loaded.values());
        sorted.sort(Comparator.comparing(PiSkill::name));
        Map<String, PiSkill> result = new LinkedHashMap<>();
        for (PiSkill skill : sorted) {
            result.put(skill.name(), skill);
        }
        return result;
    }

    private static void loadClasspath(Map<String, PiSkill> loaded) {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources(CLASSPATH_PATTERN);
            for (Resource resource : resources) {
                try (var in = resource.getInputStream()) {
                    String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    PiSkill skill = parse(raw, resource.getFilename(), resource.getDescription());
                    if (skill != null) {
                        loaded.put(skill.name(), skill);
                    }
                } catch (IOException e) {
                    log.warn("Failed to read skill resource {}: {}", resource.getDescription(), e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to scan Pi skills: {}", e.getMessage());
        }
    }

    static PiSkill parse(String raw, String fallbackName, String source) {
        Frontmatter.Document doc = Frontmatter.parse(raw);
        Map<String, Object> fm = doc.frontmatter();
        String name = fm.get("name") instanceof String text && !text.isBlank()
                ? text.trim() : (fallbackName == null || fallbackName.isBlank() ? "skill" : fallbackName);
        String description = fm.get("description") instanceof String text && !text.isBlank()
                ? text.trim() : "技能 " + name;
        boolean autoLoad = toBoolean(fm.get("auto-load"));
        List<String> allowedTools = new ArrayList<>();
        Object allowed = fm.get("allowed-tools");
        if (allowed instanceof String text && !text.isBlank()) {
            for (String part : text.split(",")) {
                if (!part.isBlank()) {
                    allowedTools.add(part.trim());
                }
            }
        }
        String content = doc.body() == null ? "" : doc.body().strip();
        if (content.isBlank()) {
            log.warn("Skill {} at {} has empty content, skipped", name, source);
            return null;
        }
        return new PiSkill(name, description, content, autoLoad, allowedTools, source);
    }

    private static boolean toBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return "true".equalsIgnoreCase(s.trim()) || "yes".equalsIgnoreCase(s.trim());
        }
        return false;
    }
}
