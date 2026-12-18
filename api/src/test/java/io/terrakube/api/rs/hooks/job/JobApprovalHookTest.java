package io.terrakube.api.rs.hooks.job;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.execution.JobRightForbiddenException;
import io.terrakube.api.plugin.execution.JobRunRights;
import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.policy.PolicyBlocksApprovalException;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.security.audit.JobApprovalService;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JobApprovalHookTest {

    @Mock
    JobApprovalService jobApprovalService;
    @Mock
    PolicyApprovalGuard policyApprovalGuard;
    @Mock
    TclService tclService;
    @Mock
    JobRunRights rights;
    @Mock
    RequestScope scope;

    private JobApprovalHook hook;
    private Job job;

    @BeforeEach
    void setUp() {
        hook = new JobApprovalHook(jobApprovalService, policyApprovalGuard, tclService, rights,
                org.mockito.Mockito.mock(io.terrakube.api.plugin.execution.JobCreationWriter.class));
        job = new Job();
        job.setId(7);
        org.mockito.Mockito.lenient().when(tclService.templateDestroys(any())).thenReturn(TclService.Destroys.NO);
    }

    private Optional<ChangeSpec> statusChange(JobStatus from, JobStatus to) {
        return Optional.of(new ChangeSpec(null, "status", from, to));
    }

    private JwtAuthenticationToken principal() {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "none").subject("user").build();
        JwtAuthenticationToken token = new JwtAuthenticationToken(jwt);
        when(scope.getUser()).thenReturn(new User(token));
        return token;
    }

    @Test
    void recordsTheApprovalWhenNothingBlocksIt() {
        JwtAuthenticationToken token = principal();
        when(policyApprovalGuard.blockingReason(job)).thenReturn(Optional.empty());

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                statusChange(JobStatus.waitingApproval, JobStatus.approved));

        verify(jobApprovalService).recordApproval(job, token);
    }

    @Test
    void refusesToApproveARunThatDestroysWhenTheTeamMayNeverDestroy() {
        principal();
        io.terrakube.api.rs.workspace.Workspace workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setName("prod");
        job.setWorkspace(workspace);
        when(tclService.templateDestroys(any())).thenReturn(TclService.Destroys.AFTER_APPROVAL);
        when(rights.canDestroy(any(), any())).thenReturn(false);

        JobRightForbiddenException thrown = assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        assertEquals(403, thrown.getStatus());
        verify(jobApprovalService, never()).recordApproval(any(), any());
        verifyNoInteractions(policyApprovalGuard);
    }

    @Test
    void approvesARunThatDestroysWhenTheTeamMayDestroy() {
        JwtAuthenticationToken token = principal();
        when(tclService.templateDestroys(any())).thenReturn(TclService.Destroys.AFTER_APPROVAL);
        when(rights.canDestroy(any(), any())).thenReturn(true);
        when(policyApprovalGuard.blockingReason(job)).thenReturn(Optional.empty());

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                statusChange(JobStatus.waitingApproval, JobStatus.approved));

        verify(jobApprovalService).recordApproval(job, token);
    }

    @Test
    void refusesTheApprovalWithAConflictWhilePolicyBlocksIt() {
        principal();
        when(policyApprovalGuard.blockingReason(job)).thenReturn(Optional.of("Job 7 cannot be approved: reason"));

        PolicyBlocksApprovalException thrown = assertThrows(PolicyBlocksApprovalException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        assertEquals(409, thrown.getStatus());
        verify(jobApprovalService, never()).recordApproval(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"pending", "queue", "running", "completed", "failed", "approved"})
    void refusesAnApprovalFromAnyStatusButWaitingForApproval(JobStatus from) {
        principal();
        PolicyBlocksApprovalException thrown = assertThrows(PolicyBlocksApprovalException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(from, JobStatus.approved)));

        assertEquals(409, thrown.getStatus());
        verify(jobApprovalService, never()).recordApproval(any(), any());
        verifyNoInteractions(policyApprovalGuard);
    }

    @Test
    void refusesAJobThatIsCreatedAsApproved() {
        job.setStatus(JobStatus.approved);

        PolicyBlocksApprovalException thrown = assertThrows(PolicyBlocksApprovalException.class,
                () -> hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, job, scope, Optional.empty()));

        assertEquals(409, thrown.getStatus());
        assertEquals("A job cannot be created as approved: it is approved while it waits for approval.",
                thrown.getMessage());
        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"waitingApproval", "queue", "running", "completed", "failed", "cancelled", "rejected", "notExecuted"})
    void refusesAJobCreatedWithAnyNonPendingStatus(JobStatus status) {
        job.setStatus(status);

        PolicyBlocksApprovalException thrown = assertThrows(PolicyBlocksApprovalException.class,
                () -> hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, job, scope, Optional.empty()));

        assertEquals(409, thrown.getStatus());
        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void refusesAJobCreatedWithNullStatus() {
        job.setStatus(null);

        PolicyBlocksApprovalException thrown = assertThrows(PolicyBlocksApprovalException.class,
                () -> hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, job, scope, Optional.empty()));

        assertEquals(409, thrown.getStatus());
        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void aJobCreatedAsPendingIsLeftAlone() {
        job.setStatus(JobStatus.pending);

        hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, job, scope, Optional.empty());

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"cancelled"}, mode = EnumSource.Mode.EXCLUDE)
    void refusesToMoveACancelledJobToAnyOtherStatus(JobStatus to) {
        JobCancelledException thrown = assertThrows(JobCancelledException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.cancelled, to)));

        assertEquals(409, thrown.getStatus());
        verifyNoInteractions(jobApprovalService);
    }

    @Test
    void otherTransitionsAreNotChecked() {
        principal();
        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                statusChange(JobStatus.waitingApproval, JobStatus.rejected));
        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                statusChange(JobStatus.pending, JobStatus.running));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void aDestroyOfAWorkspaceThatIsGoneIsRefusedWithAMessageNotAServerError() {
        principal();
        job.setWorkspace(null);
        when(tclService.templateDestroys(any())).thenReturn(TclService.Destroys.AFTER_APPROVAL);

        JobRightForbiddenException refused = assertThrows(JobRightForbiddenException.class, () -> hook.execute(
                Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        assertEquals(JobRunRights.approveDestroyRefusal(null), refused.getMessage());
        verifyNoInteractions(jobApprovalService);
    }

    // --- GHSA-jh8m-j8wq-fx4j: an internal token reports on a run, it never decides on one ---------------

    private void internalPrincipal(java.util.Map<String, Object> claims) {
        Jwt.Builder jwt = Jwt.withTokenValue("token").header("alg", "none").claim("iss", "TerrakubeInternal");
        claims.forEach(jwt::claim);
        when(scope.getUser()).thenReturn(new User(new JwtAuthenticationToken(jwt.build())));
    }

    // The token in the hands of the code a plan runs: scoped to its own workspace, job and step.
    private static java.util.Map<String, Object> runnerToken() {
        return java.util.Map.of("sub", "TerrakubeInternal (EXECUTOR)", "organizationId", "org",
                "workspaceId", "ws", "jobId", "7", "stepId", "step");
    }

    private static java.util.Map<String, Object> executorServiceToken() {
        return java.util.Map.of("sub", "TerrakubeInternal (EXECUTOR)", "organizationId", "org", "jobId", "7");
    }

    @Test
    void aRunnerTokenCannotApproveItsOwnJob() {
        internalPrincipal(runnerToken());

        JobRightForbiddenException refused = assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        assertEquals(403, refused.getStatus());
        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void theExecutorServiceTokenCannotApproveAJobEither() {
        internalPrincipal(executorServiceToken());

        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"approved", "rejected", "cancelled", "queue", "noChanges",
            "notExecuted", "unknown", "NeverExecuted"})
    void anInternalTokenCannotMoveAJobToAStatusTheExecutorDoesNotReport(JobStatus decided) {
        internalPrincipal(runnerToken());

        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, decided)));
        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.running, decided)));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"running", "pending", "completed", "failed", "waitingApproval"})
    void theExecutorStillReportsHowItsJobGoes(JobStatus reported) {
        internalPrincipal(executorServiceToken());
        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, statusChange(JobStatus.queue, reported));

        internalPrincipal(runnerToken());
        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, statusChange(JobStatus.running, reported));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    // A job that is held (it waits for approval or was rejected) or over is not executing, so no executor has
    // anything to report on it. Reporting a waiting job pending would send its apply to an executor.
    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"waitingApproval", "rejected", "completed", "failed", "noChanges",
            "notExecuted", "unknown", "NeverExecuted"})
    void anInternalTokenCannotTakeAJobOutOfAStatusInWhichNothingExecutes(JobStatus held) {
        for (JobStatus reported : JobApprovalHook.REPORTED_BY_THE_EXECUTOR) {
            if (reported == held) {
                continue;
            }
            internalPrincipal(runnerToken());
            assertThrows(JobRightForbiddenException.class,
                    () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, statusChange(held, reported)));
            internalPrincipal(executorServiceToken());
            assertThrows(JobRightForbiddenException.class,
                    () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, statusChange(held, reported)));
        }

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"pending", "approved", "queue", "running"})
    void theExecutorReportsOnAJobInEveryStatusAStepIsDispatchedIn(JobStatus dispatched) {
        internalPrincipal(executorServiceToken());

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, statusChange(dispatched, JobStatus.running));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void noOtherInternalTokenDecidesOnARun() {
        internalPrincipal(java.util.Map.of("sub", "TerrakubeInternal (REGISTRY)"));
        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        internalPrincipal(java.util.Map.of("sub", "TerrakubeInternal (TOKEN)"));
        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.rejected)));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void aStatusChangeWithoutAnIdentityIsRefusedLikeAnInternalToken() {
        when(scope.getUser()).thenReturn(null);

        assertThrows(JobRightForbiddenException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                        statusChange(JobStatus.waitingApproval, JobStatus.approved)));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService);
    }

    @Test
    void aChangeOfAnotherFieldByAnInternalTokenIsNotAStatusChange() {
        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope,
                Optional.of(new ChangeSpec(null, "comments", "a", "b")));

        verifyNoInteractions(policyApprovalGuard, jobApprovalService, scope);
    }

    private void planDecision(String value) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(JobApprovalHook.PLAN_DECISION_HEADER, value);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearDecision() {
        RequestContextHolder.resetRequestAttributes();
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"approved", "rejected"})
    void planDecisionCannotBeReplayedAcrossPhasesJobsOrCommits(JobStatus decision) {
        principal();
        job.setCommitId("a".repeat(40));
        job.setPlanApprovalPending(true);
        var change = statusChange(JobStatus.waitingApproval, decision);
        Runnable submit = () -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, job, scope, change);
        assertThrows(PolicyBlocksApprovalException.class, submit::run);
        planDecision("7:" + "b".repeat(40));
        assertThrows(PolicyBlocksApprovalException.class, submit::run);
        planDecision("8:" + job.getCommitId());
        assertThrows(PolicyBlocksApprovalException.class, submit::run);
        planDecision("7:" + job.getCommitId());
        assertThrows(JobRightForbiddenException.class, submit::run);
        job.setPlanApprovalPending(false);
        assertThrows(PolicyBlocksApprovalException.class, submit::run);
        verifyNoInteractions(jobApprovalService);
    }

    @Test
    void planApprovalUsesTheSameAuditorAsApply() {
        JobApprovalService service = new JobApprovalService(() -> Optional.of("approver@example.com"));
        job.setCommitId("a".repeat(40));
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "none").subject("user").build();
        service.recordPlanApproval(job, new JwtAuthenticationToken(jwt));
        assertEquals("approver@example.com", job.getPlanApprovedBy());
        assertEquals(job.getCommitId(), job.getPlanApprovedCommit());
        org.junit.jupiter.api.Assertions.assertNotNull(job.getPlanApprovedAt());
        org.junit.jupiter.api.Assertions.assertNull(job.getApprovedAt());
    }
}
