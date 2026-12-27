package io.terrakube.api.plugin.vcs;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.terrakube.api.plugin.scheduler.ScheduleVcsService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitbucketTokenService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TokenServiceTest {

    @Mock
    private VcsRepository vcsRepository;
    @Mock
    private GitHubTokenService gitHubTokenService;
    @Mock
    private BitbucketTokenService bitbucketTokenService;
    @Mock
    private GitLabTokenService gitLabTokenService;
    @Mock
    private AzDevOpsTokenService azDevOpsTokenService;
    @Mock
    private ScheduleVcsService scheduleVcsService;

    private TokenService tokenService;

    @BeforeEach
    void setUp() {
        tokenService = new TokenService(
                vcsRepository,
                gitHubTokenService,
                bitbucketTokenService,
                gitLabTokenService,
                azDevOpsTokenService,
                scheduleVcsService, Vcs::getAccessToken,
                new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }

    @Test
    void getReadOnlyRepositoryAccessToken_returnsOAuthOrPatTokenDirectly() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(VcsConnectionType.OAUTH);
        vcs.setAccessToken("oauth-token-value");

        String token = tokenService.getReadOnlyRepositoryAccessToken("https://github.com/org/repo.git", vcs);

        assertEquals("oauth-token-value", token);
        verifyNoInteractions(gitHubTokenService);
    }

    @Test
    void getReadOnlyRepositoryAccessToken_returnsEmptyForAzureManagedIdentity() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.AZURE_SP_MI);
        vcs.setConnectionType(VcsConnectionType.STANDALONE);

        String token = tokenService.getReadOnlyRepositoryAccessToken("https://dev.azure.com/org/proj/_git/repo", vcs);

        assertEquals("", token);
        verifyNoInteractions(gitHubTokenService);
    }

    @Test
    void getReadOnlyRepositoryAccessToken_delegatesToScopedGitHubAppToken() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(VcsConnectionType.STANDALONE);
        when(gitHubTokenService.getReadOnlyRepositoryAccessToken(eq(vcs), any()))
                .thenReturn("ghs_scoped");

        String token = tokenService.getReadOnlyRepositoryAccessToken("https://github.com/my-org/my-repo.git", vcs);

        assertEquals("ghs_scoped", token);
        verify(gitHubTokenService).getReadOnlyRepositoryAccessToken(eq(vcs), eq(new String[] { "my-org", "my-repo" }));
    }

    @Test
    void getAccessToken_delegatesToUnscopedGitHubAppToken() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(VcsConnectionType.STANDALONE);
        when(gitHubTokenService.getAccessToken(eq(vcs), any()))
                .thenReturn("ghs_unscoped");

        String token = tokenService.getAccessToken("https://github.com/my-org/my-repo.git", vcs);

        assertEquals("ghs_unscoped", token);
        verify(gitHubTokenService).getAccessToken(eq(vcs), eq(new String[] { "my-org", "my-repo" }));
    }
}
