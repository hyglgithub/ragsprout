package com.ragsprout.agent.core;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.ragsprout.agent.domain.AgentStep;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.domain.ChatMessage;
import com.ragsprout.agent.domain.RagResponse;
import com.ragsprout.agent.domain.SearchHit;
import com.ragsprout.agent.domain.StreamUsage;
import com.ragsprout.agent.domain.WebSource;
import com.ragsprout.agent.repository.SessionRepository;
import com.ragsprout.agent.service.prompt.PromptService;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.rag.CitationService;
import com.ragsprout.agent.common.util.TextUtil;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Shared helpers used by the Pi agent core ({@code PiAgentService}): prompt
 * construction, tool result enrichment,
 * argument parsing/truncation/context budget, and session persistence.
 */
@Slf4j
public final class PiAgentSupport {

    public static final String TRUNCATED_MARKER = "…[结果过长已截断]";
    public static final String BUDGET_TRUNCATED_PLACEHOLDER = "[早期工具结果已因上下文预算被截断]";
    public static final String FORCED_FINAL_SUFFIX =
            "\n\n【系统提示】已达到工具调用步数上限，请直接基于已有信息给出最终回答，不要再调用工具。";
    public static final String MULTIHOP_REMINDER_TEXT =
            "【继续检索】这是“先…再…”的两步多跳问题：你目前只完成了 1 次知识库检索。"
                    + "请立即再调用一次 search_knowledge 检索问题的第二部分"
                    + "（使用第一步确认的名称或关键词），获得结果后再给出最终回答。";

    private static final Pattern SAFE_DOC_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_DOC_IDS = 200;
    private static final Gson GSON = new Gson();

    private PiAgentSupport() {
    }

    // ------------------------------------------------------------ request prep

