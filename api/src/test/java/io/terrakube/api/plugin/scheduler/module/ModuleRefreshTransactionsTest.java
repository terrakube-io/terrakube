package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModuleRefreshTransactionsTest {

    @Test
    void storedErrorsDropUrlUserInfo() {
        assertThat(ModuleRefreshTransactions.withoutUserInfo(
                "other: https://oauth2:glpat-secret@gitlab.com/org/repo.git: not authorized, see http://bob@host/x"))
                .isEqualTo("other: https://gitlab.com/org/repo.git: not authorized, see http://host/x");
        assertThat(ModuleRefreshTransactions.withoutUserInfo("timeout: ssh://git@github.com/org/repo.git"))
                .isEqualTo("timeout: ssh://github.com/org/repo.git");
        assertThat(ModuleRefreshTransactions.withoutUserInfo("no_tags: The repository has no tags."))
                .isEqualTo("no_tags: The repository has no tags.");
    }

    @Test
    void findWebhookEligibleBySourceExcludesModulesWithForeignOrMissingVcsOrganization() {
        ModuleRepository moduleRepository = mock(ModuleRepository.class);
        ModuleRefreshTransactions transactions = new ModuleRefreshTransactions(
                mock(RegistryChangeFeed.class),
                moduleRepository,
                mock(ModuleVersionRepository.class),
                mock(ModuleLatestVersion.class),
                new ModuleRefreshProperties(),
                mock(org.quartz.Scheduler.class));

        Organization orgA = new Organization();
        orgA.setId(UUID.randomUUID());
        Organization orgB = new Organization();
        orgB.setId(UUID.randomUUID());

        String repo = "https://github.com/acme/network";

        Vcs vcsA = new Vcs();
        vcsA.setVcsType(VcsType.GITHUB);
        vcsA.setOrganization(orgA);
        Module sameOrg = new Module();
        sameOrg.setId(UUID.randomUUID());
        sameOrg.setSource(repo + ".git");
        sameOrg.setOrganization(orgA);
        sameOrg.setVcs(vcsA);

        Vcs vcsB = new Vcs();
        vcsB.setVcsType(VcsType.GITHUB);
        vcsB.setOrganization(orgB);
        Module foreignOrg = new Module();
        foreignOrg.setId(UUID.randomUUID());
        foreignOrg.setSource(repo + ".git");
        foreignOrg.setOrganization(orgA);
        foreignOrg.setVcs(vcsB);

        Vcs vcsNoOrg = new Vcs();
        vcsNoOrg.setVcsType(VcsType.GITHUB);
        Module missingVcsOrg = new Module();
        missingVcsOrg.setId(UUID.randomUUID());
        missingVcsOrg.setSource(repo + ".git");
        missingVcsOrg.setOrganization(orgA);
        missingVcsOrg.setVcs(vcsNoOrg);

        Module missingModuleOrg = new Module();
        missingModuleOrg.setId(UUID.randomUUID());
        missingModuleOrg.setSource(repo + ".git");
        missingModuleOrg.setVcs(vcsA);

        when(moduleRepository.findByNormalizedSourceAndVcsTypes(RepoUrlNormalizer.lookupKey(repo),
                ModuleRefreshTransactions.WEBHOOK_VCS_TYPES))
                .thenReturn(List.of(sameOrg, foreignOrg, missingVcsOrg, missingModuleOrg));

        assertThat(transactions.findWebhookEligibleBySource(repo))
                .extracting(Module::getId)
                .containsExactly(sameOrg.getId());
    }
}
