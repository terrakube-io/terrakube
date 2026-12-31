package io.terrakube.api.plugin.vcs;

import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VcsApiUrlValidatorTest {

    private static Vcs vcsWithApiUrl(String apiUrl) {
        Vcs vcs = new Vcs();
        vcs.setApiUrl(apiUrl);
        return vcs;
    }

    @Test
    void acceptsProviderDefaultsAndHttpsOrigins() {
        assertTrue(VcsApiUrlValidator.isValidHttpBaseUrl(null));
        assertTrue(VcsApiUrlValidator.isValidHttpBaseUrl(""));
        assertTrue(VcsApiUrlValidator.isValidHttpBaseUrl("https://git.example.com/base"));
        assertTrue(VcsApiUrlValidator.isValidHttpBaseUrl("https://git.example.com:8443/company/api/v4/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:3000"})
    void loopbackHttpRequiresExplicitDevelopmentOptIn(String url) {
        Vcs vcs = vcsWithApiUrl(url);
        MockEnvironment environment = new MockEnvironment();
        assertFalse(VcsApiUrlValidator.isValidHttpBaseUrl(url));
        assertTrue(new VcsUrlPolicy("", true, environment).validationError(vcs).isPresent());
        environment.setActiveProfiles("dev");
        assertTrue(new VcsUrlPolicy("", false, environment).validationError(vcs).isPresent());
        VcsUrlPolicy development = new VcsUrlPolicy("", true, environment);
        assertTrue(development.validationError(vcs).isEmpty());
        vcs.setEndpoint("http://git.example.com");
        assertTrue(development.validationError(vcs).isPresent());
    }

    @Test
    void redirectsUseTheConfiguredUiOriginOrStayOnTheCallback() {
        var policy = new VcsUrlPolicy("https://ui.example.com/ui/", false, new MockEnvironment());
        assertTrue(policy.isValidRedirect(null));
        assertTrue(policy.isValidRedirect("   "));
        assertTrue(policy.isValidRedirect("https://UI.EXAMPLE.COM:443/ui/settings?tab=vcs"));
        assertFalse(policy.isValidRedirect("https://other.example.com/"));
        assertFalse(policy.isValidRedirect("http://ui.example.com/"));
        assertFalse(policy.isValidRedirect("https://ui.example.com:8443/"));
        assertFalse(policy.isValidRedirect("https://@ui.example.com/"));
        assertFalse(policy.isValidRedirect("//ui.example.com/"));
        assertFalse(policy.isValidRedirect("/settings"));
        assertFalse(policy.isValidRedirect("not a URL"));
        assertFalse(new VcsUrlPolicy("", false, new MockEnvironment()).isValidRedirect("https://ui.example.com/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "/relative/provider",
            "https://user:password@git.example.com",
            "https://@git.example.com",
            "https://:@git.example.com",
            "http://git.example.com",
            "https://git.example.com:70000",
            "https://git.example.com?query=value",
            "https://git.example.com/#fragment",
            "not a URL"
    })
    void rejectsNonHttpOrAmbiguousBaseUrls(String baseUrl) {
        assertFalse(VcsApiUrlValidator.isValidHttpBaseUrl(baseUrl));
    }

    @Test
    void allowsExactOriginAndSubpathsForGithub() {
        Vcs vcs = vcsWithApiUrl("https://api.github.com");

        assertTrue(VcsApiUrlValidator.isAllowedForVcs(vcs, "https://api.github.com/repos/org/repo/pulls/1/files"));
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(vcs, "https://API.GITHUB.COM:443/repos/org/repo/pulls/1"));
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(vcs, "https://api.github.com"));
    }

    @Test
    void allowsConfiguredSubpathAndBitbucketCommitRanges() {
        Vcs ghe = vcsWithApiUrl("https://ghe.internal/api/v3/");
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3/repos/org/repo/pulls/42"));
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3"));

        Vcs bitbucket = vcsWithApiUrl("https://api.bitbucket.org/2.0");
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(bitbucket,
                "https://api.bitbucket.org/2.0/repositories/org/repo/diff/abc123..def456"));
    }

    @Test
    void allowsLocalhostWireMockWithMatchingPort() {
        Vcs wireMock = vcsWithApiUrl("http://localhost:18080");

        assertTrue(VcsApiUrlValidator.isAllowedForVcs(wireMock, "http://localhost:18080/repos/org/repo/pulls/1"));
        assertTrue(VcsApiUrlValidator.isAllowedForVcs(wireMock, "http://localhost:18080/2.0/repositories/org/repo/diff/a..b"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(wireMock, "http://localhost:18081/repos/org/repo/pulls/1"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "https://attacker.example/repos/org/repo/pulls/1",
            "https://api.github.com.evil.com/repos/org/repo/pulls/1",
            "https://evil-api.github.com/repos/org/repo/pulls/1",
            "https://api.github.com@attacker.example/repos/org/repo/pulls/1",
            "https://user:pass@api.github.com/repos/org/repo/pulls/1",
            "http://api.github.com/repos/org/repo/pulls/1",
            "https://api.github.com:8443/repos/org/repo/pulls/1",
            "file:///etc/passwd",
            "/repos/org/repo/pulls/1",
            "https://api.github.com/repos/../secret",
            "https://api.github.com/repos/%2e%2e/secret",
            "https://api.github.com/repos/\\evil",
            "https://api.github.com/repos/%5cevil",
            "https://api.github.com/repos/org/repo#fragment",
            "https://api.github.com/repos/org/repo\r\nX-Injected: true"
    })
    void blocksUntrustedOrMalformedUrls(String candidate) {
        Vcs vcs = vcsWithApiUrl("https://api.github.com");

        assertFalse(VcsApiUrlValidator.isAllowedForVcs(vcs, candidate),
                "Expected URL to be blocked: " + candidate);
    }

    @Test
    void blocksSiblingBasePathAndOutsideBasePath() {
        Vcs ghe = vcsWithApiUrl("https://ghe.internal/api/v3");

        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3evil/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/other/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3/../other"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3/.%2e/.%2e/admin"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3/%2e./x"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api/v3/%2e/x"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api%2Fv3/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(ghe, "https://ghe.internal/api%2fv3/repos/org/repo"));
    }

    @Test
    void failsClosedWhenVcsOrApiUrlIsMissing() {
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(null, "https://api.github.com/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(new Vcs(), "https://api.github.com/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(vcsWithApiUrl("   "), "https://api.github.com/repos/org/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedForVcs(vcsWithApiUrl("https://user@api.github.com"),
                "https://api.github.com/repos/org/repo"));
    }

    @Test
    void isSameOriginChecksSchemeHostPortAndUserInfo() {
        URI expected = URI.create("https://api.github.com");

        assertTrue(VcsApiUrlValidator.isSameOrigin(expected, URI.create("https://api.github.com:443/path")));
        assertFalse(VcsApiUrlValidator.isSameOrigin(expected, URI.create("http://api.github.com/path")));
        assertFalse(VcsApiUrlValidator.isSameOrigin(expected, URI.create("https://api.github.com:8443/path")));
        assertFalse(VcsApiUrlValidator.isSameOrigin(expected, URI.create("https://api.github.com@evil.com/path")));
        assertFalse(VcsApiUrlValidator.isSameOrigin(null, URI.create("https://api.github.com")));
    }

    private static Vcs vcs(VcsType type, String endpoint, String apiUrl) {
        Vcs vcs = new Vcs();
        vcs.setVcsType(type);
        vcs.setEndpoint(endpoint);
        vcs.setApiUrl(apiUrl);
        return vcs;
    }

    @Test
    void gitSourceGithubCloudAllowsOnlyGithubComHttps() {
        Vcs github = vcs(VcsType.GITHUB, "https://github.com", "https://api.github.com");

        assertTrue(VcsApiUrlValidator.isAllowedGitSource(github, "https://github.com/acme/x.git"));
        assertTrue(VcsApiUrlValidator.isAllowedGitSource(github, "https://GitHub.com/acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "http://github.com/acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "https://evil.example.com/acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "https://github.com@evil.example.com/acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "https://github.com.evil.example.com/acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "git@evil.example.com:acme/x.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, "file:///tmp/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(github, null));
    }

    @Test
    void gitSourceEmptyUrlsFallBackToProviderDefaults() {
        assertTrue(VcsApiUrlValidator.isAllowedGitSource(vcs(VcsType.GITHUB, null, null), "https://github.com/o/r.git"));
        assertTrue(VcsApiUrlValidator.isAllowedGitSource(vcs(VcsType.GITLAB, "", null), "https://gitlab.com/o/r.git"));
        assertTrue(VcsApiUrlValidator.isAllowedGitSource(vcs(VcsType.BITBUCKET, null, null), "https://user@bitbucket.org/w/r.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(vcs(VcsType.PUBLIC, null, null), "https://github.com/o/r.git"));
    }

    @Test
    void gitSourceSelfHostedProvidersUseTheirConfiguredHost() {
        Vcs enterprise = vcs(VcsType.GITHUB, "https://ghe.example.com", "https://ghe.example.com/api/v3");

        assertTrue(VcsApiUrlValidator.isAllowedGitSource(enterprise, "https://ghe.example.com/o/r.git"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(enterprise, "https://github.com/o/r.git"));
    }

    @Test
    void gitSourceAzureDevOpsAllowsDevAzureComAndLegacyOrganizationHosts() {
        Vcs azure = vcs(VcsType.AZURE_SP_MI, "https://app.vssps.visualstudio.com", "https://dev.azure.com");

        assertTrue(VcsApiUrlValidator.isAllowedGitSource(azure, "https://org@dev.azure.com/org/project/_git/repo"));
        assertTrue(VcsApiUrlValidator.isAllowedGitSource(azure, "https://org.visualstudio.com/project/_git/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(azure, "https://evilvisualstudio.com/project/_git/repo"));
        assertFalse(VcsApiUrlValidator.isAllowedGitSource(azure, "https://visualstudio.com/project/_git/repo"));
    }
}
