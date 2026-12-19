package dev.pi.agent.harness.session.jsonl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pi.agent.AgentMessage;
import dev.pi.agent.BashExecutionMessage;
import dev.pi.agent.BranchSummaryMessage;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.CustomMessage;
import dev.pi.agent.LlmMessage;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.LaneRecord;
import dev.pi.agent.harness.session.SessionMutation;
import dev.pi.ai.AssistantMessage;
import dev.pi.ai.ContentPart;
import dev.pi.ai.DeferredHandle;
import dev.pi.ai.ImageContent;
import dev.pi.ai.Message;
import dev.pi.ai.StopReason;
import dev.pi.ai.TextContent;
import dev.pi.ai.ThinkingContent;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;
import dev.pi.ai.Usage;
import dev.pi.ai.UserMessage;
import dev.pi.ai.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSONL v4 header/mutation codec. This port accepts the same wire shapes as
 * the TS codec and serializes records using Jackson's value-to-tree behavior.
 */
public final class JsonlCodec {

    private JsonlCodec() {
    }

    // ------------------------------------------------------------ header

    public static JsonlTypes.JsonlV4Header parseHeader(String line) {
        JsonNode node = parseObject(line);
        if (!"header".equals(node.path("kind").asText())) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "is not a header");
        }
        if (node.path("version").asInt() != 4) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unsupported session version");
        }
        String parentSessionId = nullableString(node, "parentSessionId");
        String legacyParentSessionPath = nullableString(node, "legacyParentSessionPath");
        if (parentSessionId != null && legacyParentSessionPath != null) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA,
                    "has both parentSessionId and legacyParentSessionPath");
        }
        if (node.has("metadata") && !node.get("metadata").isObject()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid metadata");
        }
        return new JsonlTypes.JsonlV4Header(
                "header",
                4,
                reqString(node, "id"),
                reqTimestamp(node, "createdAt"),
                reqString(node, "cwd"),
                parentSessionId,
                legacyParentSessionPath,
                node.has("metadata") ? Json.toPlainJava(node.get("metadata")) : null);
    }

    public static String encodeHeader(JsonlTypes.JsonlV4Header header) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("kind", "header");
        node.put("version", 4);
        node.put("id", header.id());
        node.put("createdAt", header.createdAt());
        node.put("cwd", header.cwd());
        if (header.parentSessionId() != null) {
            node.put("parentSessionId", header.parentSessionId());
        }
        if (header.legacyParentSessionPath() != null) {
            node.put("legacyParentSessionPath", header.legacyParentSessionPath());
        }
        if (header.metadata() != null) {
            node.set("metadata", Json.MAPPER.valueToTree(header.metadata()));
        }
        return node.toString() + "\n";
    }

    public static JsonlTypes.JsonlSessionMetadata metadataFromHeader(JsonlTypes.JsonlV4Header header,
            String path, long modifiedAt) {
        return new JsonlTypes.JsonlSessionMetadata(
                header.id(), header.createdAt(), header.cwd(), path, modifiedAt, 4,
                header.parentSessionId(), header.legacyParentSessionPath(), header.metadata());
    }

    // ------------------------------------------------------------ mutation

    public static SessionMutation parseMutation(String line) {
        ObjectNode node = parseObject(line);
        long seq = reqSequence(node, "seq");
        String kind = reqString(node, "kind");
        return switch (kind) {
            case "entry" -> parseEntryMutation(node, seq);
            case "record" -> parseRecordMutation(node, seq);
            case "lane" -> new SessionMutation.LaneMutation(seq,
                    reqString(node, "lane"), nullableString(node, "leafId"));
            case "fact" -> parseFactMutation(node, seq);
            default -> throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown mutation kind");
        };
    }

    public static String encodeMutation(SessionMutation mutation) {
        ObjectNode node = switch (mutation) {
            case SessionMutation.EntryMutation entry -> {
                ObjectNode n = encodeEntry(entry.entry());
                n.put("kind", "entry");
                n.put("lane", entry.lane());
                yield n;
            }
            case SessionMutation.RecordMutation record -> {
                ObjectNode n = (ObjectNode) Json.MAPPER.valueToTree(record.record());
                n.put("kind", "record");
                n.put("type", record.record().type());
                if (record.record() instanceof LaneRecord.OperationStarted started) {
                    n.set("intent", encodeIntent(started.intent()));
                }
                if (record.record() instanceof LaneRecord.QueueEnqueued queue) {
                    n.set("target", encodeEntry(queue.target()));
                }
                if (record.record() instanceof LaneRecord.WriteDeferred write) {
                    n.set("target", encodeEntry(write.target()));
                }
                yield n;
            }
            case SessionMutation.LaneMutation lane -> {
                ObjectNode n = Json.MAPPER.createObjectNode();
                n.put("kind", "lane");
                n.put("seq", lane.seq());
                n.put("lane", lane.lane());
                n.put("leafId", lane.leafId());
                yield n;
            }
            case SessionMutation.NameFact fact -> {
                ObjectNode n = Json.MAPPER.createObjectNode();
                n.put("kind", "fact");
                n.put("seq", fact.seq());
                n.put("fact", "name");
                n.put("name", fact.name());
                yield n;
            }
            case SessionMutation.LabelFact fact -> {
                ObjectNode n = Json.MAPPER.createObjectNode();
                n.put("kind", "fact");
                n.put("seq", fact.seq());
                n.put("fact", "label");
                n.put("targetId", fact.targetId());
                n.put("label", fact.label());
                yield n;
            }
        };
        return node.toString() + "\n";
    }

    private static SessionMutation parseEntryMutation(ObjectNode node, long seq) {
        String lane = nullableString(node, "lane");
        Entry entry = decodeEntry(node, seq);
        return new SessionMutation.EntryMutation(lane, entry);
    }

    private static SessionMutation parseRecordMutation(ObjectNode node, long seq) {
        return new SessionMutation.RecordMutation(decodeRecord(node, seq));
    }

    private static SessionMutation parseFactMutation(ObjectNode node, long seq) {
        String fact = reqString(node, "fact");
        if ("name".equals(fact)) {
            if (node.has("name") && !node.get("name").isNull() && !node.get("name").isTextual()) {
                throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid name");
            }
            return new SessionMutation.NameFact(seq, nullableString(node, "name"));
        }
        if ("label".equals(fact)) {
            if (node.has("label") && !node.get("label").isNull() && !node.get("label").isTextual()) {
                throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid label");
            }
            return new SessionMutation.LabelFact(seq, reqString(node, "targetId"), nullableString(node, "label"));
        }
        throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown fact type");
    }

    private static Entry decodeEntry(ObjectNode node, long seq) {
        String id = reqString(node, "id");
        String type = reqString(node, "type");
        String parentId = nullableString(node, "parentId");
        long timestamp = reqTimestamp(node, "timestamp");
        return switch (type) {
            case "message" -> new Entry.MessageEntry(id, seq, parentId, timestamp,
                    decodeAgentMessage(node.get("message")), node.path("terminate").asBoolean(false));
            case "model_change" -> new Entry.ModelChangeEntry(id, seq, parentId, timestamp,
                    reqString(node, "provider"), reqString(node, "modelId"));
            case "thinking_level_change" -> new Entry.ThinkingLevelEntry(id, seq, parentId, timestamp,
                    reqString(node, "thinkingLevel"));
            case "active_tools_change" -> new Entry.ActiveToolsEntry(id, seq, parentId, timestamp,
                    decodeStrings(node.get("activeToolNames")));
            case "compaction" -> new Entry.CompactionEntry(id, seq, parentId, timestamp,
                    reqString(node, "summary"), decodeAgentMessages(node.get("retainedTail")),
                    node.path("tokensBefore").asLong(), plain(node.get("details")), decodeUsage(node.get("usage")));
            case "branch_summary" -> new Entry.BranchSummaryEntry(id, seq, parentId, timestamp,
                    reqString(node, "fromId"), reqString(node, "summary"), plain(node.get("details")),
                    decodeUsage(node.get("usage")));
            case "custom" -> new Entry.CustomEntry(id, seq, parentId, timestamp,
                    reqString(node, "customType"), plain(node.get("data")));
            default -> throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown entry type " + type);
        };
    }

    private static LaneRecord decodeRecord(ObjectNode node, long seq) {
        String id = reqString(node, "id");
        String lane = reqString(node, "lane");
        String type = reqString(node, "type");
        long timestamp = reqTimestamp(node, "timestamp");
        return switch (type) {
            case "operation_started" -> new LaneRecord.OperationStarted(id, seq, lane, timestamp,
                    nullableString(node, "sourceLeafId"), decodeIntent(node.get("intent")));
            case "abort_requested" -> new LaneRecord.AbortRequested(id, seq, lane, timestamp,
                    reqString(node, "runId"));
            case "operation_finished" -> new LaneRecord.OperationFinished(id, seq, lane, timestamp,
                    reqString(node, "runId"), reqString(node, "outcome"), decodeOperationError(node.get("error")));
            case "step_attempt" -> new LaneRecord.StepAttempt(id, seq, lane, timestamp,
                    reqString(node, "runId"), decodeStepKind(node), node.path("attempt").asInt(),
                    reqString(node, "resultEntryId"), decodeCompactionReason(node.get("compactionReason")));
            case "tool_started" -> new LaneRecord.ToolStarted(id, seq, lane, timestamp,
                    reqString(node, "runId"), reqString(node, "assistantEntryId"),
                    node.path("toolIndex").asInt(), reqString(node, "toolCallId"),
                    reqString(node, "toolName"), decodeStringObjectMap(node.get("effectiveArgs")),
                    reqString(node, "resultEntryId"), decodeReplay(node));
            case "queue_enqueued" -> new LaneRecord.QueueEnqueued(id, seq, lane, timestamp,
                    decodeQueueKind(node), nullableString(node, "runId"), decodeEntry((ObjectNode) node.get("target"), seq));
            case "queue_cancelled" -> new LaneRecord.QueueCancelled(id, seq, lane, timestamp,
                    nullableString(node, "runId"), reqString(node, "entryId"));
            case "write_deferred" -> new LaneRecord.WriteDeferred(id, seq, lane, timestamp,
                    reqString(node, "runId"), decodeEntry((ObjectNode) node.get("target"), seq));
            case "usage" -> new LaneRecord.UsageRecord(id, seq, lane, timestamp,
                    decodeUsage(node.get("usage")), decodeUsageCause(node), nullableString(node, "runId"),
                    nullableString(node, "entryId"), nullableString(node, "toolCallId"),
                    node.path("attempt").asInt(), nullableString(node, "stopReason"), plain(node.get("details")));
            default -> throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown record type " + type);
        };
    }

    private static LaneRecord.OperationIntent decodeIntent(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid intent");
        }
        String kind = reqString(node, "kind");
        return switch (kind) {
            case "run" -> new LaneRecord.OperationIntent.Run(
                    decodeAgentMessages(node.get("originalPrompt")),
                    decodeEntries(node.get("initialMessages")),
                    nullableString(node, "systemPromptOverride"),
                    decodeStringObjectMap(node.get("resumeData")));
            case "compaction" -> new LaneRecord.OperationIntent.Compaction(
                    nullableString(node, "customInstructions"), reqString(node, "resultEntryId"));
            case "navigation" -> new LaneRecord.OperationIntent.Navigation(
                    nullableString(node, "targetId"), node.path("summarize").asBoolean(),
                    nullableString(node, "customInstructions"), nullableString(node, "label"),
                    nullableString(node, "summaryEntryId"));
            default -> throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown operation kind " + kind);
        };
    }

    private static ObjectNode encodeIntent(LaneRecord.OperationIntent intent) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        switch (intent) {
            case LaneRecord.OperationIntent.Run run -> {
                node.put("kind", "run");
                node.set("originalPrompt", Json.MAPPER.valueToTree(run.originalPrompt()));
                node.set("initialMessages", encodeEntries(run.initialMessages()));
                if (run.systemPromptOverride() != null) {
                    node.put("systemPromptOverride", run.systemPromptOverride());
                }
                node.set("resumeData", Json.MAPPER.valueToTree(run.resumeData() == null ? Map.of() : run.resumeData()));
            }
            case LaneRecord.OperationIntent.Compaction compaction -> {
                node.put("kind", "compaction");
                if (compaction.customInstructions() != null) {
                    node.put("customInstructions", compaction.customInstructions());
                }
                node.put("resultEntryId", compaction.resultEntryId());
            }
            case LaneRecord.OperationIntent.Navigation navigation -> {
                node.put("kind", "navigation");
                node.put("targetId", navigation.targetId());
                node.put("summarize", navigation.summarize());
                if (navigation.customInstructions() != null) {
                    node.put("customInstructions", navigation.customInstructions());
                }
                if (navigation.label() != null) {
                    node.put("label", navigation.label());
                }
                if (navigation.summaryEntryId() != null) {
                    node.put("summaryEntryId", navigation.summaryEntryId());
                }
            }
        }
        return node;
    }

    private static ObjectNode encodeEntry(Entry entry) {
        ObjectNode node = (ObjectNode) Json.MAPPER.valueToTree(entry);
        node.put("type", entry.type());
        return node;
    }

    private static ArrayNode encodeEntries(List<Entry> entries) {
        ArrayNode array = Json.MAPPER.createArrayNode();
        for (Entry entry : entries) {
            array.add(encodeEntry(entry));
        }
        return array;
    }

    private static List<Entry> decodeEntries(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<Entry> result = new ArrayList<>();
        for (JsonNode item : node) {
            result.add(decodeEntry((ObjectNode) item, 0));
        }
        return result;
    }

    private static List<AgentMessage> decodeAgentMessages(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<AgentMessage> result = new ArrayList<>();
        for (JsonNode item : node) {
            result.add(decodeAgentMessage(item));
        }
        return result;
    }

    private static AgentMessage decodeAgentMessage(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has missing message");
        }
        if (node.has("message")) {
            return new LlmMessage(decodeMessage(node.get("message")));
        }
        if (node.has("customType")) {
            return new CustomMessage(
                    reqString(node, "customType"), plain(node.get("content")),
                    node.path("display").asBoolean(), plain(node.get("details")),
                    node.path("timestamp").asLong());
        }
        if (node.has("command")) {
            return new BashExecutionMessage(
                    reqString(node, "command"), nullableString(node, "output"),
                    node.has("exitCode") && !node.get("exitCode").isNull() ? node.get("exitCode").asInt() : null,
                    node.path("cancelled").asBoolean(), node.path("truncated").asBoolean(),
                    nullableString(node, "fullOutputPath"), node.path("timestamp").asLong(),
                    node.path("excludeFromContext").asBoolean(false));
        }
        if (node.has("fromId")) {
            return new BranchSummaryMessage(reqString(node, "summary"), reqString(node, "fromId"),
                    node.path("timestamp").asLong());
        }
        if (node.has("tokensBefore")) {
            return new CompactionSummaryMessage(reqString(node, "summary"),
                    node.path("tokensBefore").asLong(), node.path("timestamp").asLong());
        }
        return new LlmMessage(decodeMessage(node));
    }

    private static Message decodeMessage(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has missing message");
        }
        if (node.has("toolCallId") || node.has("toolName")) {
            return new ToolResultMessage(
                    reqString(node, "toolCallId"), reqString(node, "toolName"),
                    decodeContent(node.get("content")), plain(node.get("details")),
                    decodeUsage(node.get("usage")), decodeStrings(node.get("addedToolNames")),
                    node.path("isError").asBoolean(), node.path("timestamp").asLong());
        }
        if (node.has("stopReason") || node.has("api") || node.has("provider")) {
            AssistantMessage message = new AssistantMessage(
                    nullableString(node, "api"), nullableString(node, "provider"),
                    nullableString(node, "model"), node.path("timestamp").asLong());
            message.responseModel = nullableString(node, "responseModel");
            message.responseId = nullableString(node, "responseId");
            for (ContentPart part : decodeContent(node.get("content"))) {
                message.content.add(part);
            }
            message.usage = decodeUsage(node.get("usage"));
            String stopReason = reqString(node, "stopReason");
            message.stopReason = parseStopReason(stopReason);
            message.errorMessage = nullableString(node, "errorMessage");
            message.rawStopReason = nullableString(node, "rawStopReason");
            if (node.has("endTurn") && !node.get("endTurn").isNull()) {
                message.endTurn = node.get("endTurn").asBoolean();
            }
            if (node.has("deferred") && !node.get("deferred").isNull()) {
                message.deferred = decodeDeferredHandle(node.get("deferred"));
            }
            return message;
        }
        long timestamp = node.has("timestamp") ? node.path("timestamp").asLong() : 0;
        if (node.has("content") && node.get("content").isTextual()) {
            return UserMessage.of(node.get("content").asText());
        }
        List<ContentPart> content = decodeContent(node.get("content"));
        return new UserMessage(content, timestamp);
    }

    private static DeferredHandle decodeDeferredHandle(JsonNode node) {
        return new DeferredHandle(
                nullableString(node, "provider"), nullableString(node, "modelId"),
                nullableString(node, "api"), reqString(node, "id"),
                node.has("expiresAt") && !node.get("expiresAt").isNull() ? node.get("expiresAt").asLong() : null,
                node.has("pollAfterMs") && !node.get("pollAfterMs").isNull() ? node.get("pollAfterMs").asLong() : null,
                plain(node.get("data")));
    }

    private static List<ContentPart> decodeContent(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isTextual()) {
            return List.of(new TextContent(node.asText()));
        }
        if (!node.isArray()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid content");
        }
        List<ContentPart> result = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isTextual()) {
                result.add(new TextContent(item.asText()));
            } else if (item.has("name") && item.has("arguments")) {
                ToolCall call = new ToolCall();
                call.id = nullableString(item, "id");
                call.name = reqString(item, "name");
                call.arguments = decodeStringObjectMap(item.get("arguments"));
                call.thoughtSignature = nullableString(item, "thoughtSignature");
                call.namespace = nullableString(item, "namespace");
                result.add(call);
            } else if (item.has("data") && item.has("mimeType")) {
                result.add(new ImageContent(reqString(item, "data"), reqString(item, "mimeType")));
            } else if (item.has("thinking")) {
                result.add(new ThinkingContent(reqString(item, "thinking"), nullableString(item, "signature"),
                        item.path("redacted").asBoolean(false)));
            } else if (item.has("text")) {
                result.add(new TextContent(reqString(item, "text")));
            } else {
                throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has unknown content block");
            }
        }
        return result;
    }

    private static Usage decodeUsage(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        Usage usage = new Usage();
        usage.input = node.path("input").asLong();
        usage.output = node.path("output").asLong();
        usage.cacheRead = node.path("cacheRead").asLong();
        usage.cacheWrite = node.path("cacheWrite").asLong();
        if (node.has("cacheWrite1h") && !node.get("cacheWrite1h").isNull()) {
            usage.cacheWrite1h = node.get("cacheWrite1h").asLong();
        }
        if (node.has("reasoning") && !node.get("reasoning").isNull()) {
            usage.reasoning = node.get("reasoning").asLong();
        }
        usage.totalTokens = node.path("totalTokens").asLong();
        JsonNode cost = node.get("cost");
        if (cost != null && cost.isObject()) {
            usage.cost.input = cost.path("input").asDouble();
            usage.cost.output = cost.path("output").asDouble();
            usage.cost.cacheRead = cost.path("cacheRead").asDouble();
            usage.cost.cacheWrite = cost.path("cacheWrite").asDouble();
            usage.cost.total = cost.path("total").asDouble();
        }
        return usage;
    }

    private static LaneRecord.OperationError decodeOperationError(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new LaneRecord.OperationError(reqString(node, "code"), reqString(node, "message"));
    }

    private static LaneRecord.StepKind decodeStepKind(JsonNode node) {
        return parseEnum(LaneRecord.StepKind.class, reqString(node, "step"), "step");
    }

    private static StopReason parseStopReason(String value) {
        try {
            return StopReason.fromWire(value);
        } catch (IllegalArgumentException e) {
            try {
                return StopReason.valueOf(value);
            } catch (IllegalArgumentException ignored) {
                throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid stopReason " + value);
            }
        }
    }

    private static LaneRecord.CompactionReason decodeCompactionReason(JsonNode node) {
        return node == null || node.isNull() ? null
                : parseEnum(LaneRecord.CompactionReason.class, node.asText(), "compactionReason");
    }

    private static LaneRecord.QueueKind decodeQueueKind(JsonNode node) {
        return parseEnum(LaneRecord.QueueKind.class, reqString(node, "queue"), "queue");
    }

    private static LaneRecord.Replay decodeReplay(JsonNode node) {
        return parseEnum(LaneRecord.Replay.class, reqString(node, "replay"), "replay");
    }

    private static LaneRecord.UsageCause decodeUsageCause(JsonNode node) {
        return parseEnum(LaneRecord.UsageCause.class, reqString(node, "cause"), "cause");
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, String field) {
        String normalized = value.replace('-', '_').toUpperCase();
        try {
            return Enum.valueOf(type, normalized);
        } catch (IllegalArgumentException e) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid " + field + " " + value);
        }
    }

    private static List<String> decodeStrings(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : node) {
            result.add(item.asText());
        }
        return result;
    }

    private static Map<String, Object> decodeStringObjectMap(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), Json.toPlainJava(entry.getValue())));
        return result;
    }

    private static Object plain(JsonNode node) {
        return node == null || node.isNull() ? null : Json.toPlainJava(node);
    }

    private static String nullableString(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid " + field);
        }
        return value.asText();
    }

    private static String reqString(JsonNode node, String field) {
        String value = nullableString(node, field);
        if (value == null) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid " + field);
        }
        return value;
    }

    private static long reqSequence(JsonNode node, String field) {
        if (!node.path(field).isIntegralNumber() || node.path(field).longValue() <= 0) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid seq");
        }
        return node.path(field).longValue();
    }

    private static long reqTimestamp(JsonNode node, String field) {
        if (!node.path(field).isIntegralNumber() || node.path(field).longValue() < 0) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "has invalid timestamp");
        }
        return node.path(field).longValue();
    }

    private static ObjectNode parseObject(String line) {
        JsonNode node;
        try {
            node = Json.MAPPER.readTree(line);
        } catch (Exception e) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SYNTAX, "is not valid JSON", e);
        }
        if (node == null || !node.isObject()) {
            throw new JsonlDecodeError(JsonlDecodeError.Kind.SCHEMA, "is not a JSON object");
        }
        return (ObjectNode) node;
    }
}
