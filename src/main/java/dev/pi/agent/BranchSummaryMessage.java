package dev.pi.agent;

/** Summary of an abandoned branch the conversation navigated back from. */
public record BranchSummaryMessage(String summary, String fromId, long timestamp) implements AgentMessage {
}
