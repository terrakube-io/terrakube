package io.terrakube.common.vcs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VcsGitSourceValidatorTest {

    @Test
    void githubCloudAllowsOnlyGithubComHttps() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "https://github.com/acme/mod.git"));
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "https://GitHub.com/acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "http://github.com/acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "https://evil.example.com/acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "https://github.com@evil.example.com/acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "https://github.com.evil.example.com/acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "git@evil.example.com:acme/mod.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", "file:///tmp/repo"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://github.com", "https://api.github.com", null));
    }

    @Test
    void emptyUrlsFallBackToProviderDefaults() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource("GITHUB", null, null, "https://github.com/o/r.git"));
        assertTrue(VcsGitSourceValidator.isAllowedGitSource("GITLAB", "", null, "https://gitlab.com/o/r.git"));
        assertTrue(VcsGitSourceValidator.isAllowedGitSource("BITBUCKET", null, null, "https://user@bitbucket.org/w/r.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource("PUBLIC", null, null, "https://github.com/o/r.git"));
    }

    @Test
    void selfHostedProvidersUseTheirConfiguredHost() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://ghe.example.com", "https://ghe.example.com/api/v3", "https://ghe.example.com/o/r.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://ghe.example.com", "https://ghe.example.com/api/v3", "https://github.com/o/r.git"));
    }

    @Test
    void selfHostedWithOnlyOneUrlConfiguredDoesNotFallBackToCloudDefaults() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://ghe.example.com", null, "https://ghe.example.com/o/r.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://ghe.example.com", null, "https://github.com/o/r.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITHUB", "https://ghe.example.com", "", "https://github.com/o/r.git"));

        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "GITLAB", null, "https://gitlab.internal.example.com/api/v4", "https://gitlab.internal.example.com/o/r.git"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "GITLAB", null, "https://gitlab.internal.example.com/api/v4", "https://gitlab.com/o/r.git"));
    }

    @Test
    void azureDevOpsAllowsDevAzureComAndLegacyOrganizationHosts() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_SP_MI", "https://app.vssps.visualstudio.com", "https://dev.azure.com",
                "https://org@dev.azure.com/org/project/_git/repo"));
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_SP_MI", "https://app.vssps.visualstudio.com", "https://dev.azure.com",
                "https://org.visualstudio.com/project/_git/repo"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_SP_MI", "https://app.vssps.visualstudio.com", "https://dev.azure.com",
                "https://evilvisualstudio.com/project/_git/repo"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_SP_MI", "https://app.vssps.visualstudio.com", "https://dev.azure.com",
                "https://visualstudio.com/project/_git/repo"));

        List<String> cloudHosts = VcsGitSourceValidator.allowedGitHosts("AZURE_SP_MI", null, null);
        assertTrue(cloudHosts.contains("*.visualstudio.com"));
        assertFalse(cloudHosts.contains(".visualstudio.com"));
    }

    @Test
    void selfHostedAzureDevOpsServerDoesNotAllowVisualStudioCloudWildcard() {
        assertTrue(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_DEVOPS", "https://tfs.internal.example.com", "https://tfs.internal.example.com/api",
                "https://tfs.internal.example.com/org/project/_git/repo"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_DEVOPS", "https://tfs.internal.example.com", "https://tfs.internal.example.com/api",
                "https://org.visualstudio.com/project/_git/repo"));
        assertFalse(VcsGitSourceValidator.isAllowedGitSource(
                "AZURE_DEVOPS", "https://tfs.internal.example.com", "https://tfs.internal.example.com/api",
                "https://dev.azure.com/org/project/_git/repo"));
    }
}
