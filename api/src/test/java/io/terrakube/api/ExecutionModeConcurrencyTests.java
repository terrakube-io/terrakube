package io.terrakube.api;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.migrate.WorkspaceMigrationWriter;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter;
import io.terrakube.api.plugin.security.audit.AuditActorContext;
import io.terrakube.api.rs.hooks.project.ProjectOrganizationChangeHook;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.ChangeSpec;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.policy.PolicyComplianceStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutionModeConcurrencyTests extends ServerApplicationTests {
    @Autowired private JobCreationWriter writer;
    @Autowired private ExecutionModeGuard guard;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private WorkspaceMigrationWriter migrationWriter;
    @Autowired private WorkspaceProjectAssignmentWriter assignmentWriter;
    @Autowired private ProjectOrganizationChangeHook projectMoveHook;
    @Autowired private EntityManager entityManager;

    @Test
    void committedJobPreventsAConcurrentModeChange() throws Exception {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        CountDownLatch jobCreated = new CountDownLatch(1);
        CountDownLatch commitJob = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> creation = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                Job job = new Job();
                job.setOrganization(current.getOrganization());
                job.setWorkspace(current);
                job.setStatus(JobStatus.pending);
                writer.create(job);
                jobCreated.countDown();
                await(commitJob);
            }));
            assertThat(jobCreated.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> change = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                guard.workspaceModeChange(current);
                current.setExecutionMode(ExecutionMode.local);
                workspaceRepository.save(current);
            }));
            assertThatThrownBy(() -> change.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            commitJob.countDown();
            creation.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> change.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(WorkspaceManagementException.class);
        } finally {
            commitJob.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void jobCreationWaitsForAConcurrentModeChange() throws Exception {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        CountDownLatch modeLocked = new CountDownLatch(1);
        CountDownLatch commitMode = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> change = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                guard.workspaceModeChange(current);
                current.setExecutionMode(ExecutionMode.local);
                workspaceRepository.save(current);
                modeLocked.countDown();
                await(commitMode);
            }));
            assertThat(modeLocked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> creation = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                Job job = new Job();
                job.setOrganization(current.getOrganization());
                job.setWorkspace(current);
                job.setStatus(JobStatus.pending);
                writer.create(job);
            }));
            assertThatThrownBy(() -> creation.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            commitMode.countDown();
            change.get(10, TimeUnit.SECONDS);
            creation.get(10, TimeUnit.SECONDS);
            assertThat(workspaceRepository.findById(workspaceId).orElseThrow().getExecutionMode())
                    .isEqualTo(ExecutionMode.local);
        } finally {
            commitMode.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void reactivatedRunPreventsModeChange() throws Exception {
        Workspace workspace = createWorkspace();
        int jobId = transaction().execute(status -> {
            Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
            Job job = new Job();
            job.setWorkspace(current);
            job.setOrganization(current.getOrganization());
            job.setStatus(JobStatus.completed);
            return writer.create(job).getId();
        });
        CountDownLatch activated = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> activation = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Job job = jobRepository.findById(jobId).orElseThrow();
                job.setStatus(JobStatus.pending);
                writer.activate(job);
                activated.countDown();
                await(commit);
            }));
            assertThat(activated.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> change = workers.submit(() -> transaction().executeWithoutResult(status ->
                    guard.workspaceModeChange(workspaceRepository.findById(workspace.getId()).orElseThrow())));
            assertThatThrownBy(() -> change.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            commit.countDown();
            activation.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> change.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(WorkspaceManagementException.class);
        } finally {
            commit.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void parentModeChangesOnlyAffectInheritingActiveWorkspaces() {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        UUID organizationId = workspace.getOrganization().getId();
        UUID projectId = transaction().execute(status -> {
            Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
            Project project = new Project();
            project.setName("project");
            project.setOrganization(current.getOrganization());
            project = projectRepository.save(project);
            current.setProject(project);
            current.setInheritExecutionMode(true);
            workspaceRepository.save(current);
            Job job = new Job();
            job.setWorkspace(current);
            job.setOrganization(current.getOrganization());
            job.setStatus(JobStatus.pending);
            jobRepository.save(job);
            return project.getId();
        });

        assertThatThrownBy(() -> transaction().executeWithoutResult(status ->
                guard.organizationModeChange(organizationRepository.findById(organizationId).orElseThrow())))
                .isInstanceOf(WorkspaceManagementException.class);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status ->
                guard.projectModeChange(projectRepository.findById(projectId).orElseThrow())))
                .isInstanceOf(WorkspaceManagementException.class);

        transaction().executeWithoutResult(status -> {
            Project project = projectRepository.findById(projectId).orElseThrow();
            project.setDefaultExecutionMode("local");
            projectRepository.save(project);
        });
        transaction().executeWithoutResult(status ->
                guard.organizationModeChange(organizationRepository.findById(organizationId).orElseThrow()));

        transaction().executeWithoutResult(status -> {
            Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
            current.setInheritExecutionMode(false);
            workspaceRepository.save(current);
        });
        transaction().executeWithoutResult(status ->
                guard.projectModeChange(projectRepository.findById(projectId).orElseThrow()));
    }

    @Test
    void projectWithWorkspacesCannotMoveOrganizations() {
        Workspace workspace = createWorkspace();
        UUID projectId = transaction().execute(status -> {
            Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
            Project project = new Project();
            project.setName("project");
            project.setOrganization(current.getOrganization());
            project = projectRepository.save(project);
            current.setProject(project);
            workspaceRepository.save(current);
            return project.getId();
        });
        UUID targetId = transaction().execute(status -> {
            Organization target = new Organization();
            target.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
            return organizationRepository.save(target).getId();
        });
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            Project project = projectRepository.findById(projectId).orElseThrow();
            Organization original = project.getOrganization();
            project.setOrganization(organizationRepository.findById(targetId).orElseThrow());
            projectMoveHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                    LifeCycleHookBinding.TransactionPhase.PREFLUSH, project, null,
                    Optional.of(new ChangeSpec(null, "organization", original, project.getOrganization())));
        })).isInstanceOf(WorkspaceManagementException.class);
        assertThat(projectRepository.findById(projectId).orElseThrow().getOrganization().getId())
                .isEqualTo(workspace.getOrganization().getId());
    }

    @Test
    void projectWithOnlySoftDeletedWorkspacesCanMoveOrganizations() {
        Workspace workspace = createWorkspace();
        UUID projectId = transaction().execute(status -> {
            Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
            Project project = new Project();
            project.setName("project");
            project.setOrganization(current.getOrganization());
            project = projectRepository.save(project);
            current.setProject(project);
            workspaceRepository.save(current);
            workspaceRepository.markDeleted(current.getId());
            return project.getId();
        });
        UUID targetId = transaction().execute(status -> {
            Organization target = new Organization();
            target.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
            return organizationRepository.save(target).getId();
        });

        transaction().executeWithoutResult(status -> {
            Project project = projectRepository.findById(projectId).orElseThrow();
            Organization original = project.getOrganization();
            project.setOrganization(organizationRepository.findById(targetId).orElseThrow());
            projectMoveHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                    LifeCycleHookBinding.TransactionPhase.PREFLUSH, project, null,
                    Optional.of(new ChangeSpec(null, "organization", original, project.getOrganization())));
            projectRepository.save(project);
        });

        assertThat(workspaceRepository.countLiveByProject(projectId.toString())).isZero();
        assertThat(projectRepository.findById(projectId).orElseThrow().getOrganization().getId()).isEqualTo(targetId);
    }

    @Test
    void staleProjectAssignmentIsRejectedAfterProjectMoves() throws Exception {
        Workspace workspace = createWorkspace();
        UUID sourceId = workspace.getOrganization().getId();
        UUID targetId = transaction().execute(status -> {
            Organization target = new Organization();
            target.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
            return organizationRepository.save(target).getId();
        });
        UUID projectId = transaction().execute(status -> {
            Project project = new Project();
            project.setName("project");
            project.setOrganization(organizationRepository.findById(sourceId).orElseThrow());
            return projectRepository.save(project).getId();
        });
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch attemptAssignment = new CountDownLatch(1);
        CountDownLatch moved = new CountDownLatch(1);
        CountDownLatch commitMove = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> assignment = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Project stale = projectRepository.findById(projectId).orElseThrow();
                loaded.countDown();
                await(attemptAssignment);
                assignmentWriter.assign(workspace.getId(), stale);
            }));
            assertThat(loaded.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> move = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Project project = projectRepository.findById(projectId).orElseThrow();
                Organization original = project.getOrganization();
                project.setOrganization(organizationRepository.findById(targetId).orElseThrow());
                projectMoveHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                        LifeCycleHookBinding.TransactionPhase.PREFLUSH, project, null,
                        Optional.of(new ChangeSpec(null, "organization", original, project.getOrganization())));
                projectRepository.save(project);
                moved.countDown();
                await(commitMove);
            }));
            assertThat(moved.await(10, TimeUnit.SECONDS)).isTrue();
            attemptAssignment.countDown();
            assertThatThrownBy(() -> assignment.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            commitMove.countDown();
            move.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> assignment.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject()).isNull();
        } finally {
            attemptAssignment.countDown();
            commitMove.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void workspaceCreationRejectsProjectThatMovedAfterItWasLoaded() throws Exception {
        Workspace sample = createWorkspace();
        UUID sourceId = sample.getOrganization().getId();
        UUID targetId = transaction().execute(status -> {
            Organization target = new Organization();
            target.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
            return organizationRepository.save(target).getId();
        });
        UUID projectId = transaction().execute(status -> {
            Project project = new Project();
            project.setName("project");
            project.setOrganization(organizationRepository.findById(sourceId).orElseThrow());
            return projectRepository.save(project).getId();
        });
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch attemptCreate = new CountDownLatch(1);
        CountDownLatch moved = new CountDownLatch(1);
        CountDownLatch commitMove = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> creation = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace workspace = new Workspace();
                workspace.setName("new-workspace");
                workspace.setOrganization(organizationRepository.findById(sourceId).orElseThrow());
                workspace.setProject(projectRepository.findById(projectId).orElseThrow());
                loaded.countDown();
                await(attemptCreate);
                assignmentWriter.create(workspace);
            }));
            assertThat(loaded.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> move = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Project project = projectRepository.findById(projectId).orElseThrow();
                Organization original = project.getOrganization();
                project.setOrganization(organizationRepository.findById(targetId).orElseThrow());
                projectMoveHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                        LifeCycleHookBinding.TransactionPhase.PREFLUSH, project, null,
                        Optional.of(new ChangeSpec(null, "organization", original, project.getOrganization())));
                projectRepository.save(project);
                moved.countDown();
                await(commitMove);
            }));
            assertThat(moved.await(10, TimeUnit.SECONDS)).isTrue();
            attemptCreate.countDown();
            assertThatThrownBy(() -> creation.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            commitMove.countDown();
            move.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> creation.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalArgumentException.class);
        } finally {
            attemptCreate.countDown();
            commitMove.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void staleJobIsRejectedAfterWorkspaceMovesOrganization() throws Exception {
            Workspace workspace = createWorkspace();
            UUID workspaceId = workspace.getId();
            UUID sourceId = workspace.getOrganization().getId();
            UUID targetId = transaction().execute(status -> {
                Organization target = new Organization();
                target.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
                target.setExecutionMode(ExecutionMode.local);
                return organizationRepository.save(target).getId();
            });
            CountDownLatch jobLoaded = new CountDownLatch(1);
            CountDownLatch tryJob = new CountDownLatch(1);
            CountDownLatch moved = new CountDownLatch(1);
            CountDownLatch commitMove = new CountDownLatch(1);
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                Future<?> creation = workers.submit(() -> transaction().executeWithoutResult(status -> {
                    Workspace stale = workspaceRepository.findById(workspaceId).orElseThrow();
                    Job job = new Job();
                    job.setOrganization(stale.getOrganization());
                    job.setWorkspace(stale);
                    job.setStatus(JobStatus.pending);
                    jobLoaded.countDown();
                    await(tryJob);
                    writer.create(job);
                }));
                assertThat(jobLoaded.await(10, TimeUnit.SECONDS)).isTrue();
                Future<?> migration = workers.submit(() -> transaction().executeWithoutResult(status -> {
                    migrationWriter.move(workspaceId, sourceId, targetId);
                    moved.countDown();
                    await(commitMove);
                }));
                assertThat(moved.await(10, TimeUnit.SECONDS)).isTrue();
                tryJob.countDown();
                assertThatThrownBy(() -> creation.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                commitMove.countDown();
                migration.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> creation.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
                assertThat(workspaceRepository.findById(workspaceId).orElseThrow().getOrganization().getId())
                        .isEqualTo(targetId);
            } finally {
                tryJob.countDown();
                commitMove.countDown();
                workers.shutdownNow();
        }
    }

    @Test
    void targetedWorkspaceUpdateDoesNotUndoGuardedModeChange() {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        transaction().executeWithoutResult(status -> {
            Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
            guard.workspaceModeChange(current);
            current.setExecutionMode(ExecutionMode.local);
            workspaceRepository.save(current);
        });
        transaction().executeWithoutResult(status -> {
            Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
            Job job = new Job();
            job.setWorkspace(current);
            job.setOrganization(current.getOrganization());
            job.setStatus(JobStatus.pending);
            writer.create(job);
        });
        workspaceRepository.updateSource(workspaceId, "updated-source");
        assertThat(workspaceRepository.findById(workspaceId).orElseThrow().getExecutionMode())
                .isEqualTo(ExecutionMode.local);
    }

    @Test
    void targetedWorkspaceUpdatesAvoidHydrationAndPreserveAuditOnNoOp() {
        UUID id = createWorkspace().getId();
        Date jobDate = new Date(1700000000000L);
        AuditActorContext.withActor("hotpath-actor", () -> transaction().execute(status -> {
            assertThat(workspaceRepository.updateLastJobStatus(id, JobStatus.running, jobDate)).isEqualTo(1);
            assertThat(workspaceRepository.updatePolicyCompliance(id, 2, 1, PolicyComplianceStatus.NON_COMPLIANT)).isEqualTo(1);
            assertThat(workspaceRepository.updateLockState(id, true, "test lock")).isEqualTo(1);
            assertThat(workspaceRepository.updateSource(id, "new-source")).isEqualTo(1);
            assertThat(workspaceRepository.updateTerraformVersion(id, "1.7.0")).isEqualTo(1);
            assertThat(entityManager.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
            return null;
        }));
        Workspace updated = workspaceRepository.findById(id).orElseThrow();
        assertThat(updated.getLastJobStatus()).isEqualTo(JobStatus.running);
        assertThat(updated.getLastJobDate().getTime()).isEqualTo(jobDate.getTime());
        assertThat(updated.getPolicyHardViolations()).isEqualTo(2);
        assertThat(updated.getPolicySoftViolations()).isEqualTo(1);
        assertThat(updated.getPolicyComplianceStatus()).isEqualTo(PolicyComplianceStatus.NON_COMPLIANT);
        assertThat(updated.isLocked()).isTrue();
        assertThat(updated.getLockDescription()).isEqualTo("test lock");
        assertThat(updated.getSource()).isEqualTo("new-source");
        assertThat(updated.getTerraformVersion()).isEqualTo("1.7.0");
        assertThat(updated.getUpdatedBy()).isEqualTo("hotpath-actor");
        Date updatedAt = updated.getUpdatedDate();
        AuditActorContext.withActor("different-actor", () -> transaction().execute(status -> {
            workspaceRepository.updateLastJobStatus(id, JobStatus.running, jobDate);
            workspaceRepository.updatePolicyCompliance(id, 2, 1, PolicyComplianceStatus.NON_COMPLIANT);
            workspaceRepository.updateLockState(id, true, "test lock");
            workspaceRepository.updateSource(id, "new-source");
            workspaceRepository.updateTerraformVersion(id, "1.7.0");
            return null;
        }));
        Workspace unchanged = workspaceRepository.findById(id).orElseThrow();
        assertThat(unchanged.getUpdatedBy()).isEqualTo("hotpath-actor");
        assertThat(unchanged.getUpdatedDate()).isEqualTo(updatedAt);

        var originalContext = SecurityContextHolder.getContext();
        try {
            var anonymousContext = SecurityContextHolder.createEmptyContext();
            anonymousContext.setAuthentication(new AnonymousAuthenticationToken(
                    "test", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
            SecurityContextHolder.setContext(anonymousContext);
            assertThat(workspaceRepository.updateSource(id, "anonymous-update")).isEqualTo(1);
        } finally {
            SecurityContextHolder.setContext(originalContext);
        }
        assertThat(workspaceRepository.findById(id).orElseThrow().getUpdatedBy()).isEqualTo("hotpath-actor");
    }

    @Test
    void targetedUpdatePreservesAnAlreadyManagedWorkspaceAndOtherChanges() {
        UUID id = createWorkspace().getId();
        transaction().executeWithoutResult(status -> {
            Workspace current = workspaceRepository.findById(id).orElseThrow();
            current.setSource("managed-source");
            current.setDescription("unrelated change");
            workspaceRepository.updateSource(id, current.getSource());
            assertThat(current.getSource()).isEqualTo("managed-source");
            assertThat(current.getDescription()).isEqualTo("unrelated change");
        });
        Workspace updated = workspaceRepository.findById(id).orElseThrow();
        assertThat(updated.getSource()).isEqualTo("managed-source");
        assertThat(updated.getDescription()).isEqualTo("unrelated change");
    }

    @Test
    void targetedWorkspaceUpdatesIgnoreMissingAndDeletedRows() {
        UUID missing = UUID.randomUUID();
        assertThat(workspaceRepository.updateLastJobStatus(missing, JobStatus.running, new Date())).isZero();
        assertThat(workspaceRepository.updatePolicyCompliance(missing, 1, 0, PolicyComplianceStatus.COMPLIANT)).isZero();
        assertThat(workspaceRepository.updateLockState(missing, true, "lock")).isZero();
        assertThat(workspaceRepository.updateSource(missing, "source")).isZero();
        assertThat(workspaceRepository.updateTerraformVersion(missing, "1.7.0")).isZero();
        assertThat(workspaceRepository.markDeleted(missing)).isZero();
        assertThat(workspaceRepository.markDeletedAndRename(missing, "deleted")).isZero();

        UUID deleted = createWorkspace().getId();
        UUID renamed = createWorkspace().getId();
        AuditActorContext.withActor("delete-actor", () -> transaction().execute(status -> {
            assertThat(workspaceRepository.markDeleted(deleted)).isEqualTo(1);
            assertThat(workspaceRepository.markDeletedAndRename(renamed, "deleted-" + renamed)).isEqualTo(1);
            assertThat(entityManager.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
            return null;
        }));
        assertThat(workspaceRepository.findById(deleted)).isEmpty();
        assertThat(workspaceRepository.findById(renamed)).isEmpty();
        assertThat(workspaceRepository.updateSource(deleted, "source")).isZero();
        assertThat(workspaceRepository.markDeleted(renamed)).isZero();
        transaction().executeWithoutResult(status -> {
            Object[] row = (Object[]) entityManager.createNativeQuery(
                    "select name, updated_by from workspace where id = :id")
                    .setParameter("id", renamed.toString()).getSingleResult();
            assertThat(row).containsExactly("deleted-" + renamed, "delete-actor");
        });
    }

    @Test
    void managedWorkspaceEditDoesNotUndoConcurrentModeChange() throws Exception {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch update = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> edit = workers.submit(() -> transaction().executeWithoutResult(status -> {
                Workspace stale = workspaceRepository.findById(workspaceId).orElseThrow();
                loaded.countDown();
                await(update);
                stale.setDescription("unrelated update");
                workspaceRepository.saveAndFlush(stale);
            }));
            assertThat(loaded.await(10, TimeUnit.SECONDS)).isTrue();
            transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                guard.workspaceModeChange(current);
                current.setExecutionMode(ExecutionMode.local);
                workspaceRepository.saveAndFlush(current);
                Job job = new Job();
                job.setWorkspace(current);
                job.setOrganization(current.getOrganization());
                job.setStatus(JobStatus.pending);
                writer.create(job);
            });
            update.countDown();
            edit.get(10, TimeUnit.SECONDS);
            assertThat(workspaceRepository.findById(workspaceId).orElseThrow().getExecutionMode())
                    .isEqualTo(ExecutionMode.local);
        } finally {
            update.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void managedOrganizationEditDoesNotUndoConcurrentAgentChange() throws Exception {
        managedParentEditDoesNotUndoConcurrentAgentChange(false);
    }

    @Test
    void managedProjectEditDoesNotUndoConcurrentAgentChange() throws Exception {
        managedParentEditDoesNotUndoConcurrentAgentChange(true);
    }

    private void managedParentEditDoesNotUndoConcurrentAgentChange(boolean projectParent) throws Exception {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        UUID organizationId = workspace.getOrganization().getId();
        ParentPoolFixture fixture = transaction().execute(status -> {
            Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
            Organization organization = current.getOrganization();
            Agent original = new Agent();
            original.setName("pool-x");
            original.setUrl("http://x.example.test");
            original.setOrganization(organization);
            original = agentRepository.save(original);
            Agent replacement = new Agent();
            replacement.setName("pool-y");
            replacement.setUrl("http://y.example.test");
            replacement.setOrganization(organization);
            replacement = agentRepository.save(replacement);
            UUID projectId = null;
            if (projectParent) {
                Project project = new Project();
                project.setName("project");
                project.setOrganization(organization);
                project.setInheritAgent(false);
                project.setDefaultAgent(original);
                project = projectRepository.save(project);
                projectId = project.getId();
                current.setProject(project);
            } else {
                organization.setDefaultAgent(original);
            }
            current.setInheritAgent(true);
            return new ParentPoolFixture(projectId, original.getId(), replacement.getId());
        });

        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch update = new CountDownLatch(1);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            Future<?> edit = workers.submit(() -> transaction().executeWithoutResult(status -> {
                if (projectParent) {
                    Project stale = projectRepository.findById(fixture.projectId()).orElseThrow();
                    assertThat(stale.getDefaultAgent().getId()).isEqualTo(fixture.originalAgentId());
                    loaded.countDown();
                    await(update);
                    stale.setDescription("unrelated update");
                    projectRepository.saveAndFlush(stale);
                } else {
                    Organization stale = organizationRepository.findById(organizationId).orElseThrow();
                    assertThat(stale.getDefaultAgent().getId()).isEqualTo(fixture.originalAgentId());
                    loaded.countDown();
                    await(update);
                    stale.setDescription("unrelated update");
                    organizationRepository.saveAndFlush(stale);
                }
            }));
            assertThat(loaded.await(10, TimeUnit.SECONDS)).isTrue();
            transaction().executeWithoutResult(status -> {
                Agent replacement = agentRepository.findById(fixture.replacementAgentId()).orElseThrow();
                if (projectParent) {
                    Project current = projectRepository.findById(fixture.projectId()).orElseThrow();
                    guard.projectAgentChange(current);
                    current.setDefaultAgent(replacement);
                    projectRepository.saveAndFlush(current);
                } else {
                    Organization current = organizationRepository.findById(organizationId).orElseThrow();
                    guard.organizationAgentChange(current);
                    current.setDefaultAgent(replacement);
                    organizationRepository.saveAndFlush(current);
                }
            });
            int jobId = transaction().execute(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                assertThat(ExecutionSettings.agent(current).getId()).isEqualTo(fixture.replacementAgentId());
                Job job = new Job();
                job.setWorkspace(current);
                job.setOrganization(current.getOrganization());
                job.setStatus(JobStatus.pending);
                return writer.create(job).getId();
            });
            update.countDown();
            edit.get(10, TimeUnit.SECONDS);
            transaction().executeWithoutResult(status -> {
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                String description = projectParent ? current.getProject().getDescription()
                        : current.getOrganization().getDescription();
                assertThat(description).isEqualTo("unrelated update");
                assertThat(jobRepository.findById(jobId).orElseThrow().getStatus()).isEqualTo(JobStatus.pending);
                assertThat(ExecutionSettings.agent(current).getId()).isEqualTo(fixture.replacementAgentId());
            });
        } finally {
            update.countDown();
            workers.shutdownNow();
        }
    }

    private record ParentPoolFixture(UUID projectId, UUID originalAgentId, UUID replacementAgentId) {}

    protected Workspace createWorkspace() {
        return transaction().execute(status -> {
            Organization organization = new Organization();
            organization.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
            organization = organizationRepository.save(organization);
            Workspace workspace = new Workspace();
            workspace.setName("ws-" + UUID.randomUUID().toString().substring(0, 8));
            workspace.setOrganization(organization);
            workspace.setExecutionMode(ExecutionMode.remote);
            workspace.setSource("empty");
            workspace.setBranch("remote-content");
            workspace.setTerraformVersion("1.6.0");
            return workspaceRepository.save(workspace);
        });
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test transaction");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
