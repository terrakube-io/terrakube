package io.terrakube.api.plugin.vcs;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RepoUrlNormalizerTest {

    @Test
    void lookupKeyPreservesCaseInsensitiveMatchesAcrossLocales() {
        String legacyUrl = "https://gıthub.com/org/id";
        String source = RepoUrlNormalizer.normalize("https://GITHUB.COM/ORG/ID.git");
        assertThat(legacyUrl).isEqualToIgnoringCase(source);
        assertThat(RepoUrlNormalizer.lookupKey(legacyUrl)).isEqualTo(RepoUrlNormalizer.lookupKey(source));
        assertThat(RepoUrlNormalizer.lookupKey(null)).isNull();
    }

    @Test
    void caseEquivalentGreekMarksMatchBeforeCanonicalReordering() {
        String webhook = "https://git.example.test/org/a\u03b9\u0301";
        String source = "https://git.example.test/org/a\u0345\u0301.git";

        assertThat(RepoUrlNormalizer.matchesSource(webhook, source)).isTrue();
        assertThat(RepoUrlNormalizer.lookupKey(webhook)).isEqualTo(RepoUrlNormalizer.sourceLookupKey(source));
    }

    @Test
    void lookupKeysAreBoundedEvenWhenUnicodeLowercasingExpandsTheSource() {
        String source = "https://git.example.test/org/" + "İ".repeat(900) + ".git";
        assertThat(RepoUrlNormalizer.sourceLookupKey(source)).matches("[0-9a-f]{64}");
        assertThat(RepoUrlNormalizer.sourceLookupKey(null)).isNull();
    }

    @Test
    void indexesLegacyLocaleVariantsWithoutTreatingTheKeyAsTheRepository() {
        String base = "https://git.example.test/org/";
        String source = base + "İD.git";
        for (String persisted : new String[] {base + "id", base + "i\u0307d"}) {
            assertThat(RepoUrlNormalizer.lookupKey(persisted)).isEqualTo(RepoUrlNormalizer.sourceLookupKey(source));
            assertThat(RepoUrlNormalizer.matchesSource(persisted, source)).isTrue();
        }
        assertThat(RepoUrlNormalizer.lookupKey(base + "i\u0307\u0300"))
                .isEqualTo(RepoUrlNormalizer.sourceLookupKey(base + "Ì.git"));
        assertThat(RepoUrlNormalizer.matchesSource(base + "i\u0307\u0300", base + "Ì.git")).isTrue();
        assertThat(RepoUrlNormalizer.matchesSource(base + "infra.gıt", base + "infra.GIT")).isTrue();
        assertThat(RepoUrlNormalizer.matchesSource(base + "infra", base + "infra.git.git")).isFalse();
        assertThat(RepoUrlNormalizer.matchesSource(base + "infra.git", base + "infra.git.git")).isTrue();
        assertThat(RepoUrlNormalizer.matchesSource(base + "infra", null)).isFalse();
    }

    @Test
    void trailingSlashRemoved() {
        assertThat(RepoUrlNormalizer.normalize("https://github.com/org/repo/"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void gitSuffixStripped() {
        assertThat(RepoUrlNormalizer.normalize("https://github.com/org/repo.git"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void mixedCaseLowered() {
        assertThat(RepoUrlNormalizer.normalize("https://GitHub.Com/Org/Repo"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void nullReturnsNull() {
        assertThat(RepoUrlNormalizer.normalize(null)).isNull();
    }

    @Test
    void alreadyNormalizedReturnsSame() {
        assertThat(RepoUrlNormalizer.normalize("https://github.com/org/repo"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void httpsUrlNormalized() {
        assertThat(RepoUrlNormalizer.normalize("HTTPS://GITHUB.COM/ORG/REPO.GIT"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void httpUrlNormalized() {
        assertThat(RepoUrlNormalizer.normalize("HTTP://github.com/org/repo.git"))
                .isEqualTo("http://github.com/org/repo");
    }

    @Test
    void nestedPathsPreserved() {
        assertThat(RepoUrlNormalizer.normalize("https://gitlab.com/group/subgroup/repo"))
                .isEqualTo("https://gitlab.com/group/subgroup/repo");
    }

    @Test
    void trailingSlashAndGitCombined() {
        assertThat(RepoUrlNormalizer.normalize("https://github.com/org/repo.git/"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    void whitespaceTrimmed() {
        assertThat(RepoUrlNormalizer.normalize("  https://github.com/org/repo  "))
                .isEqualTo("https://github.com/org/repo");
    }

    // Azure DevOps URL normalization tests

    @Test
    void azureDevOpsUserinfoStripped() {
        assertThat(RepoUrlNormalizer.normalize("https://org@dev.azure.com/org/proj/_git/repo"))
                .isEqualTo("https://dev.azure.com/org/proj/repo");
    }

    @Test
    void azureDevOpsGitSegmentRemoved() {
        assertThat(RepoUrlNormalizer.normalize("https://dev.azure.com/org/proj/_git/repo"))
                .isEqualTo("https://dev.azure.com/org/proj/repo");
    }

    @Test
    void azureDevOpsCombinedUserinfoGitSuffix() {
        assertThat(RepoUrlNormalizer.normalize("https://org@dev.azure.com/org/proj/_git/repo.git"))
                .isEqualTo("https://dev.azure.com/org/proj/repo");
    }

    @Test
    void azureDevOpsPlainUrlUnchanged() {
        assertThat(RepoUrlNormalizer.normalize("https://dev.azure.com/org/proj/repo"))
                .isEqualTo("https://dev.azure.com/org/proj/repo");
    }

    @Test
    void azureDevOpsVisualStudioGitSegmentRemoved() {
        assertThat(RepoUrlNormalizer.normalize("https://org.visualstudio.com/proj/_git/repo"))
                .isEqualTo("https://org.visualstudio.com/proj/repo");
    }

    @Test
    void azureDevOpsCoalesceDifferentForms() {
        String form1 = RepoUrlNormalizer.normalize("https://org@dev.azure.com/org/proj/_git/repo");
        String form2 = RepoUrlNormalizer.normalize("https://dev.azure.com/org/proj/repo");
        String form3 = RepoUrlNormalizer.normalize("https://dev.azure.com/org/proj/_git/repo.git");
        assertThat(form1).isEqualTo(form2).isEqualTo(form3);
    }
}
