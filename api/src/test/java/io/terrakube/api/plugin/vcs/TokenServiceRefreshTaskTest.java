package io.terrakube.api.plugin.vcs;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.quartz.SchedulerException;

import io.terrakube.api.plugin.scheduler.ScheduleVcsService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitbucketTokenService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabToken;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;

/** Refresh jobs of connections with a custom callback id used to be keyed by that id; reconnecting must not leave two. */
class TokenServiceRefreshTaskTest {

    private VcsRepository vcsRepository;
    private GitLabTokenService gitLabTokenService;
    private ScheduleVcsService scheduleVcsService;
    private TokenService tokenService;
    private Vcs vcs;

    @BeforeEach
    void setUp() throws Exception {
        vcsRepository = mock(VcsRepository.class);
        gitLabTokenService = mock(GitLabTokenService.class);
        scheduleVcsService = mock(ScheduleVcsService.class);
        tokenService = new TokenService(vcsRepository, mock(GitHubTokenService.class), mock(BitbucketTokenService.class),
                gitLabTokenService, mock(AzDevOpsTokenService.class), scheduleVcsService, Vcs::getAccessToken,
                new TransactionTemplate(org.mockito.Mockito.mock(PlatformTransactionManager.class)));

        vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.GITLAB);
        when(vcsRepository.findById(vcs.getId())).thenReturn(Optional.of(vcs));
        when(vcsRepository.lockForRefresh(vcs.getId())).thenReturn(Optional.of(vcs));
        GitLabToken token = new GitLabToken();
        token.setAccess_token("glpat");
        token.setRefresh_token("refresh");
        token.setExpires_in(7200);
        when(gitLabTokenService.getAccessToken(anyString(), any(), any(), anyString(), any(), any())).thenReturn(token);
    }

    @Test
    void refusesCallbackWhenProviderConfigurationChanged() throws Exception {
        Vcs changed = new Vcs();
        changed.setVcsType(vcs.getVcsType());
        changed.setEndpoint("https://new.example.org");
        when(vcsRepository.lockForRefresh(vcs.getId())).thenReturn(Optional.of(changed));
        assertFalse(tokenService.generateAccessToken(vcs.getId(), "code").connected());
        assertNull(changed.getAccessToken());
        verify(scheduleVcsService, never()).createTask(anyString(), anyString());
    }

    @Test
    void activeGlobalJobReplacesIndividualSchedules() throws Exception {
        when(scheduleVcsService.globalActive()).thenReturn(true);
        assertTrue(tokenService.generateAccessToken(vcs.getId(), "code").connected());
        verify(scheduleVcsService, never()).createTask(anyString(), anyString());
    }

    @Test
    void callbackRacingActivationRemovesLateSchedule() throws Exception {
        when(scheduleVcsService.globalActive()).thenReturn(false, true);
        assertTrue(tokenService.generateAccessToken(vcs.getId(), "code").connected());
        verify(scheduleVcsService).deleteTask(vcs.getId().toString());
    }

    @Test
    void reconnectingDropsTheJobKeyedByTheCustomCallbackId() throws Exception {
        vcs.setCallback("legacy-callback");
        when(vcsRepository.findAllByCallback("legacy-callback")).thenReturn(List.of(vcs));

        assertTrue(tokenService.generateAccessToken(vcs.getId(), "code").connected());

        InOrder order = inOrder(scheduleVcsService);
        order.verify(scheduleVcsService).createTask(eq(TokenService.QUARTZ_EVERY_60_MINUTES), eq(vcs.getId().toString()));
        order.verify(scheduleVcsService).deleteTask("legacy-callback");
    }

    @Test
    void aConnectionWithoutACustomCallbackHasOnlyItsOwnJob() throws Exception {
        for (String callback : new String[] { null, " ", vcs.getId().toString() }) {
            vcs.setCallback(callback);

            assertTrue(tokenService.generateAccessToken(vcs.getId(), "code").connected());
        }

        verify(scheduleVcsService, never()).deleteTask(anyString());
        verify(scheduleVcsService, times(3)).createTask(anyString(), eq(vcs.getId().toString()));
    }

    @Test
    void aJobKeyedByACallbackIdAnotherConnectionAlsoNamesIsLeftAlone() throws Exception {
        Vcs other = new Vcs();
        other.setId(UUID.randomUUID());
        vcs.setCallback("shared-callback");
        when(vcsRepository.findAllByCallback("shared-callback")).thenReturn(List.of(vcs, other));

        tokenService.generateAccessToken(vcs.getId(), "code");

        UUID otherId = UUID.randomUUID();
        vcs.setCallback(otherId.toString());
        when(vcsRepository.findAllByCallback(otherId.toString())).thenReturn(List.of(vcs));
        when(vcsRepository.existsById(otherId)).thenReturn(true);

        tokenService.generateAccessToken(vcs.getId(), "code");

        verify(scheduleVcsService, never()).deleteTask(anyString());
    }

    @Test
    void aRefreshThatCannotBeScheduledFailsTheConnect() throws Exception {
        vcs.setCallback("legacy-callback");
        doThrow(new SchedulerException("down")).when(scheduleVcsService).createTask(anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> tokenService.generateAccessToken(vcs.getId(), "code"));

        verify(scheduleVcsService, never()).deleteTask(anyString());
    }

    @Test
    void anOAuthTypeWithoutACodeExchangeIsNeverMarkedConnected() {
        vcs.setVcsType(VcsType.PUBLIC);

        assertFalse(tokenService.generateAccessToken(vcs.getId(), "code").connected());

        assertEquals(VcsStatus.ERROR, vcs.getStatus());
        assertNull(vcs.getAccessToken());
    }

    @Test
    void anHttpErrorFromTheProviderIsAFailedConnect() throws Exception {
        when(gitLabTokenService.getAccessToken(anyString(), any(), any(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("400 Bad Request from POST https://gitlab/oauth/token?client_secret=s"));

        assertFalse(tokenService.generateAccessToken(vcs.getId(), "code").connected());

        assertEquals(VcsStatus.ERROR, vcs.getStatus());
        verify(scheduleVcsService, never()).createTask(anyString(), anyString());
    }
}
