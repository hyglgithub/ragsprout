package com.ragsprout.agent.core.tool;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.ragsprout.agent.core.PiAgentSupport;
import com.ragsprout.agent.core.skill.PiSkill;
import com.ragsprout.agent.core.skill.PiSkillRegistry;
import com.ragsprout.agent.service.rag.RagService;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.TextContent;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Native system tool that lets the model load a Pi skill on its own initiative.
 * The skill instructions are returned as the tool result so the model can apply
 * them immediately without restarting the agent loop.
 */
@Slf4j
public class UseSkillTool implements PiTool {

    public static final String NAME = "use_skill";

    private final PiSkillRegistry skillRegistry;
    private final RagService.StreamCallback listener;
    private final int maxResultChars;

    public UseSkillTool(PiSkillRegistry skillRegistry, RagService.StreamCallback listener,
                        int maxResultChars) {
        this.skillRegistry = skillRegistry;
        this.listener = listener;
        this.maxResultChars = maxResultChars;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "加载并查看指定技能（Skill）的完整工作方法。当任务匹配系统提示中【可用技能】列表里的场景时，"
                + "先调用本工具获取该技能的操作指南，再按指南继续调用业务工具完成任务。";
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public String category() {
        return "system";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", Map.of(
                "type", "string",
                "description", "技能名称，例如 business-data、comparison-multihop、web-research"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("name"));
        return schema;
    }

    @Override
    public AgentToolResult execute(String toolCallId, Map<String, Object> args, AbortSignal signal) {
        long start = System.nanoTime();
        if ((signal != null && signal.isAborted()) || listener.isCancelled()) {
            return errorResult("已取消", elapsedMs(start));
        }
        Object rawName = args == null ? null : args.get("name");
        String skillName = rawName == null ? null : String.valueOf(rawName);
        Optional<PiSkill> skill = skillRegistry.find(skillName);
        if (skill.isEmpty()) {
            return errorResult("未知技能: " + skillName, elapsedMs(start));
        }
        PiSkill found = skill.get();
        String raw = found.content();
        long duration = elapsedMs(start);
        String content = PiAgentSupport.truncateToolResult(raw, maxResultChars);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("raw", raw);
        details.put("durationMs", duration);
        details.put("skill", found.name());
        details.put("tool", NAME);
        return new AgentToolResult(List.of(new TextContent(content)), details, null, null, false);
    }

    private AgentToolResult errorResult(String message, long durationMs) {
        JsonObject error = new JsonObject();
        error.addProperty("error", message);
        String content = PiAgentSupport.truncateToolResult(error.toString(), maxResultChars);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("durationMs", durationMs);
        details.put("error", message);
        details.put("tool", NAME);
        return new AgentToolResult(List.of(new TextContent(content)), details, null, null, false);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0, Math.round((System.nanoTime() - startNanos) / 1_000_000.0));
    }
}
