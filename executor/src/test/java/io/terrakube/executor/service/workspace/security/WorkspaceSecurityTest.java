package io.terrakube.executor.service.workspace.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.configuration.ProviderMirrorProperties;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import javax.crypto.SecretKey;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WorkspaceSecurityTest {

    private static final String SECRET = Base64.getUrlEncoder().withoutPadding().encodeToString(
            "super-secret-key-that-is-at-least-256-bits-long-for-hmac-sha256!".getBytes(StandardCharsets.UTF_8));
    private static final String CREDENTIALS_FILE_NAME = "/.terraformrc";

    private WorkspaceSecurityImpl workspaceSecurity;
    private File terraformrcFile;
    private String originalHome;

    @BeforeEach
    void setUp(@TempDir File home) {
        originalHome = System.setProperty("user.home", home.getAbsolutePath());
        RestClientProperties clientProperties = new RestClientProperties();
        workspaceSecurity = new WorkspaceSecurityImpl(
                clientProperties,
                "registry.example.com",
                "https://api.example.com",
                SECRET
        );
        terraformrcFile = new File(
                FilenameUtils.separatorsToSystem(
                        FileUtils.getUserDirectoryPath().concat(CREDENTIALS_FILE_NAME)
                )
        );
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", originalHome);
    }

    @Test
    void generatesScopedTokenWithExpectedClaimsAndLifetime() {
        String token = workspaceSecurity.generateAccessToken(60, "org-1", "ws-1", "job-1", "step-1");
        assertNotNull(token);

        SecretKey key = Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(SECRET));
        Claims claims = Jwts.parser()
                .setSigningKey(key)
                .build()
                .parseClaimsJws(token)
                .getBody();

        assertEquals("TerrakubeInternal", claims.getIssuer());
        assertEquals("TerrakubeInternal (EXECUTOR)", claims.getSubject());
        assertEquals("org-1", claims.get("organizationId"));
        assertEquals("ws-1", claims.get("workspaceId"));
        assertEquals("job-1", claims.get("jobId"));
        assertEquals("step-1", claims.get("stepId"));
        assertEquals("job-1-step-1", claims.getId());

        long lifetimeMinutes = (claims.getExpiration().getTime() - claims.getIssuedAt().getTime()) / (60 * 1000);
        assertEquals(60, lifetimeMinutes);
    }

    @Test
    void addAndCleanTerraformCredentialsLifecycle() throws Exception {
        workspaceSecurity.addTerraformCredentials("org-1", "ws-1", "job-1", "step-1");

        assertTrue(terraformrcFile.exists(), "~/.terraformrc must exist after adding credentials");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("registry.example.com"));
        assertTrue(content.contains("api.example.com"));

        workspaceSecurity.cleanTerraformCredentials();

        assertFalse(terraformrcFile.exists(), "~/.terraformrc must be deleted after cleanTerraformCredentials");
    }

    @Test
    void cleanTerraformCredentialsIsIdempotentWhenFileDoesNotExist() {
        if (terraformrcFile.exists()) {
            FileUtils.deleteQuietly(terraformrcFile);
        }
        workspaceSecurity.cleanTerraformCredentials();
        assertFalse(terraformrcFile.exists());
    }

    @Test
    void writesOneCredentialsBlockWhenRegistryAndApiShareAHost() throws Exception {
        WorkspaceSecurityImpl singleDomain = new WorkspaceSecurityImpl(
                new RestClientProperties(), "app.example.com", "https://app.example.com/api", SECRET);
        singleDomain.addTerraformCredentials("org-1", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertEquals(1, content.split("credentials \"app.example.com\"", -1).length - 1, content);
    }

    @Test
    void writesOneCredentialsBlockWhenTheSharedHostHasAPort() throws Exception {
        WorkspaceSecurityImpl singleDomain = new WorkspaceSecurityImpl(
                new RestClientProperties(), "localhost:8443", "https://localhost:8443/api", SECRET);
        singleDomain.addTerraformCredentials("org-1", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertEquals(1, content.split("credentials \"", -1).length - 1, content);
    }

    @Test
    void writesBothCredentialsBlocksInSplitDomain() throws Exception {
        workspaceSecurity.addTerraformCredentials("org-1", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("credentials \"registry.example.com\""), content);
        assertTrue(content.contains("credentials \"api.example.com\""), content);
    }

    @Test
    void registryDomainFallsBackToPublicUrlHost() {
        assertEquals("registry.example.com",
                WorkspaceSecurityImpl.resolveRegistryDomain("registry.example.com", "https://app.example.com"));
        assertEquals("app.example.com", WorkspaceSecurityImpl.resolveRegistryDomain("", "https://app.example.com"));
        assertEquals("localhost:8443", WorkspaceSecurityImpl.resolveRegistryDomain(null, "https://localhost:8443"));
        assertThrows(IllegalStateException.class, () -> WorkspaceSecurityImpl.resolveRegistryDomain("", ""));
    }

    private WorkspaceSecurityImpl mirrorSecurity(String registryDomain, String publicUrl, boolean only, String registryUrl) {
        ProviderMirrorProperties mirror = new ProviderMirrorProperties();
        mirror.setEnabled(true);
        mirror.setOnly(only);
        mirror.setRegistryUrl(registryUrl);
        return new WorkspaceSecurityImpl(new RestClientProperties(), registryDomain, "https://api.example.com", publicUrl,
                new InternalSecretLoader(SECRET, null), mirror);
    }

    @Test
    void writesNoMirrorBlockUnlessEnabled() throws Exception {
        workspaceSecurity.addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertFalse(content.contains("provider_installation"), content);
    }

    @Test
    void writesTheOrganizationMirrorWithADirectFallback() throws Exception {
        mirrorSecurity("registry.example.com", "", false, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("credentials \"registry.example.com\""), content);
        assertTrue(content.contains("url = \"https://registry.example.com/terraform/providers/mirror/v1/acme/\""), content);
        assertTrue(content.contains("direct {"), content);
    }

    @Test
    void mirrorOnlyModeLeavesOutTheDirectFallback() throws Exception {
        mirrorSecurity("registry.example.com", "", true, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("network_mirror"), content);
        assertFalse(content.contains("direct"), content);
    }

    @Test
    void singleDomainMirrorUsesThePrivateRegistryPrefix() throws Exception {
        mirrorSecurity("", "https://app.example.com", false, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("url = \"https://app.example.com/api/private-registry/terraform/providers/mirror/v1/acme/\""), content);
    }

    @Test
    void explicitMirrorRegistryUrlWinsAndTrailingSlashesAreDropped() throws Exception {
        mirrorSecurity("registry.example.com", "", false, "https://mirror.example.com/base//")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("url = \"https://mirror.example.com/base/terraform/providers/mirror/v1/acme/\""), content);
    }

    @Test
    void organizationNameIsEncodedInTheMirrorUrl() throws Exception {
        mirrorSecurity("registry.example.com", "", false, "")
                .addTerraformCredentials("org-1", "a b\"c", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("/mirror/v1/a%20b%22c/"), content);
    }

    @Test
    void anUnknownOrganizationNameAllowsDirectInstallationOnlyWhenConfigured() throws Exception {
        mirrorSecurity("registry.example.com", "", false, "")
                .addTerraformCredentials("org-1", null, "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("credentials \"registry.example.com\""), content);
        assertFalse(content.contains("provider_installation"), content);
    }

    @Test
    void mirrorOnlyRejectsAnUnknownOrganizationBeforeWritingCredentials() {
        var security = mirrorSecurity("registry.example.com", "", true, "");
        assertThrows(IllegalStateException.class,
                () -> security.addTerraformCredentials("org-1", null, "ws-1", "job-1", "step-1"));
        assertFalse(terraformrcFile.exists());

        var job = new io.terrakube.executor.service.mode.TerraformJob();
        job.setOrganizationName(" ");
        var manager = org.mockito.Mockito.mock(ExecutorTokenManager.class);
        security.setExecutorTokenManager(manager);
        security.setBootstrapAuthEnabled(true);
        assertThrows(IllegalStateException.class, () -> security.initCredentials(job));
        org.mockito.Mockito.verifyNoInteractions(manager);
    }

    @Test
    void mirrorOnlyStopsSetupIfTheConfigCannotBeWritten() {
        assertTrue(terraformrcFile.mkdir());
        var security = mirrorSecurity("registry.example.com", "", true, "");
        assertThrows(IllegalStateException.class,
                () -> security.addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1"));
    }

    @Test
    void cleanTerraformCredentialsAlsoRemovesTheMirrorConfiguration() {
        mirrorSecurity("registry.example.com", "", false, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        assertTrue(terraformrcFile.exists());
        workspaceSecurity.cleanTerraformCredentials();
        assertFalse(terraformrcFile.exists());
    }

    @Test
    void temporaryConfigsSeparateRegistryAndRemoteStateEvenOnOneHost() throws Exception {
        var job = new io.terrakube.executor.service.mode.TerraformJob();
        job.setWorkspaceId("ws");
        job.setJobId("42");
        job.setStepId("step");
        var manager = org.mockito.Mockito.mock(ExecutorTokenManager.class);
        org.mockito.Mockito.when(manager.runnerToken("registry", "ws", "42", "step")).thenReturn("registry-only");
        org.mockito.Mockito.when(manager.runnerToken("remote-state-read", "ws", "42", "step")).thenReturn("read-only");
        var singleHost = mirrorSecurity("", "https://public.example.com:9443", false, "");
        for (var security : java.util.List.of(workspaceSecurity, singleHost)) {
            assertNull(security.remoteStateCredentials(job));
            security.setBootstrapAuthEnabled(true);
            security.setExecutorTokenManager(manager);
            var init = security.initCredentials(job);
            var read = security.remoteStateCredentials(job);
            try {
                String registry = java.nio.file.Files.readString(init);
                String state = java.nio.file.Files.readString(read);
                assertTrue(registry.contains("registry-only"));
                assertFalse(registry.contains("read-only"));
                assertTrue(state.contains("read-only"));
                assertFalse(state.contains("registry-only"));
                assertTrue(state.contains(security == singleHost ? "public.example.com:9443" : "api.example.com"));
                assertFalse(state.contains("registry.example.com"));
            } finally {
                java.nio.file.Files.deleteIfExists(init);
                java.nio.file.Files.deleteIfExists(read);
            }
        }
    }
}
