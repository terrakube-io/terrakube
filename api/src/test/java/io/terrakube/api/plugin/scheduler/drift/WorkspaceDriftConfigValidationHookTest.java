package io.terrakube.api.plugin.scheduler.drift;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceDriftConfigValidationHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkspaceDriftConfigValidationHookTest {

    private final TemplateRepository templateRepository = mock(TemplateRepository.class);
    private final WorkspaceDriftConfigValidationHook hook =
            new WorkspaceDriftConfigValidationHook(15, templateRepository);

    private Workspace customWorkspace(String cron, String timezone) {
        Workspace ws = new Workspace();
        ws.setDriftDetectionEnabled(true);
        ws.setDriftScheduleMode(DriftScheduleMode.CUSTOM);
        ws.setDriftCron(cron);
        ws.setDriftTimezone(timezone);
        return ws;
    }

    @Test
    void rejectsHighFrequencyCustomCronsBelowMinimumInterval() {
        RequestScope scope = mock(RequestScope.class);
        Workspace everySecond = customWorkspace("* * * * * ?", "UTC");
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                everySecond,
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class)
                .hasMessageContaining("at least 15 minutes");

        Workspace everyFiveMinutes = customWorkspace("0 */5 * * * ?", "UTC");
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                everyFiveMinutes,
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class);
    }

    @Test
    void acceptsCustomCronsMeetingMinimumInterval() {
        RequestScope scope = mock(RequestScope.class);
        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("0 0 3 * * ?", "America/New_York"),
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();

        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("0 */15 * * * ?", "UTC"),
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsIrregularCustomCronDeterministicallyAndTrimsCron() {
        RequestScope scope = mock(RequestScope.class);
        Workspace irregular = customWorkspace("0 0,20,40,41 * * * ?", "UTC");
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                irregular,
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class)
                .hasMessageContaining("at least 15 minutes");

        Workspace padded = customWorkspace(" 0 0 3 * * ? ", "UTC");
        hook.execute(LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT, padded, scope, Optional.empty());
        assertThat(padded.getDriftCron()).isEqualTo("0 0 3 * * ?");
    }

    @Test
    void requiresApprovalTeamTemplateWhenAutoRemediateAndRequireApproveEnabled() {
        RequestScope scope = mock(RequestScope.class);
        Organization org = new Organization();
        org.setId(UUID.randomUUID());

        Workspace ws = customWorkspace("0 0 3 * * ?", "UTC");
        ws.setOrganization(org);
        ws.setDriftAutoRemediate(true);
        ws.setRequireApproveToApply(true);

        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                ws,
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class)
                .hasMessageContaining("approval step with a team");

        UUID templateId = UUID.randomUUID();
        Template valid = new Template();
        valid.setId(templateId);
        valid.setOrganization(org);
        String tcl = "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    team: secops\n    step: 150\n  - type: terraformApply\n    step: 200\n";
        valid.setTcl(Base64.getEncoder().encodeToString(tcl.getBytes(StandardCharsets.UTF_8)));
        when(templateRepository.findById(templateId)).thenReturn(Optional.of(valid));
        ws.setDefaultTemplate(templateId.toString());

        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                ws,
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();
    }
}
