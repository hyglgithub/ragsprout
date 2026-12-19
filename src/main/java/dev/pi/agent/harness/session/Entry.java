package dev.pi.agent.harness.session;

import dev.pi.ai.Usage;
import dev.pi.agent.AgentMessage;

import java.util.List;

/**
 * Durable session tree entry (port of session/types.ts Entry).
 *
 * <p>{@code seq}, {@code parentId}, and {@code timestamp} are
 * storage-assigned. A {@code ProvisionedEntry} in the TS original omits
 * those three fields; this Java port uses the same {@link Entry} records for
 * provisioned targets with {@code parentId=null}, {@code seq=0}, and
 * {@code timestamp=0}, and compares payloads via
 * {@link LaneReducer#matchesProvisionedEntry}.</p>
 */
public sealed interface Entry {

    String id();

    long seq();

    String parentId();

    long timestamp();

    String type();

    record MessageEntry(String id, long seq, String parentId, long timestamp,
            AgentMessage message, boolean terminate) implements Entry {
        @Override
        public String type() {
            return "message";
        }
    }

    record ModelChangeEntry(String id, long seq, String parentId, long timestamp,
            String provider, String modelId) implements Entry {
        @Override
        public String type() {
            return "model_change";
        }
    }

    record ThinkingLevelEntry(String id, long seq, String parentId, long timestamp,
            String thinkingLevel) implements Entry {
        @Override
        public String type() {
            return "thinking_level_change";
        }
    }

    record ActiveToolsEntry(String id, long seq, String parentId, long timestamp,
            List<String> activeToolNames) implements Entry {
        @Override
        public String type() {
            return "active_tools_change";
        }
    }

    record CompactionEntry(String id, long seq, String parentId, long timestamp,
            String summary, List<AgentMessage> retainedTail, long tokensBefore,
            Object details, Usage usage) implements Entry {
        @Override
        public String type() {
            return "compaction";
        }
    }

    record BranchSummaryEntry(String id, long seq, String parentId, long timestamp,
            String fromId, String summary, Object details, Usage usage) implements Entry {
        @Override
        public String type() {
            return "branch_summary";
        }
    }

    record CustomEntry(String id, long seq, String parentId, long timestamp,
            String customType, Object data) implements Entry {
        @Override
        public String type() {
            return "custom";
        }
    }
}
