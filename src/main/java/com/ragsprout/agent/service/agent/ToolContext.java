package com.ragsprout.agent.service.agent;

import lombok.Getter;

import java.util.List;

/**
 * 单次请求的工具执行上下文（按请求隔离，避免全局可变状态导致并发串扰）。
 */
@Getter
public class ToolContext {

    private final String originalQuestion;
    private final List<String> docIds;
    private final boolean webSearchEnabled;
    private final SourceRegistry sourceRegistry;

    public ToolContext(String originalQuestion, List<String> docIds,
                       boolean webSearchEnabled, SourceRegistry sourceRegistry) {
        this.originalQuestion = originalQuestion;
        this.docIds = docIds == null ? List.of() : List.copyOf(docIds);
        this.webSearchEnabled = webSearchEnabled;
        this.sourceRegistry = sourceRegistry;
    }
}
