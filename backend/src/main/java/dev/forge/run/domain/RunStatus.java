package dev.forge.run.domain;

public enum RunStatus {
    PENDING,
    ANALYZING,
    BUILDING,
    TESTING,
    REPAIRING,
    PACKAGING,
    DEPLOYING,
    VERIFYING,
    ROLLING_BACK,
    WAITING_APPROVAL,
    SUCCEEDED,
    FAILED,
    ROLLED_BACK,
    CANCELLED;

    public boolean isTerminal() {
        return switch (this) {
            case SUCCEEDED, FAILED, ROLLED_BACK, CANCELLED -> true;
            default -> false;
        };
    }

    /** True while an agent is working on the run. */
    public boolean isStep() {
        return !isTerminal() && this != PENDING && this != WAITING_APPROVAL;
    }
}
