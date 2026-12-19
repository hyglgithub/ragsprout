package com.ragsprout.agent.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

@Data
@NoArgsConstructor
public class RagResponse {
    @Schema(description = "The generated answer text")
    private String answer;
    @Schema(description = "Session ID for conversation tracking")
    private String sessionId;
    @Schema(description = "List of source citations referenced in the answer")
    private List<CitationInfo> citations;
    @Schema(description = "Token usage of the streaming response, when reported by the model")
    private StreamUsage usage;
    @Schema(description = "Intent route chosen by the pipeline (knowledge/tool/chitchat/clarification/agent)")
    private String intent;
    @Schema(description = "Agent execution steps (tool calls) for the agent pipeline")
    private List<AgentStep> steps;
    @Schema(description = "Web sources collected from web_search / fetch_url steps (not part of knowledge citations)")
    private List<WebSource> webSources;

    @Data
    @NoArgsConstructor
    public static class CitationInfo {
        @Schema(description = "Citation index number", example = "1")
        private Integer index;
        @Schema(description = "Source document name")
        private String source;
        @Schema(description = "URL to the source document")
        private String sourceUrl;
        @Schema(description = "The referenced chunk text")
        private String chunkContent;
    }
}
