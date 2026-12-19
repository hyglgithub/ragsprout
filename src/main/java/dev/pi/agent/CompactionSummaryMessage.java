package dev.pi.agent;

/** Compaction summary replacing the pruned conversation prefix. */
public record CompactionSummaryMessage(String summary, long tokensBefore, long timestamp) implements AgentMessage {
}
