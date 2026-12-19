package com.ragsprout.agent.core.skill;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PiSkillRegistryTest {

    @Test
    void loadsBuiltInSkillsFromClasspath() {
        PiSkillRegistry registry = new PiSkillRegistry();
        List<String> names = registry.all().stream().map(PiSkill::name).toList();
        assertTrue(names.contains("knowledge-qa"), "names=" + names);
        assertTrue(names.contains("business-data"));
        assertTrue(names.contains("comparison-multihop"));
        assertTrue(names.contains("web-research"));

        List<PiSkill> auto = registry.autoLoadSkills();
        assertEquals(1, auto.size());
        assertEquals("knowledge-qa", auto.get(0).name());
        assertTrue(auto.get(0).content().contains("refIndex"));
        assertTrue(auto.get(0).allowedTools().contains("search_knowledge"));

        String instructions = registry.autoLoadInstructions();
        assertTrue(instructions.contains("知识库问答"));
        String catalog = registry.catalogPrompt();
        assertTrue(catalog.contains("business-data"));
        assertTrue(catalog.contains("comparison-multihop"));
        assertTrue(catalog.contains("web-research"));
        assertFalse(catalog.contains("- knowledge-qa："), "auto-loaded skill need not be listed in catalog");

        Optional<PiSkill> business = registry.find("business-data");
        assertTrue(business.isPresent());
        assertTrue(business.get().content().contains("getOrderStatus"));
        assertTrue(registry.find("missing").isEmpty());
        assertTrue(registry.find(null).isEmpty());
    }

    @Test
    void parsesFrontmatterAndInstructions() {
        PiSkill skill = PiSkillRegistry.parse("""
                ---
                name: custom-skill
                description: 自定义测试技能
                auto-load: true
                allowed-tools: search_knowledge, read_document
                ---
                这是自定义技能的指令内容。
                """, "custom-skill", "test://custom-skill/SKILL.md");

        assertNotNull(skill);
        assertEquals("custom-skill", skill.name());
        assertEquals("自定义测试技能", skill.description());
        assertTrue(skill.autoLoad());
        assertEquals(List.of("search_knowledge", "read_document"), skill.allowedTools());
        assertTrue(skill.content().contains("自定义技能的指令内容"));
    }

    @Test
    void providedRegistryCanBeConstructedEmpty() {
        PiSkillRegistry empty = new PiSkillRegistry(List.of());
        assertTrue(empty.isEmpty());
        assertEquals("", empty.catalogPrompt());
        assertEquals("", empty.autoLoadInstructions());
    }

}
