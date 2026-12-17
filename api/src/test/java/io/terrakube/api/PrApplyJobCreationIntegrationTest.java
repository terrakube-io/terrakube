package io.terrakube.api;

import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.scheduler.PrJobCompletion;
import io.terrakube.api.plugin.vcs.PrCommentService;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.plugin.policy.PolicyBlocksApprovalException;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class PrApplyJobCreationIntegrationTest extends ServerApplicationTests {
    @Autowired private JobCreationWriter writer;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoSpyBean private WorkspaceRepository spiedWorkspaces;

    private Workspace workspace;
    private Job job;

    @BeforeEach
    void createWorkspace() {
        Organization organization = organizationRepository
                .findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        workspace = new Workspace();
        workspace.setName("pr-apply-atomic-" + UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setSource("empty");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.saveAndFlush(workspace);
        job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(organization);
        job.setAutoApply(true);
        job.setPrNumber(12);
    }

    @AfterEach
    void cleanUp() {
        if (job.getId() != 0 && jobRepository.existsById(job.getId())) {
            jobRepository.deleteById(job.getId());
        }
        workspaceRepository.deleteById(workspace.getId());
    }

    @Test
    void commitsJobAndWorkspaceLockTogether() {
        Job saved = writer.createPrApply(job, "Locked by PR #12 apply");

        assertThat(jobRepository.findById(saved.getId())).isPresent();
        Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
        assertThat(current.isLocked()).isTrue();
        assertThat(current.getLockDescription()).isEqualTo("Locked by PR #12 apply");
        assertThat(jobRepository.findById(saved.getId()).orElseThrow().isAutoApply()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollsBackJobWhenWorkspaceLockFails(boolean throwsError) {
        if (throwsError) {
            doThrow(new IllegalStateException("lock write failed"))
                    .when(spiedWorkspaces).updateLockState(any(), anyBoolean(), anyString());
        } else {
            doReturn(0).when(spiedWorkspaces).updateLockState(any(), anyBoolean(), anyString());
        }

        assertThatThrownBy(() -> writer.createPrApply(job, "Locked by PR #12 apply"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(job.getId()).isNotZero();
        assertThat(jobRepository.findById(job.getId())).isEmpty();
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isLocked()).isFalse();
    }

    @Test
    void caughtLockFailureStillRollsBackOuterWebhookTransaction() {
        doThrow(new IllegalStateException("lock write failed"))
                .when(spiedWorkspaces).updateLockState(any(), anyBoolean(), anyString());

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            try {
                writer.createPrApply(job, "Locked by PR #12 apply");
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessage("lock write failed");
            }
        })).isInstanceOf(UnexpectedRollbackException.class);
        assertThat(job.getId()).isNotZero();
        assertThat(jobRepository.findById(job.getId())).isEmpty();
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isLocked()).isFalse();
    }

    @Test
    void unreviewedPlansDoNotReserveTheWorkspaceOrPreventApplyApproval() {
        workspace.setRequireApproveToPlan(true);
        workspace = workspaceRepository.saveAndFlush(workspace);
        job.setWorkspace(workspace);
        Job plan = new Job();
        plan.setWorkspace(workspace);
        plan.setOrganization(job.getOrganization());
        plan.setPlanApprovalPending(true);
        plan.setStatus(JobStatus.waitingApproval);
        plan = jobRepository.saveAndFlush(plan);
        try {
            Job apply = writer.createPrApply(job, "Locked by PR #12 apply");
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isLocked()).isFalse();
            Job older = plan;
            assertThatThrownBy(() -> writer.admitPlan(older)).isInstanceOf(PolicyBlocksApprovalException.class);
            writer.admitPlan(apply);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isLocked()).isTrue();
        } finally {
            jobRepository.deleteById(plan.getId());
        }
    }

    @Test
    void olderWorkspaceRequestCannotBeApprovedAfterNewerApplyEvenAfterPruning() {
        workspace.setRequireApproveToPlan(true);
        workspace = workspaceRepository.saveAndFlush(workspace);
        job.setWorkspace(workspace);
        job.setAutoApply(false);
        job.setPrNumber(null);
        job.setCommitId("a".repeat(40));
        job.setPlanApprovalPending(true);
        job.setStatus(JobStatus.waitingApproval);
        job = jobRepository.saveAndFlush(job);
        Job newer = new Job();
        newer.setWorkspace(workspace);
        newer.setOrganization(job.getOrganization());
        newer.setCommitId("b".repeat(40));
        newer.setStatus(JobStatus.completed);
        newer = jobRepository.saveAndFlush(newer);
        try {
            assertThat(workspaceRepository.advancePlanRequest(workspace.getId(), newer.getId())).isOne();
            assertThat(workspaceRepository.advancePlanRequest(workspace.getId(), job.getId())).isZero();
            assertThatThrownBy(() -> writer.admitPlan(job)).isInstanceOf(PolicyBlocksApprovalException.class)
                    .hasMessageContaining("superseded");
        } finally {
            jobRepository.deleteById(newer.getId());
        }
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getLatestPlanRequestId())
                .isEqualTo(newer.getId());
        assertThatThrownBy(() -> writer.admitPlan(job)).isInstanceOf(PolicyBlocksApprovalException.class);
        job.setPrNumber(42);
        writer.admitPlan(job);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void secondGatedApplyDoesNotInheritOrReleaseTheFirstLock(boolean secondFailsFirst) {
        workspace.setRequireApproveToPlan(true);
        workspace = workspaceRepository.saveAndFlush(workspace);
        String description = WebhookService.buildPrApplyLockDescription(12);
        PrJobCompletion completion = new PrJobCompletion(mock(PrCommentService.class), workspaceRepository);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.waitingApproval);
        job.setPlanApprovalPending(true);
        job = writer.createPrApply(job, description);
        writer.admitPlan(job);
        job.setPlanApprovedCommit("a".repeat(40));
        job.setPlanApprovalPending(false);
        job.setStatus(JobStatus.running);
        job = jobRepository.saveAndFlush(job);

        Job second = new Job();
        second.setWorkspace(workspace);
        second.setOrganization(job.getOrganization());
        second.setPrNumber(12);
        second.setAutoApply(true);
        second.setStatus(JobStatus.pending);
        second = writer.createPrApply(second, description);
        try {
            if (secondFailsFirst) {
                second.setStatus(JobStatus.failed);
                completion.complete(jobRepository.saveAndFlush(second));
                assertThat(workspaceRepository.existsByIdAndLockedTrue(workspace.getId())).isTrue();
            }
            job.setStatus(JobStatus.completed);
            completion.complete(jobRepository.saveAndFlush(job));
            assertThat(workspaceRepository.existsByIdAndLockedTrue(workspace.getId())).isFalse();

            if (!secondFailsFirst) {
                second.setStatus(JobStatus.waitingApproval);
                second.setPlanApprovalPending(true);
                second = jobRepository.saveAndFlush(second);
                writer.admitPlan(second);
                second.setPlanApprovedCommit("b".repeat(40));
                second.setStatus(JobStatus.approved);
                jobRepository.saveAndFlush(second);
                // A delayed duplicate completion must leave the newly approved run's lock alone.
                completion.complete(job);
                assertThat(workspaceRepository.existsByIdAndLockedTrue(workspace.getId())).isTrue();
            }
        } finally {
            jobRepository.deleteById(second.getId());
        }
    }

    @Test
    void newerUngatedApplyOwnsTheLockImmediately() {
        String description = WebhookService.buildPrApplyLockDescription(12);
        job = writer.createPrApply(job, description);
        Job second = new Job();
        second.setWorkspace(workspace);
        second.setOrganization(job.getOrganization());
        second.setPrNumber(12);
        second.setAutoApply(true);
        second.setStatus(JobStatus.pending);
        second = writer.createPrApply(second, description);
        try {
            assertThat(workspaceRepository.releasePrApplyLock(workspace.getId(), description, job.getId(),
                    12, JobStatus.holdingTheQueue())).isZero();
            assertThat(workspaceRepository.releasePrApplyLock(workspace.getId(), description, second.getId(),
                    12, JobStatus.holdingTheQueue())).isOne();
        } finally {
            jobRepository.deleteById(second.getId());
        }
    }

    @Test
    void releaseOnlyTheMatchingApplyLock() {
        String description = "Locked by PR #12 apply";
        Job saved = writer.createPrApply(job, description);
        assertThat(workspaceRepository.releasePrApplyLock(workspace.getId(), "another lock", saved.getId(),
                12, JobStatus.holdingTheQueue())).isZero();
        assertThat(workspaceRepository.releasePrApplyLock(workspace.getId(), description, saved.getId(),
                12, JobStatus.holdingTheQueue())).isOne();
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isLocked()).isFalse();
    }

    @Test
    void newerPlanOnlyReviewDoesNotSupersedeApplyReview() {
        job.setAutoApply(false);
        job.setPrNumber(null);
        job.setPlanApprovalPending(true);
        job.setStatus(JobStatus.waitingApproval);
        job = jobRepository.saveAndFlush(job);
        workspaceRepository.advancePlanOnlyRequest(workspace.getId(), job.getId() + 1);
        job.setTcl(encodedFlow("terraformApply"));
        writer.admitPlan(job);
        job.setTcl(encodedFlow("terraformPlan"));
        assertThatThrownBy(() -> writer.admitPlan(job)).hasMessageContaining("superseded");
    }

    private String encodedFlow(String type) {
        return java.util.Base64.getEncoder().encodeToString(("flow:\n  - type: " + type)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
