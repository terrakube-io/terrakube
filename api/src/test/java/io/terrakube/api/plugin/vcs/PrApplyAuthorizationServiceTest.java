package io.terrakube.api.plugin.vcs;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PrApplyAuthorizationServiceTest {

    private static final String SOURCE = "https://github.com/owner/repo.git";
    private static final String BITBUCKET_UUID = "{d301aafa-d676-4ee0-88be-962be7417567}";

    GitHubWebhookService gitHub;
    GitLabWebhookService gitLab;
    BitBucketWebhookService bitbucket;
    PrApplyAuthorizationService subject;
    ListAppender<ILoggingEvent> logs;
    Logger serviceLogger;

    @BeforeEach
    void setup() {
        gitHub = mock(GitHubWebhookService.class);
        gitLab = mock(GitLabWebhookService.class);
        bitbucket = mock(BitBucketWebhookService.class);
        subject = new PrApplyAuthorizationService(gitHub, gitLab, bitbucket);

        logs = new ListAppender<>();
        logs.start();
        serviceLogger = (Logger) LoggerFactory.getLogger(PrApplyAuthorizationService.class);
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        serviceLogger.detachAppender(logs);
    }

    private static Workspace workspace(VcsType type) {
        Vcs vcs = new Vcs();
        vcs.setVcsType(type);
        Workspace workspace = new Workspace();
        workspace.setName("network");
        workspace.setSource(SOURCE);
        workspace.setVcs(vcs);
        return workspace;
    }

    private static WebhookResult comment(String author, String authorId) {
        WebhookResult result = new WebhookResult();
        result.setPrComment(true);
        result.setCommentCommand("apply");
        result.setCreatedBy(author);
        result.setCommentAuthorId(authorId);
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin", "write"})
    void gitHubAuthorWithWriteAccessMayApply(String permission) {
        Workspace workspace = workspace(VcsType.GITHUB);
        when(gitHub.getRepositoryPermission(workspace.getVcs(), SOURCE, "maintainer"))
                .thenReturn(Optional.of(permission));

        assertThat(subject.refusalReason(workspace, comment("maintainer", null))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "none"})
    void gitHubAuthorWithoutWriteAccessIsRefused(String permission) {
        Workspace workspace = workspace(VcsType.GITHUB);
        when(gitHub.getRepositoryPermission(workspace.getVcs(), SOURCE, "reader"))
                .thenReturn(Optional.of(permission));

        assertThat(subject.refusalReason(workspace, comment("reader", null)))
                .hasValueSatisfying(reason -> assertThat(reason)
                        .contains("`reader` cannot apply")
                        .contains("write access"));
    }

    @Test
    void gitHubApplyIsRefusedWhenThePermissionCannotBeRead() {
        Workspace workspace = workspace(VcsType.GITHUB);
        when(gitHub.getRepositoryPermission(any(), any(), any())).thenReturn(Optional.empty());

        assertThat(subject.refusalReason(workspace, comment("someone", null)))
                .hasValueSatisfying(reason -> assertThat(reason).contains("Could not check whether `someone`"));
    }

    @Test
    void gitHubApplyWithoutAnAuthorIsRefusedWithoutAskingGitHub() {
        Workspace workspace = workspace(VcsType.GITHUB);

        assertThat(subject.refusalReason(workspace, comment("", null))).isPresent();
        verify(gitHub, never()).getRepositoryPermission(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {30, 40, 50})
    void gitLabDeveloperOrHigherMayApply(int accessLevel) {
        Workspace workspace = workspace(VcsType.GITLAB);
        when(gitLab.getProjectAccessLevel(workspace, "42")).thenReturn(Optional.of(accessLevel));

        assertThat(subject.refusalReason(workspace, comment("dev", "42"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 20})
    void gitLabGuestOrReporterIsRefused(int accessLevel) {
        Workspace workspace = workspace(VcsType.GITLAB);
        when(gitLab.getProjectAccessLevel(workspace, "7")).thenReturn(Optional.of(accessLevel));

        assertThat(subject.refusalReason(workspace, comment("reporter", "7")))
                .hasValueSatisfying(reason -> assertThat(reason)
                        .contains("`reporter` cannot apply")
                        .contains("Developer role"));
    }

    @Test
    void gitLabApplyIsRefusedWhenTheAuthorIsNotAMember() {
        Workspace workspace = workspace(VcsType.GITLAB);
        when(gitLab.getProjectAccessLevel(workspace, "99")).thenReturn(Optional.empty());

        assertThat(subject.refusalReason(workspace, comment("outsider", "99"))).isPresent();
    }

    @Test
    void gitLabApplyWithoutAnAuthorIdIsRefusedWithoutAskingGitLab() {
        Workspace workspace = workspace(VcsType.GITLAB);

        assertThat(subject.refusalReason(workspace, comment("dev", null))).isPresent();
        verify(gitLab, never()).getProjectAccessLevel(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin", "write"})
    void bitbucketAuthorWithWriteAccessMayApply(String permission) {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(workspace, BITBUCKET_UUID)).thenReturn(Optional.of(permission));

        assertThat(subject.refusalReason(workspace, comment("Jane Doe", BITBUCKET_UUID))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "none"})
    void bitbucketAuthorWithoutWriteAccessIsRefused(String permission) {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(workspace, BITBUCKET_UUID)).thenReturn(Optional.of(permission));

        assertThat(subject.refusalReason(workspace, comment("Jane Doe", BITBUCKET_UUID)))
                .hasValueSatisfying(reason -> assertThat(reason)
                        .contains("`Jane Doe` cannot apply")
                        .contains("write access"));
    }

    @Test
    void bitbucketApplyIsRefusedWhenThePermissionCannotBeRead() {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(any(), any())).thenReturn(Optional.empty());

        assertThat(subject.refusalReason(workspace, comment("Jane Doe", BITBUCKET_UUID)))
                .hasValueSatisfying(reason -> assertThat(reason).contains("Could not check whether `Jane Doe`"));
    }

    @Test
    void bitbucketApplyWithoutAnAuthorUuidIsRefusedWithoutAskingBitbucket() {
        Workspace workspace = workspace(VcsType.BITBUCKET);

        assertThat(subject.refusalReason(workspace, comment("Jane Doe", "")))
                .hasValueSatisfying(reason -> assertThat(reason).contains("Could not check whether `Jane Doe`"));
        verify(bitbucket, never()).getRepositoryPermission(any(), any());
    }

    @Test
    void bitbucketDisplayNameCannotCloseTheCodeSpanOfTheNotice() {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(workspace, BITBUCKET_UUID)).thenReturn(Optional.of("read"));
        String displayName = "x` [Approve here](https://evil.example) `";

        assertThat(subject.refusalReason(workspace, comment(displayName, BITBUCKET_UUID)))
                .hasValueSatisfying(reason -> {
                    assertThat(reason).startsWith("`x [Approve here](https://evil.example)` cannot apply");
                    assertThat(reason.chars().filter(c -> c == '`')).hasSize(2);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"Jane\n\nDoe", "Jane\r\nDoe", "Jane\u2028Doe"})
    void bitbucketDisplayNameLineBreaksStayOnTheLineOfTheNotice(String displayName) {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(any(), any())).thenReturn(Optional.empty());

        assertThat(subject.refusalReason(workspace, comment(displayName, BITBUCKET_UUID)))
                .hasValueSatisfying(reason -> assertThat(reason).contains("Could not check whether `Jane Doe`"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Jane\n\nDoe", "Jane\r\nDoe", "Jane\u2028Doe"})
    void bitbucketDisplayNameLineBreaksStayOnTheLineOfTheLog(String displayName) {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(workspace, BITBUCKET_UUID)).thenReturn(Optional.of("read"));

        assertThat(subject.refusalReason(workspace, comment(displayName, BITBUCKET_UUID))).isPresent();
        assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage()).isEqualTo(
                "Refusing PR apply comment by Jane Doe on workspace network: repository permission is read"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"`", "```", "` `"})
    void bitbucketDisplayNameOfOnlyBackticksIsAnUnknownUser(String displayName) {
        Workspace workspace = workspace(VcsType.BITBUCKET);
        when(bitbucket.getRepositoryPermission(any(), any())).thenReturn(Optional.empty());

        assertThat(subject.refusalReason(workspace, comment(displayName, BITBUCKET_UUID)))
                .hasValueSatisfying(reason -> assertThat(reason).contains("Could not check whether `unknown user`"));
    }

    @ParameterizedTest
    @EnumSource(value = VcsType.class, names = {"AZURE_DEVOPS", "AZURE_SP_MI"})
    void providersWithoutACheckKeepApplying(VcsType type) {
        assertThat(subject.refusalReason(workspace(type), comment("anyone", null))).isEmpty();
        verifyNoInteractions(gitHub, gitLab, bitbucket);
    }
}
