package io.terrakube.api.plugin.scheduler.webhook;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.RepoWebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.workspace.Workspace;

@ExtendWith(MockitoExtension.class)
class RepoWebhookOrphanSweepJobTest {

    private static final String USED = "https://github.com/acme/used";
    private static final String UNUSED = "https://github.com/acme/unused";
    private static final String MODULE = "https://github.com/acme/module";

    @Mock
    RepoWebhookRepository repoWebhookRepository;
    @Mock
    WorkspaceRepository workspaceRepository;
    @Mock
    ModuleRepository moduleRepository;
    @Mock
    RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    private final ModuleRefreshProperties moduleRefreshProperties = new ModuleRefreshProperties();

    private RepoWebhookOrphanSweepJob subject;

    @BeforeEach
    void setUp() {
        subject = new RepoWebhookOrphanSweepJob(repoWebhookRepository, workspaceRepository, moduleRepository,
                moduleRefreshProperties, repoWebhookSyncScheduler);
        when(workspaceRepository.findAllWithMigratedWebhook()).thenReturn(List.of(workspace("https://github.com/Acme/Used.git")));
    }

    @Test
    void syncsOnlyTheRepoWebhooksThatNoWorkspaceUses() throws Exception {
        when(repoWebhookRepository.findAllRepositoryUrls()).thenReturn(List.of(USED, UNUSED));

        subject.execute(null);

        verify(repoWebhookSyncScheduler).scheduleSync(UNUSED, null);
        verify(repoWebhookSyncScheduler, never()).scheduleSync(USED, null);
        verifyNoInteractions(moduleRepository);
    }

    @Test
    void keepsTheRepoWebhookOfAModuleWhenModuleWebhooksAreEnabled() throws Exception {
        moduleRefreshProperties.getWebhook().setEnabled(true);
        when(moduleRepository.findAllWithVcsTypeIn(ModuleRefreshTransactions.WEBHOOK_VCS_TYPES))
                .thenReturn(List.of(module(MODULE + ".git")));
        when(repoWebhookRepository.findAllRepositoryUrls()).thenReturn(List.of(USED, MODULE, UNUSED));

        subject.execute(null);

        verify(repoWebhookSyncScheduler).scheduleSync(UNUSED, null);
        verify(repoWebhookSyncScheduler, never()).scheduleSync(MODULE, null);
    }

    @Test
    void oneFailedRequestDoesNotStopTheSweep() throws Exception {
        String other = "https://github.com/acme/other";
        when(repoWebhookRepository.findAllRepositoryUrls()).thenReturn(List.of(UNUSED, other));
        doThrow(new IllegalStateException("scheduler down")).when(repoWebhookSyncScheduler).scheduleSync(UNUSED, null);

        assertThatCode(() -> subject.execute(null)).doesNotThrowAnyException();

        verify(repoWebhookSyncScheduler).scheduleSync(other, null);
    }

    @Test
    void requestsNothingWhenEveryRepoWebhookIsUsed() throws Exception {
        when(repoWebhookRepository.findAllRepositoryUrls()).thenReturn(List.of(USED));

        subject.execute(null);

        verify(repoWebhookSyncScheduler, never()).scheduleSync(anyString(), any());
    }

    private static Workspace workspace(String source) {
        Workspace workspace = new Workspace();
        workspace.setSource(source);
        return workspace;
    }

    private static Module module(String source) {
        Module module = new Module();
        module.setSource(source);
        return module;
    }
}
