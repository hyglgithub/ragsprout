package dev.pi.agent.harness.compaction;

/** Port of harness CompactionError. */
public final class CompactionError extends RuntimeException {

    public final String code;

    public CompactionError(String code, String message) {
        super(message);
        this.code = code;
    }
}
