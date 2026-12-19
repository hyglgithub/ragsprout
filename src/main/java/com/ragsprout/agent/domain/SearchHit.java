package com.ragsprout.agent.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 文档检索结果，供前端「智能搜索」面板展示。
 * 一个命中对应一个知识库分段，文档名称 / 上传时间在生成回答前补齐。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SearchHit {

    @Schema(description = "Document ID")
    private String docId;

    @Schema(description = "Milvus chunk ID")
    private String chunkId;

    @Schema(description = "Document display name")
    private String name;

    @Schema(description = "Document source URL")
    private String sourceUrl;

    @Schema(description = "Matched chunk text")
    private String chunkText;

    @Schema(description = "Retrieval score")
    private double score;

    @Schema(description = "Document upload time (SQLite datetime)")
    private String uploadTime;
}
