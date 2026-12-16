package io.terrakube.api;

import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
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
}
