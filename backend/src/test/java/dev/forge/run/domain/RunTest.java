package dev.forge.run.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class RunTest {

    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final int MAX_REPAIRS = 2;

    @Test
    void pipelineRunVisitsEveryStepInOrder() {
        List<RunStatus> visited = Stream.iterate(Run.pipeline(ID).start(), Run::completeStep)
                .limit(7)
                .map(Run::status)
                .toList();

        assertThat(visited).containsExactly(
                RunStatus.ANALYZING,
                RunStatus.BUILDING,
                RunStatus.TESTING,
                RunStatus.PACKAGING,
                RunStatus.DEPLOYING,
                RunStatus.VERIFYING,
                RunStatus.SUCCEEDED);
    }

    @Test
    void recoveryRunGoesStraightToRollback() {
        Run run = Run.recovery(ID).start();

        assertThat(run.status()).isEqualTo(RunStatus.ROLLING_BACK);
        assertThat(run.completeStep().status()).isEqualTo(RunStatus.ROLLED_BACK);
    }

    @Test
    void transitionsLeaveTheOriginalRunUnchanged() {
        Run pending = Run.pipeline(ID);

        pending.start();

        assertThat(pending.status()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void cannotStartTwice() {
        Run started = Run.pipeline(ID).start();

        assertThatThrownBy(started::start)
                .isInstanceOf(IllegalRunTransitionException.class)
                .hasMessage("Cannot start a run in status ANALYZING");
    }

    @Test
    void pendingRunHasNoStepToComplete() {
        assertRefused(RunStatus.PENDING, Run::completeStep);
        assertRefused(RunStatus.PENDING, Run::awaitApproval);
    }

    @Nested
    class Repair {

        @ParameterizedTest
        @EnumSource(names = {"BUILDING", "TESTING"})
        void rebuildsAfterRepair(RunStatus failedStep) {
            Run repairing = runIn(failedStep).repair("compilation error", MAX_REPAIRS);

            assertThat(repairing.status()).isEqualTo(RunStatus.REPAIRING);
            assertThat(repairing.repairAttempts()).isEqualTo(1);
            assertThat(repairing.completeStep().status()).isEqualTo(RunStatus.BUILDING);
        }

        @Test
        void failsOnceAttemptsAreExhausted() {
            Run run = runIn(RunStatus.BUILDING);
            for (int i = 0; i < MAX_REPAIRS; i++) {
                run = run.repair("compilation error", MAX_REPAIRS).completeStep();
            }

            Run exhausted = run.repair("compilation error", MAX_REPAIRS);

            assertThat(exhausted.status()).isEqualTo(RunStatus.FAILED);
            assertThat(exhausted.repairAttempts()).isEqualTo(MAX_REPAIRS);
            assertThat(exhausted.failureReason()).isEqualTo("compilation error");
        }

        @ParameterizedTest
        @EnumSource(names = {"BUILDING", "TESTING"}, mode = Mode.EXCLUDE)
        void isOnlyPossibleForBuildAndTestFailures(RunStatus status) {
            assertRefused(status, run -> run.repair("compilation error", MAX_REPAIRS));
        }
    }

    @Nested
    class Failure {

        @ParameterizedTest
        @EnumSource(names = {
            "PENDING", "ANALYZING", "BUILDING", "TESTING", "REPAIRING", "PACKAGING", "ROLLING_BACK"
        })
        void endsTheRun(RunStatus status) {
            Run failed = runIn(status).fail("docker unavailable");

            assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
            assertThat(failed.failureReason()).isEqualTo("docker unavailable");
        }

        @ParameterizedTest
        @EnumSource(names = {"DEPLOYING", "VERIFYING"})
        void rollsBackOnceDeploymentHasStarted(RunStatus status) {
            Run rollingBack = runIn(status).fail("unhealthy");

            assertThat(rollingBack.status()).isEqualTo(RunStatus.ROLLING_BACK);

            Run rolledBack = rollingBack.completeStep();
            assertThat(rolledBack.status()).isEqualTo(RunStatus.ROLLED_BACK);
            assertThat(rolledBack.failureReason()).isEqualTo("unhealthy");
        }

        @Test
        void keepsTheOriginalReasonWhenTheRollbackAlsoFails() {
            Run failed = runIn(RunStatus.DEPLOYING).fail("port in use").fail("no healthy release");

            assertThat(failed.failureReason()).isEqualTo("port in use; no healthy release");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", " "})
        void needsAReason(String reason) {
            Run run = runIn(RunStatus.BUILDING);

            assertThatIllegalArgumentException().isThrownBy(() -> run.fail(reason));
            assertThatIllegalArgumentException().isThrownBy(() -> run.repair(reason, MAX_REPAIRS));
        }
    }

    @Nested
    class Approval {

        @ParameterizedTest
        @EnumSource(names = {
            "ANALYZING", "BUILDING", "TESTING", "REPAIRING", "PACKAGING", "DEPLOYING", "VERIFYING", "ROLLING_BACK"
        })
        void returnsToTheInterruptedStep(RunStatus status) {
            Run interrupted = runIn(status);

            Run waiting = interrupted.awaitApproval();

            assertThat(waiting.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
            assertThat(waiting.approve()).isEqualTo(interrupted);
        }

        @Test
        void keepsRepairCountCancellationAndReason() {
            Run repaired = new Run(ID, RunKind.PIPELINE, RunStatus.BUILDING, null, 1, false, null);
            Run cancelled = new Run(ID, RunKind.PIPELINE, RunStatus.ROLLING_BACK, null, 1, true, "unhealthy");

            assertThat(repaired.awaitApproval().approve()).isEqualTo(repaired);
            assertThat(cancelled.awaitApproval().approve()).isEqualTo(cancelled);
        }

        @Test
        void rejectionFailsTheRun() {
            Run rejected = runIn(RunStatus.REPAIRING).awaitApproval().reject("patch deletes tests");

            assertThat(rejected.status()).isEqualTo(RunStatus.FAILED);
            assertThat(rejected.failureReason()).isEqualTo("patch deletes tests");
        }

        @Test
        void rejectionDuringDeploymentRollsBack() {
            Run rejected = runIn(RunStatus.DEPLOYING).awaitApproval().reject("not today");

            assertThat(rejected.status()).isEqualTo(RunStatus.ROLLING_BACK);
        }

        @Test
        void waitingRunCannotSkipTheDecision() {
            assertRefused(RunStatus.WAITING_APPROVAL, Run::completeStep);
            assertRefused(RunStatus.WAITING_APPROVAL, Run::awaitApproval);
            assertRefused(RunStatus.WAITING_APPROVAL, run -> run.fail("docker unavailable"));
        }

        @ParameterizedTest
        @EnumSource(names = "WAITING_APPROVAL", mode = Mode.EXCLUDE)
        void cannotDecideWhenNothingWasAsked(RunStatus status) {
            assertRefused(status, Run::approve);
            assertRefused(status, run -> run.reject("no"));
        }
    }

    @Nested
    class Cancellation {

        @ParameterizedTest
        @EnumSource(names = {"PENDING", "ANALYZING", "BUILDING", "TESTING", "REPAIRING", "PACKAGING"})
        void endsTheRunBeforeDeployment(RunStatus status) {
            assertThat(runIn(status).cancel().status()).isEqualTo(RunStatus.CANCELLED);
        }

        @ParameterizedTest
        @EnumSource(names = {"DEPLOYING", "VERIFYING"})
        void rollsBackFirstOnceDeploymentHasStarted(RunStatus status) {
            Run cancelling = runIn(status).cancel();

            assertThat(cancelling.status()).isEqualTo(RunStatus.ROLLING_BACK);
            assertThat(cancelling.completeStep().status()).isEqualTo(RunStatus.CANCELLED);
        }

        @Test
        void reportsFailureWhenTheRollbackItselfFails() {
            Run failed = runIn(RunStatus.DEPLOYING).cancel().fail("no healthy release");

            assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        }

        @Test
        void isRefusedDuringRollback() {
            assertRefused(RunStatus.ROLLING_BACK, Run::cancel);
        }

        @Test
        void followsTheInterruptedStepWhileWaitingForApproval() {
            assertThat(runIn(RunStatus.BUILDING).awaitApproval().cancel().status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(runIn(RunStatus.DEPLOYING).awaitApproval().cancel().status()).isEqualTo(RunStatus.ROLLING_BACK);

            Run waitingInRollback = runIn(RunStatus.ROLLING_BACK).awaitApproval();
            assertThatThrownBy(waitingInRollback::cancel).isInstanceOf(IllegalRunTransitionException.class);
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"SUCCEEDED", "FAILED", "ROLLED_BACK", "CANCELLED"})
    void finishedRunNeverChanges(RunStatus status) {
        assertThat(status.isTerminal()).isTrue();
        assertRefused(status, Run::start);
        assertRefused(status, Run::completeStep);
        assertRefused(status, run -> run.fail("late failure"));
        assertRefused(status, Run::awaitApproval);
        assertRefused(status, Run::cancel);
    }

    @Test
    void waitingStatusAndResumeStatusMustAgree() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Run(ID, RunKind.PIPELINE, RunStatus.WAITING_APPROVAL, null, 0, false, null));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Run(ID, RunKind.PIPELINE, RunStatus.BUILDING, RunStatus.TESTING, 0, false, null));
    }

    @ParameterizedTest
    @EnumSource(names = {"PENDING", "WAITING_APPROVAL", "SUCCEEDED", "FAILED", "ROLLED_BACK", "CANCELLED"})
    void cannotResumeIntoAStatusThatIsNotAStep(RunStatus resumeStatus) {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Run(ID, RunKind.PIPELINE, RunStatus.WAITING_APPROVAL, resumeStatus, 0, false, null));
    }

    @Test
    void repairAttemptsCannotBeNegative() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new Run(ID, RunKind.PIPELINE, RunStatus.BUILDING, null, -1, false, null));
    }

    private static Run runIn(RunStatus status) {
        RunStatus resumeStatus = status == RunStatus.WAITING_APPROVAL ? RunStatus.BUILDING : null;
        return new Run(ID, RunKind.PIPELINE, status, resumeStatus, 0, false, null);
    }

    private static void assertRefused(RunStatus status, UnaryOperator<Run> event) {
        Run run = runIn(status);
        assertThatThrownBy(() -> event.apply(run)).isInstanceOf(IllegalRunTransitionException.class);
    }
}