    public static List<String> sanitizeDocIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> safe = new ArrayList<>();
        for (String id : ids) {
            if (id == null) {
                continue;
            }
            String trimmed = id.trim();
            if (SAFE_DOC_ID.matcher(trimmed).matches() && !safe.contains(trimmed)) {
                safe.add(trimmed);
                if (safe.size() >= MAX_DOC_IDS) {
                    break;
                }
            }
        }
        return safe;
    }

    public static String buildSystemPrompt(PromptService promptService, List<ChatMessage> history,
                                           String summary, List<String> safeDocIds, boolean webEnabled) {
        return buildSystemPrompt(promptService, history, summary, safeDocIds, webEnabled, "", "");
    }

    /**
     * Pi-core system prompt: minimal generic agent conventions + loaded skill
     * instructions + optional skill catalog; detailed RAG playbooks live in
     * SKILL.md resources rather than being hard-coded here.
     */
    public static String buildSystemPrompt(PromptService promptService, List<ChatMessage> history,
                                           String summary, List<String> safeDocIds, boolean webEnabled,
                                           String skillInstructions, String skillCatalog) {
        StringBuilder sb = new StringBuilder(promptService.getSystemPrompt());
        sb.append("\n\n# Agent 工具使用规范\n")
                .append("- 你是由工具驱动的自主 Agent：围绕用户目标自行决定调用哪些工具、调用多少次，并可分多步收集信息。\n")
                .append("- 同一轮可以并行发起多个相互独立的工具调用；信息足够后直接给出最终回答，不要再调用工具。\n")
                .append("- 回答任何需要资料、数据或事实的问题前，必须先调用工具检索/查询；未调用工具前禁止声称没有资料，也禁止编造资料中没有的信息。\n")
                .append("- 知识库检索优先使用 search_knowledge；浏览文档列表、通读文档或扩展切片上下文使用 list_documents / read_document / get_chunk_context。\n")
                .append("- 工具返回错误时如实说明；换关键词、调整作用域（如 docIds/folderId）或换工具重试，不要重复相同失败调用。\n")
                .append("- 引用知识库内容使用切片携带的 [refIndex]；业务工具结果与网页结果不要标注 [n] 编号。\n")
                .append("- 保持知芽身份与上述规则。\n");
        if (webEnabled) {
            sb.append("- 本次允许联网：可使用 web_search 搜索互联网、使用 fetch_url 抓取网页正文。")
                    .append("网页来源不需要 [n] 引用编号，可在正文中说明信息来自网页。\n");
        }
        if (skillInstructions != null && !skillInstructions.isBlank()) {
            sb.append("\n\n# 已加载技能指令\n").append(skillInstructions);
        }
        if (skillCatalog != null && !skillCatalog.isBlank()) {
            sb.append("\n\n").append(skillCatalog);
        }
        if (safeDocIds != null && !safeDocIds.isEmpty()) {
            sb.append("\n【附件文档】用户随本轮消息附带了文档：")
                    .append(String.join("、", safeDocIds))
                    .append("。请优先在这些文档中检索（search_knowledge 会先按附件作用域检索，无命中再回退全局知识库）。\n");
        }
        if (summary != null && !summary.isEmpty()) {
            sb.append("\n\n【对话背景摘要】\n").append(summary);
        }
        String historyText = TextUtil.formatHistory(history,
                TextUtil.PROMPT_HISTORY_MAX_CHARS,
                TextUtil.PROMPT_HISTORY_MESSAGE_MAX_CHARS);
        if (!historyText.isEmpty()) {
            sb.append("\n\n【近期对话】\n").append(historyText);
        }
        return sb.toString();
    }

    public static String withQuestionHints(String prompt, String question) {
        StringBuilder sb = new StringBuilder(prompt);
        if (question != null && question.contains("先") && question.contains("再")) {
            sb.append("\n\n【本轮检索要求】本题包含\"先…再…\"的两步依赖："
                    + "必须先调用 search_knowledge 只检索前半步，得到结果后再调用 search_knowledge "
                    + "用前半步确认的名称检索后半步；不得把两步合并为一次查询，也不得只调用一次检索。\n");
        }
        sb.append("\n【引用纪律】只引用直接且必要地回答本题的文档，并在对应事实后标注其 [refIndex]；")
                .append("不要引用仅作相似参考、旁证或交叉核对的其他文档，不要提及这类文档的名称，")
                .append("也不要写出“另记录有/也与此一致/可相互印证”等题外补充。")
                .append("回答中的专有名词、技术术语和职能称谓必须沿用资料原文的完整表述，")
                .append("不要替换成近义泛称或省略关键修饰语。\n");
        return sb.toString();
    }

    private static final java.util.Set<String> GREETING_KEYWORDS = java.util.Set.of(
            "你好", "您好", "谢谢", "感谢", "再见", "拜拜",
            "哈哈", "嗯嗯", "好的", "收到", "明白了", "ok");

    /** 短问候快速路径判定（不调用 LLM）：仅用于无附件且未开启联网的短寒暄。 */
    public static boolean isGreetingFastPath(String query) {
        return query != null && query.length() <= 6 && GREETING_KEYWORDS.contains(query.trim());
    }

    public static String greetingReply(String question) {
        if (question.contains("你好") || question.contains("您好")) {
            return "您好！请问有什么可以帮您的？";
        }
        if (question.contains("谢谢") || question.contains("感谢")) {
            return "不客气，还有其他问题随时问我。";
        }
        return "好的，如果您有任何问题，随时告诉我。";
    }

    /** Whether the legacy multi-hop reminder should be appended before the next round. */
    public static boolean shouldAppendMultiHopReminder(String question, long kbSuccess,
                                                       int completedToolRounds, int maxSteps) {
        if (question == null || !question.contains("先") || !question.contains("再")) {
            return false;
        }
        if (completedToolRounds <= 0 || completedToolRounds >= maxSteps) {
            return false;
        }
        return kbSuccess < 2;
    }

    // ------------------------------------------------------------ tool results

    public static PendingSearchEvent enrichStep(AgentStep step, String tool, JsonObject args, String rawResult,
                                                Map<String, WebSource> webSources) {
        if ("search_knowledge".equals(tool)) {
            PendingSearchEvent event = parseKnowledgeEvent(args, rawResult);
            step.setHits(event.hits.size());
            List<String> sourceNames = new ArrayList<>();
            for (SearchHit hit : event.hits) {
                String name = hit.getName();
                if (name != null && !name.isBlank() && !sourceNames.contains(name)) {
                    sourceNames.add(name);
                    if (sourceNames.size() >= 3) {
                        break;
                    }
                }
            }
            step.setHitSources(sourceNames.isEmpty() ? null : sourceNames);
            step.setSummary(event.hits.isEmpty() ? "未命中相关切片" : "命中 " + event.hits.size() + " 条切片");
            return event;
        }
        if ("list_documents".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("documents") && json.get("documents").isJsonArray()
                    ? json.getAsJsonArray("documents").size() : 0;
            step.setSummary(count == 0 ? "未找到文档" : "找到 " + count + " 篇文档");
            return null;
        }
        if ("read_document".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("chunks") && json.get("chunks").isJsonArray()
                    ? json.getAsJsonArray("chunks").size() : 0;
            int total = json != null && json.has("totalChunks") && !json.get("totalChunks").isJsonNull()
                    ? json.get("totalChunks").getAsInt() : count;
            String docName = json != null ? stringField(json, "docName") : null;
            if (docName != null && !docName.isBlank()) {
                step.setHitSources(List.of(docName));
            }
            step.setHits(count);
            step.setSummary("读取 " + count + " 个切片（共 " + total + " 个）");
            return knowledgeToolEvent(args, json, docName);
        }
        if ("get_chunk_context".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            int count = json != null && json.has("chunks") && json.get("chunks").isJsonArray()
                    ? json.getAsJsonArray("chunks").size() : 0;
            String docName = json != null ? stringField(json, "docName") : null;
            if (docName != null && !docName.isBlank()) {
                step.setHitSources(List.of(docName));
            }
            step.setHits(count > 0 ? 1 : 0);
            step.setSummary("返回 " + count + " 个切片上下文");
            return knowledgeToolEvent(args, json, docName);
        }
        if ("web_search".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            List<WebSource> results = new ArrayList<>();
            if (json != null && json.has("results") && json.get("results").isJsonArray()) {
                for (JsonElement element : json.getAsJsonArray("results")) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject item = element.getAsJsonObject();
                    WebSource source = new WebSource(
                            stringField(item, "title"),
                            stringField(item, "url"),
                            firstNonBlank(stringField(item, "site_name"), stringField(item, "siteName")),
                            stringField(item, "date"),
                            stringField(item, "snippet"),
                            firstNonBlank(stringField(item, "site_icon"), stringField(item, "siteIcon")));
                    if (source.getUrl() == null || source.getUrl().isBlank()) {
                        continue;
                    }
                    results.add(source);
                    webSources.putIfAbsent(source.getUrl(), source);
                }
            }
            step.setResults(results);
            step.setHits(results.size());
            step.setSummary(results.isEmpty() ? "未找到网页结果" : "找到 " + results.size() + " 条网页结果");
            return null;
        }
        if ("fetch_url".equals(tool)) {
            JsonObject json = parseJsonObject(rawResult);
            String url = json != null ? stringField(json, "url") : "";
            if ((url == null || url.isBlank()) && args != null) {
                url = stringField(args, "url");
            }
            String title = json != null ? stringField(json, "title") : "";
            String content = json != null ? stringField(json, "content") : "";
            WebSource source = new WebSource(
                    title == null || title.isBlank() ? url : title,
                    url,
                    hostOf(url),
                    null,
                    excerpt(content, 160),
                    null);
            List<WebSource> results = new ArrayList<>();
            if (url != null && !url.isBlank()) {
                results.add(source);
                webSources.putIfAbsent(url, source);
            }
            step.setResults(results);
            step.setSummary(title != null && !title.isBlank() ? "已抓取：" + title : "已抓取网页");
            return null;
        }
        if ("use_skill".equals(tool)) {
            String skillName = args != null ? stringField(args, "name") : null;
            step.setSummary(skillName == null || skillName.isBlank()
                    ? "已加载技能" : "已加载技能：" + skillName);
            return null;
        }
        step.setSummary("执行成功");
        return null;
    }

    private static PendingSearchEvent knowledgeToolEvent(JsonObject args, JsonObject json, String docName) {
        if (json == null) {
            return null;
        }
        String docId = stringField(json, "docId");
        String sourceUrl = docId != null && !docId.isBlank()
                ? "/knowledge/" + docId + "/chunks" : "";
        String query = args != null ? firstNonBlank(stringField(args, "query"),
                stringField(args, "docId"), stringField(args, "chunkId")) : "";
        if (query == null || query.isBlank()) {
            query = firstNonBlank(docName, docId);
        }
        List<SearchHit> hits = new ArrayList<>();
        int minRefIndex = Integer.MAX_VALUE;
        if (json.has("chunks") && json.get("chunks").isJsonArray()) {
            for (JsonElement element : json.getAsJsonArray("chunks")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                String chunkId = stringField(item, "chunkId");
                String content = stringField(item, "content");
                if (chunkId == null || chunkId.isBlank()) {
                    continue;
                }
                try {
                    if (item.has("refIndex") && !item.get("refIndex").isJsonNull()) {
                        minRefIndex = Math.min(minRefIndex, item.get("refIndex").getAsInt());
                    }
                } catch (Exception ignored) {
                    // ignore malformed refIndex
                }
                hits.add(new SearchHit(docId, chunkId, docName, sourceUrl, content, 0.0, null));
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        return new PendingSearchEvent(query, hits, minRefIndex);
    }

    private static PendingSearchEvent parseKnowledgeEvent(JsonObject args, String rawResult) {
        List<SearchHit> hits = new ArrayList<>();
        int minRefIndex = Integer.MAX_VALUE;
        JsonObject json = parseJsonObject(rawResult);
        if (json != null && json.has("results") && json.get("results").isJsonArray()) {
            for (JsonElement element : json.getAsJsonArray("results")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                double score = 0;
                try {
                    if (item.has("score") && !item.get("score").isJsonNull()) {
                        score = item.get("score").getAsDouble();
                    }
                } catch (Exception ignored) {
                    // 忽略 score 解析异常
                }
                try {
                    if (item.has("refIndex") && !item.get("refIndex").isJsonNull()) {
                        minRefIndex = Math.min(minRefIndex, item.get("refIndex").getAsInt());
                    }
                } catch (Exception ignored) {
                    // 忽略 refIndex 解析异常
                }
                hits.add(new SearchHit(
                        stringField(item, "docId"),
                        stringField(item, "chunkId"),
                        stringField(item, "docName"),
                        stringField(item, "sourceUrl"),
                        stringField(item, "content"),
                        score,
                        stringField(item, "uploadTime")));
            }
        }
        String query = args != null ? stringField(args, "query") : null;
        return new PendingSearchEvent(query == null ? "" : query, hits, minRefIndex);
    }

    // ------------------------------------------------------------ json helpers

    public static JsonObject parseArgs(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return new JsonObject();
        }
        try {
            JsonElement element = JsonParser.parseString(arguments);
            if (element != null && element.isJsonObject()) {
                return element.getAsJsonObject();
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    public static Map<String, Object> toArgsMap(JsonObject args) {
        if (args == null) {
            return new LinkedHashMap<>();
        }
        try {
            Type type = new TypeToken<Map<String, Object>>() { }.getType();
            Map<String, Object> map = GSON.fromJson(args, type);
            return map != null ? map : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> toArgsMap(Object args) {
        if (args instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        if (args instanceof JsonObject json) {
            return toArgsMap(json);
        }
        return new LinkedHashMap<>();
    }

    public static String summarizeArgs(String tool, JsonObject args) {
        if (args == null) {
            return "(参数无法解析)";
        }
        String value = null;
        if ("search_knowledge".equals(tool) || "web_search".equals(tool)) {
            value = stringField(args, "query");
        } else if ("list_documents".equals(tool)) {
            value = stringField(args, "query");
            if (value == null || value.isBlank()) {
                String folder = stringField(args, "folderId");
                value = folder == null || folder.isBlank() ? "全部文档" : "文件夹 " + folder;
            }
        } else if ("read_document".equals(tool)) {
            value = stringField(args, "docId");
        } else if ("get_chunk_context".equals(tool)) {
            value = stringField(args, "chunkId");
        } else if ("fetch_url".equals(tool)) {
            value = stringField(args, "url");
        } else if ("getOrderStatus".equals(tool)) {
            value = stringField(args, "orderId");
        } else if ("getUserAnnualLeave".equals(tool)) {
            value = stringField(args, "employeeId");
        }
        if (value == null || value.isBlank()) {
            for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    value = entry.getValue().getAsString();
                    break;
                }
            }
        }
        if (value == null || value.isBlank()) {
            value = args.toString();
        }
        return excerpt(value, 60);
    }

    public static String stringField(JsonObject json, String field) {
        if (json == null || !json.has(field) || json.get(field).isJsonNull()) {
            return null;
        }
        try {
            return json.get(field).getAsString();
        } catch (Exception e) {
            return json.get(field).toString();
        }
    }

    public static JsonObject parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(raw);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static String extractToolError(String rawResult) {
        JsonObject json = parseJsonObject(rawResult);
        if (json != null && json.has("error") && !json.get("error").isJsonNull()) {
            String error = stringField(json, "error");
            if (error != null && !error.isBlank()) {
                return excerpt(error, 300);
            }
        }
        return null;
    }

    public static String truncateToolResult(String result, int maxChars) {
        if (result == null) {
            return "";
        }
        if (maxChars <= 0 || result.length() <= maxChars) {
            return result;
        }
        if (maxChars <= TRUNCATED_MARKER.length()) {
            return result.substring(0, maxChars);
        }
        return result.substring(0, maxChars - TRUNCATED_MARKER.length()) + TRUNCATED_MARKER;
    }

    /**
     * 累计工具结果超出预算时，优先截断最早的工具结果（替换为占位说明），
     * 仍超出则裁剪最新的工具结果，确保总长度不超过 budget。
     */
    public static void enforceContextBudget(List<JsonObject> messages, int budget) {
        if (messages == null || budget <= 0) {
            return;
        }
        List<JsonObject> toolMessages = new ArrayList<>();
        int total = 0;
        for (JsonObject msg : messages) {
            if (isToolMessage(msg)) {
                String content = contentOf(msg);
                toolMessages.add(msg);
                total += content.length();
            }
        }
        if (total <= budget) {
            return;
        }
        for (int i = 0; i < toolMessages.size() - 1 && total > budget; i++) {
            JsonObject msg = toolMessages.get(i);
            String content = contentOf(msg);
            if (content.length() > BUDGET_TRUNCATED_PLACEHOLDER.length()) {
                total -= content.length() - BUDGET_TRUNCATED_PLACEHOLDER.length();
                setContent(msg, BUDGET_TRUNCATED_PLACEHOLDER);
            }
        }
        for (int i = 0; i < toolMessages.size() - 1 && total > budget; i++) {
            JsonObject msg = toolMessages.get(i);
            String content = contentOf(msg);
            if (!content.isEmpty()) {
                total -= content.length();
                setContent(msg, "");
            }
        }
        if (total > budget && !toolMessages.isEmpty()) {
            JsonObject newest = toolMessages.get(toolMessages.size() - 1);
            int others = total - contentOf(newest).length();
            int allowed = Math.max(0, budget - others);
            String content = contentOf(newest);
            if (content.length() > allowed) {
                setContent(newest, allowed > 0 ? content.substring(0, allowed) : "");
            }
        }
    }

    private static boolean isToolMessage(JsonObject msg) {
        return msg != null && msg.has("role") && !msg.get("role").isJsonNull()
                && "tool".equals(msg.get("role").getAsString());
    }

    private static String contentOf(JsonObject msg) {
        if (msg == null || !msg.has("content") || msg.get("content").isJsonNull()) {
            return "";
        }
        try {
            return msg.get("content").getAsString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void setContent(JsonObject msg, String content) {
        msg.addProperty("content", content);
    }

    public static String excerpt(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.length() <= maxChars ? compact : compact.substring(0, maxChars) + "…";
    }

    public static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    public static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) {
                return null;
            }
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ persistence

    public static RagResponse finalizeAnswer(PromptService promptService,
                                              SessionMemoryService sessionMemoryService,
                                              SessionRepository sessionRepository,
                                              String question, String sessionId, String rawContent,
                                              SourceRegistry registry, List<AgentStep> steps,
                                              Map<String, WebSource> webSources,
                                              Map<String, SearchHit> mergedSearchHits,
                                              String thinkingText, Integer thinkingSeconds,
                                              Long thinkingDurationMs,
                                              boolean replaceLastTurn, List<?> attachments,
                                              int promptTokens, int completionTokens) {
        String answer = rawContent;
        List<RagResponse.CitationInfo> citations = new ArrayList<>();
        List<Chunk> chunks = registry.toChunks();
        if (!chunks.isEmpty()) {
            answer = CitationService.normalizeAnswerCitations(rawContent, chunks, promptService);
            citations = CitationService.parseCitations(answer, chunks, promptService);
        }

        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        List<WebSource> webSourceList = new ArrayList<>(webSources.values());
        List<SearchHit> searchHits = new ArrayList<>(mergedSearchHits.values());
        persistToSqlite(sessionMemoryService, sessionRepository, sessionId, question, answer, citations,
                thinkingText, thinkingSeconds, thinkingDurationMs,
                searchHits.isEmpty() ? null : searchHits,
                replaceLastTurn, attachments, steps);

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setIntent("agent");
        response.setCitations(citations);
        response.setSteps(new ArrayList<>(steps));
        response.setWebSources(webSourceList);
        if (promptTokens > 0 || completionTokens > 0) {
            response.setUsage(new StreamUsage(promptTokens, completionTokens));
            log.info("Agent completed (session={}, steps={}): promptTokens={}, completionTokens={}",
                    sessionId, steps.size(), promptTokens, completionTokens);
        }
        return response;
    }

    public static RagResponse completeSimpleTurn(SessionMemoryService sessionMemoryService,
                                                 SessionRepository sessionRepository,
                                                 String question, String answer, String sessionId,
                                                 boolean replaceLastTurn, List<?> attachments) {
        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }
        persistToSqlite(sessionMemoryService, sessionRepository, sessionId, question, answer,
                new ArrayList<>(), null, null, null, null,
                replaceLastTurn, attachments, new ArrayList<>());
        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setIntent("agent");
        response.setCitations(new ArrayList<>());
        response.setSteps(new ArrayList<>());
        response.setWebSources(new ArrayList<>());
        return response;
    }

    public static void persistInterrupted(SessionMemoryService sessionMemoryService,
                                          SessionRepository sessionRepository,
                                          String sessionId, String question, String partialAnswer,
                                          String thinking, Integer thinkingSeconds,
                                          Long thinkingDurationMs,
                                          List<AgentStep> steps, List<SearchHit> searchHits,
                                          boolean replaceLastTurn, List<?> attachments) {
        if (sessionId == null) {
            return;
        }
        boolean hasAnswer = partialAnswer != null && !partialAnswer.isBlank();
        boolean hasSteps = steps != null && !steps.isEmpty();
        boolean hasThinking = thinking != null && !thinking.isBlank();
        boolean hasAssistant = hasAnswer || hasSteps || hasThinking;
        if (replaceLastTurn) {
            sessionMemoryService.removeLastTurn(sessionId);
        }
        sessionMemoryService.addMessage(sessionId, "user", question);
        if (hasAnswer) {
            sessionMemoryService.addMessage(sessionId, "assistant", partialAnswer);
        }
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            int messageCount = sessionRepository.countMessages(sessionId) + (hasAssistant ? 2 : 1);
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);
            if (hasAssistant) {
                sessionRepository.saveMessage(sessionId, "assistant",
                        partialAnswer == null ? "" : partialAnswer,
                        new ArrayList<>(), thinking, thinkingSeconds, thinkingDurationMs,
                        searchHits == null || searchHits.isEmpty() ? null : searchHits,
                        null, normalizeInterruptedSteps(steps));
                sessionRepository.markLastAssistantInterrupted(sessionId);
            }
        } catch (Exception e) {
            log.warn("Failed to persist interrupted agent stream to SQLite: {}", e.getMessage());
        }
    }

    public static List<AgentStep> normalizeInterruptedSteps(List<AgentStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        List<AgentStep> normalized = new ArrayList<>();
        for (AgentStep step : steps) {
            AgentStep copy = snapshot(step);
            if ("running".equals(copy.getStatus())) {
                copy.setStatus("error");
                if (copy.getError() == null || copy.getError().isBlank()) {
                    copy.setError("生成已中断");
                }
                if (copy.getSummary() == null || copy.getSummary().isBlank()) {
                    copy.setSummary("执行中断");
                }
            }
            normalized.add(copy);
        }
        return normalized;
    }

    public static void persistToSqlite(SessionMemoryService sessionMemoryService,
                                       SessionRepository sessionRepository,
                                       String sessionId, String question, String answer,
                                       List<RagResponse.CitationInfo> citations, String thinking,
                                       Integer thinkingSeconds, Long thinkingDurationMs,
                                       List<SearchHit> searchResults,
                                       boolean replaceLastTurn, List<?> attachments, List<AgentStep> steps) {
        if (sessionId == null) {
            return;
        }
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            int messageCount = sessionRepository.countMessages(sessionId) + 2;
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);
            sessionRepository.saveMessage(sessionId, "assistant", answer, citations,
                    thinking, thinkingSeconds, thinkingDurationMs,
                    searchResults == null || searchResults.isEmpty() ? null : searchResults,
                    null,
                    steps == null || steps.isEmpty() ? null : steps);
        } catch (Exception e) {
            log.warn("Failed to persist agent turn to SQLite: {}", e.getMessage());
        }
    }

    public static AgentStep snapshot(AgentStep step) {
        return new AgentStep(step.getStepIndex(), step.getToolCallId(), step.getTool(),
                step.getArgsSummary(), step.getArgs(), step.getStatus(), step.getSummary(),
                step.getHits(),
                step.getHitSources() == null ? null : new ArrayList<>(step.getHitSources()),
                step.getResults() == null ? null : new ArrayList<>(step.getResults()),
                step.getError(), step.getDurationMs(), step.getReasoning(),
                step.getReasoningDurationMs());
    }

    /** A knowledge search event waiting to be emitted in refIndex order after a tool round. */
    public static final class PendingSearchEvent {
        public final String query;
        public final List<SearchHit> hits;
        public final int minRefIndex;

        public PendingSearchEvent(String query, List<SearchHit> hits, int minRefIndex) {
            this.query = query;
            this.hits = hits;
            this.minRefIndex = minRefIndex;
        }
    }
}
