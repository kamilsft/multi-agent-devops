package dev.forge.run.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * One execution of the pipeline, or of a recovery. Callers report what happened and the run decides which status
 * follows, so an illegal jump cannot be requested. Every event returns a new instance.
 */
public record Run(
        UUID id,
        RunKind kind,
        RunStatus status,
        RunStatus resumeStatus,
        int repairAttempts,
        boolean cancelRequested,
        String failureReason) {

    public Run {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(status, "status");
        if ((status == RunStatus.WAITING_APPROVAL) != (resumeStatus != null)) {
            throw new IllegalArgumentException("resumeStatus must be set exactly when a run is waiting for approval");
        }
        if (resumeStatus != null && !resumeStatus.isStep()) {
            throw new IllegalArgumentException("Cannot resume into status " + resumeStatus);
        }
        if (repairAttempts < 0) {
            throw new IllegalArgumentException("repairAttempts must not be negative");
        }
    }

    public static Run pipeline(UUID id) {
        return new Run(id, RunKind.PIPELINE, RunStatus.PENDING, null, 0, false, null);
    }

    public static Run recovery(UUID id) {
        return new Run(id, RunKind.RECOVERY, RunStatus.PENDING, null, 0, false, null);
    }

    public Run start() {
        if (status != RunStatus.PENDING) {
            throw refused("start");
        }
        return moveTo(kind == RunKind.RECOVERY ? RunStatus.ROLLING_BACK : RunStatus.ANALYZING);
    }

    public Run completeStep() {
        return moveTo(switch (status) {
            case ANALYZING, REPAIRING -> RunStatus.BUILDING;
            case BUILDING -> RunStatus.TESTING;
            case TESTING -> RunStatus.PACKAGING;
            case PACKAGING -> RunStatus.DEPLOYING;
            case DEPLOYING -> RunStatus.VERIFYING;
            case VERIFYING -> RunStatus.SUCCEEDED;
            case ROLLING_BACK -> cancelRequested ? RunStatus.CANCELLED : RunStatus.ROLLED_BACK;
            case PENDING, WAITING_APPROVAL, SUCCEEDED, FAILED, ROLLED_BACK, CANCELLED ->
                    throw refused("complete a step of");
        });
    }

    /** Reports a build or test failure that a code change might fix. Fails the run once attempts are used up. */
    public Run repair(String reason, int maxAttempts) {
        if (status != RunStatus.BUILDING && status != RunStatus.TESTING) {
            throw refused("repair");
        }
        requireReason(reason);
        if (repairAttempts >= maxAttempts) {
            return fail(reason);
        }
        return new Run(id, kind, RunStatus.REPAIRING, null, repairAttempts + 1, cancelRequested, null);
    }

    /** Reports a failure that repair cannot fix, such as a denied action or unavailable infrastructure. */
    public Run fail(String reason) {
        if (status.isTerminal() || status == RunStatus.WAITING_APPROVAL) {
            throw refused("fail");
        }
        requireReason(reason);
        RunStatus next = deploymentStarted() ? RunStatus.ROLLING_BACK : RunStatus.FAILED;
        String reasons = failureReason == null ? reason : failureReason + "; " + reason;
        return new Run(id, kind, next, null, repairAttempts, cancelRequested, reasons);
    }

    public Run awaitApproval() {
        if (!status.isStep()) {
            throw refused("await approval for");
        }
        return new Run(id, kind, RunStatus.WAITING_APPROVAL, status, repairAttempts, cancelRequested, failureReason);
    }

    public Run approve() {
        return resume("approve");
    }

    /** Also used when an approval expires. */
    public Run reject(String reason) {
        return resume("reject").fail(reason);
    }

    public Run cancel() {
        if (status == RunStatus.WAITING_APPROVAL) {
            return resume("cancel").cancel();
        }
        if (status.isTerminal() || status == RunStatus.ROLLING_BACK) {
            throw refused("cancel");
        }
        RunStatus next = deploymentStarted() ? RunStatus.ROLLING_BACK : RunStatus.CANCELLED;
        return new Run(id, kind, next, null, repairAttempts, true, failureReason);
    }

    private Run resume(String event) {
        if (status != RunStatus.WAITING_APPROVAL) {
            throw refused(event);
        }
        return moveTo(resumeStatus);
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A failure needs a reason");
        }
    }

    private boolean deploymentStarted() {
        return status == RunStatus.DEPLOYING || status == RunStatus.VERIFYING;
    }

    private Run moveTo(RunStatus next) {
        return new Run(id, kind, next, null, repairAttempts, cancelRequested, failureReason);
    }

    private IllegalRunTransitionException refused(String event) {
        return new IllegalRunTransitionException(event, status);
    }
}
