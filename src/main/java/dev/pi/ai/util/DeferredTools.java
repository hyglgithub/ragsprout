package dev.pi.ai.util;

import dev.pi.ai.AssistantMessage;
import dev.pi.ai.Context;
import dev.pi.ai.Message;
import dev.pi.ai.Tool;
import dev.pi.ai.ToolCall;
import dev.pi.ai.ToolResultMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Port of pi-ai {@code utils/deferred-tools.ts}.
 *
 * <p>Provider-native deferred/additional tools load tool definitions from the
 * transcript after a tool result indicates they became available. This utility
 * partitions the current context tools into the immediate prefix and the
 * deferred map so adapters can place the deferred definitions into the
 * provider request at the correct point.</p>
 */
public final class DeferredTools {

    private DeferredTools() {
    }

    public record Split(List<Tool> immediate, Map<String, Tool> deferred) {
    }

    public static Split splitDeferredTools(Context context, boolean enabled) {
        return splitDeferredTools(context, enabled, Function.identity());
    }

    public static Split splitDeferredTools(Context context, boolean enabled, Function<String, String> normalizeName) {
        Map<String, Tool> uniqueTools = new LinkedHashMap<>();
        for (Tool tool : context.tools()) {
            uniqueTools.putIfAbsent(normalizeName.apply(tool.name()), tool);
        }
        if (!enabled) {
            return new Split(List.copyOf(uniqueTools.values()), Map.of());
        }

        Set<String> usedNames = new java.util.LinkedHashSet<>();
        Set<String> deferredNames = new java.util.LinkedHashSet<>();
        for (Message message : context.messages()) {
            if (message instanceof AssistantMessage assistant) {
                for (dev.pi.ai.ContentPart block : assistant.content) {
                    if (block instanceof ToolCall toolCall) {
                        usedNames.add(normalizeName.apply(toolCall.name));
                    }
                }
            } else if (message instanceof ToolResultMessage toolResult) {
                for (String name : toolResult.addedToolNames) {
                    String normalized = normalizeName.apply(name);
                    if (!usedNames.contains(normalized)) {
                        deferredNames.add(normalized);
                    }
                }
            }
        }

        List<Tool> immediate = new java.util.ArrayList<>();
        Map<String, Tool> deferred = new LinkedHashMap<>();
        for (Map.Entry<String, Tool> entry : uniqueTools.entrySet()) {
            if (deferredNames.contains(entry.getKey())) {
                deferred.put(entry.getKey(), entry.getValue());
            } else {
                immediate.add(entry.getValue());
            }
        }
        return new Split(List.copyOf(immediate), Map.copyOf(deferred));
    }
}