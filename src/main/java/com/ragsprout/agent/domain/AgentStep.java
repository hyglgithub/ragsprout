package com.ragsprout.agent.domain;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Agent 执行过程中的一步工具调用，用于 SSE step 事件、done.steps 与刷新后恢复。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentStep {
    private int stepIndex;
    private String toolCallId;
    private String tool;
    /** 参数摘要，例如查询词 / 文档名 / URL */
    private String argsSummary;
    /** 解析后的参数对象（用于展开查看） */
    private Map<String, Object> args;
    /** running / success / error */
    private String status;
    /** 结果摘要，例如“命中 5 条切片” */
    private String summary;
    /** 知识库检索命中数 */
    private Integer hits;
    /** 知识库命中前几条来源名（仅名称，不保存长正文） */
    private List<String> hitSources;
    /** 网页结果（web_search / fetch_url 步骤携带，供前端来源卡片展示） */
    private List<WebSource> results;
    private String error;
    private Long durationMs;
    /** 中间规划轮次的推理内容（刷新后时间线按 reasoningDurationMs 还原到该步骤之前） */
    private String reasoning;
    /** 中间规划轮次思考耗时（毫秒），用于刷新后与流式时间线一致展示 */
    private Long reasoningDurationMs;
}
