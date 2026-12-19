package dev.pi.agent.harness.compaction;

/** Port of harness BranchSummaryError. */
public final class BranchSummaryError extends RuntimeException {

    public final String code;

    public BranchSummaryError(String code, String message) {
        super(message);
        this.code = code;
    }
}
