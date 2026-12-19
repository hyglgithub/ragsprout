# 扩展指南：Tool / Skill / 模型与系统提示

> 更新：2026-12-19。在现有 Pi 核心（`com.ragsprout.agent.core`）之上扩展能力时，**不改 `PiAgentService` / `AgentLoop`**，只使用唯一的扩展入口接入。

## 0. 与 pi-agent 原生机制的关系

- 上游 pi-agent-java 的原生工具契约是 `dev.pi.agent.AgentTool`：调用方把 `AgentTool` 列表放进 `AgentContext.tools` / `AgentLoopConfig`，由 `AgentLoop` 执行。上游本身不提供 Spring 注册表。
- 本项目的 `PiTool extends AgentTool` 是在原生契约上补充 `requiresWebSearch/readOnly/category` 元数据；**应用侧唯一的工具扩展入口是 `ToolHandler`**，由 `PiToolAdapter` 适配为 `PiTool` 交给 Pi 运行时。`UseSkillTool` 属于内核系统工具，不对业务开放。
- 技能只有一处来源：`classpath*:pi/skills/*/SKILL.md`，对应源码目录 `src/main/resources/pi/skills/<name>/SKILL.md`。

## 1. 扩展点总览

| 扩展点 | 接入方式 | 生效时机 |
|---|---|---|
| 工具 | 实现 `ToolHandler` 并标注 `@Component` | 启动时自动发现 |
| 技能 | `src/main/resources/pi/skills/<name>/SKILL.md` | 启动时加载（重新打包后生效） |
| 模型 / 参数 | `agent.model`（`AGENT_MODEL`）、`siliconflow.base-url`、`siliconflow.api-key` 等配置 | 启动时 |
| 系统提示扩展 | 自动加载技能（`auto-load: true`）追加指令；基底提示由 `PromptService` 提供 | 启动时 |

尚未插件化：会话存储实现、前端 UI。工具与技能均为单一机制，无重复入口。

---

## 2. 新增 Tool

### 2.1 唯一入口：`ToolHandler`

新增一个 Spring Bean 即可，**无需手工调用 `ToolRegistry.register`**：`ToolRegistry` 启动时自动收集容器内全部 `ToolHandler`，`PiToolCatalog` 通过 `PiToolAdapter` 将其适配为 Pi 原生 `PiTool`（`AgentTool`）。

```java
package com.ragsprout.agent.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.core.ToolContext;
import com.ragsprout.agent.domain.ToolDefinition;
import org.springframework.stereotype.Component;

@Component
public class WeatherTool implements ToolHandler {

    @Override
    public ToolDefinition getDefinition() {
        JsonObject city = new JsonObject();
        city.addProperty("type", "string");
        city.addProperty("description", "城市名，例如 北京");
        JsonObject properties = new JsonObject();
        properties.add("city", city);

        JsonArray required = new JsonArray();
        required.add("city");

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.add("required", required);

        return new ToolDefinition("getWeather", "查询指定城市当前天气", schema);
    }

    @Override
    public String execute(JsonObject arguments, ToolContext context) {
        String city = arguments.has("city") ? arguments.get("city").getAsString() : "北京";
        return "{\"city\":\"" + city + "\",\"weather\":\"晴\",\"temperature\":25}";
    }

    @Override
    public String category() {
        return "weather";          // 写入步骤元数据，供 UI 分组显示
    }

    @Override
    public boolean readOnly() {
        return true;               // 有副作用的工具返回 false
    }
}
```

要点：

- `getDefinition()` 返回 `ToolDefinition(name, description, JSON-Schema parameters)`；`name` 必须全局唯一。
- 需要请求级上下文时覆写 `execute(JsonObject args, ToolContext context)`；`ToolContext` 提供 `originalQuestion`、`docIds`、`webSearchEnabled`、`sourceRegistry`。
- 联网工具覆写 `requiresWebSearch() { return true; }`：`search=false` 时不会暴露给模型，伪造调用也会被拒绝为“联网搜索未开启”。
- 返回值为 JSON 字符串（成功或 `{"error":"..."}`）；Pi 运行时按 `agent.tool-result-max-chars` 截断后回填模型，`details.raw` 保留完整结果。
- `@Component` 自动发现是唯一扩展方式；`ToolRegistry.register(...)` 仅供测试或编程式装配使用。

