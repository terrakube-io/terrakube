package io.terrakube.api.plugin.scheduler.drift;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.hooks.workspace.WorkspaceDriftScheduleHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class WorkspaceDriftScheduleHookTest {

    private ScheduleJobService scheduleJobService;
    private WorkspaceRepository workspaceRepository;
    private WorkspaceDriftScheduleHook hook;
    private Workspace workspace;

    @BeforeEach
    void setUp() {
        scheduleJobService = Mockito.mock(ScheduleJobService.class);
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        hook = new WorkspaceDriftScheduleHook(scheduleJobService, workspaceRepository);

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("infra");
        workspace.setDriftDetectionEnabled(true);
        workspace.setDriftScheduleMode(DriftScheduleMode.CUSTOM);
        workspace.setDriftCron("0 0 3 * * ?");
        workspace.setDriftTimezone("America/New_York");
    }

    @Test
    void rejectsInvalidCronOrTimezoneOnPrecommit() {
        workspace.setDriftCron("not-a-cron");
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                workspace,
                Mockito.mock(RequestScope.class),
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class);

        workspace.setDriftCron("0 0 3 * * ?");
        workspace.setDriftTimezone("Mars/Olympus_Mons");
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                workspace,
                Mockito.mock(RequestScope.class),
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class);
    }

    @Test
    void createsCustomTriggerAndResetsAutoPausedOnPostcommit() throws Exception {
        workspace.setDriftAutoPaused(true);

        hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.POSTCOMMIT,
                workspace,
                Mockito.mock(RequestScope.class),
                Optional.empty());

        verify(scheduleJobService).deleteWorkspaceDriftTrigger(workspace.getId().toString());
        verify(workspaceRepository).resetDriftFailures(workspace.getId());
        verify(scheduleJobService).createWorkspaceDriftTrigger(
                workspace.getId().toString(),
                "0 0 3 * * ?",
                "America/New_York");
    }

    @Test
    void deletesTriggerWithoutRecreatingWhenModeIsNightlyOrDeleted() throws Exception {
        workspace.setDriftScheduleMode(DriftScheduleMode.NIGHTLY_BATCH);

        hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.POSTCOMMIT,
                workspace,
                Mockito.mock(RequestScope.class),
                Optional.empty());

        verify(scheduleJobService).deleteWorkspaceDriftTrigger(workspace.getId().toString());
        verify(scheduleJobService, never()).createWorkspaceDriftTrigger(any(), any(), any());

        ChangeSpec deletedChange = Mockito.mock(ChangeSpec.class);
        Mockito.when(deletedChange.getFieldName()).thenReturn("deleted");
        workspace.setDeleted(true);
        workspace.setDriftAutoPaused(true);

        hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.POSTCOMMIT,
                workspace,
                Mockito.mock(RequestScope.class),
                Optional.of(deletedChange));

        verify(workspaceRepository, never()).resetDriftFailures(any());
    }
}