### 2.2 验证工具是否接入

启动日志会打印 `Registered tool: <name>`；也可用测试验证：

```bash
mvn -B -o test -Dtest=PiToolCatalogTest,PiAgentServiceTest
```

---

## 3. 新增 Skill

技能是 Markdown 指令包，模型通过系统提示中的技能目录感知，并在需要时调用系统工具 `use_skill` 加载完整指令；`auto-load: true` 的技能会直接拼入系统提示。

### 3.1 唯一位置：`src/main/resources/pi/skills/<name>/SKILL.md`

在 `src/main/resources/pi/skills/` 下新建目录（名称即技能名），放入 `SKILL.md`，例如 `src/main/resources/pi/skills/refund-policy/SKILL.md`：

```markdown
---
name: refund-policy
description: 退款政策问答技能：处理退款条件、时限与流程问题。
auto-load: false
allowed-tools: search_knowledge, getOrderStatus
---
你正在使用“退款政策”技能。工作方法：

1. 先用 search_knowledge 检索退款制度文档，再按需用 getOrderStatus 查询订单状态。
2. 回答中知识库事实使用 [refIndex] 引用；订单数据不标注 [n]。
3. 工具失败时如实说明，不要编造。
```

Frontmatter 字段：

| 字段 | 必填 | 说明 |
|---|---|---|
| `name` | 否（缺省用目录名） | 技能唯一名，建议小写字母/数字/连字符 |
| `description` | 否（缺省自动生成） | 模型可见的“何时使用该技能”描述，务必写清楚触发场景 |
| `auto-load` | 否，默认 `false` | `true` 时启动即把正文拼入系统提示；`false` 时进入技能目录，由模型调用 `use_skill` 加载 |
| `allowed-tools` | 否 | 逗号分隔的推荐工具名，展示在技能目录中；仅列联网工具的技能在 `search=false` 时自动隐藏 |

说明：

- 所有技能（内置与自定义）统一放在 `src/main/resources/pi/skills/`，随应用打包，启动时由 classpath 扫描加载；不提供额外的外部目录或环境变量入口。
- 新增/修改技能后重新打包并重启应用生效。
- 插件 JAR 如需附带技能，按同样的 `pi/skills/<name>/SKILL.md` classpath 资源路径打包即可，无需修改加载逻辑。

### 3.2 验证技能是否加载

启动日志：`Loaded Pi skills: [business-data, comparison-multihop, knowledge-qa, web-research, ...]`。
测试：`mvn -B -o test -Dtest=PiSkillRegistryTest,PiAgentServiceTest`。

---

## 4. 其他可定制项

- **模型切换**：`AGENT_MODEL=deepseek-ai/DeepSeek-V4.1-Flash` 或 `agent.model`；兼容 OpenAI 协议的端点通过 `siliconflow.base-url` / `siliconflow.api-key` 覆盖。
- **思考模式**：请求参数 `thinking=true` 时发送 `enable_thinking=true` 且 `maxTokens=8192`；否则关闭并使用 2048。
- **系统提示**：
  - 轻量扩展：写一个 `auto-load: true` 的 `SKILL.md`，正文会追加到系统提示的“已加载技能指令”段落；
  - 深度定制：修改 `PromptService.SYSTEM_PROMPT` 基底或 `PiAgentSupport.buildSystemPrompt`（业务代码层）。
- **步数/上下文预算**：`agent.max-steps`、`agent.context-budget-chars`、`agent.tool-result-max-chars`。
- **上游 Pi 运行时**：`src/main/java/dev/pi/**` 为 vendored 源码，只在确有必要时做最小补丁，并登记到 `third-party/pi-agent-java/NOTICE.md`。
