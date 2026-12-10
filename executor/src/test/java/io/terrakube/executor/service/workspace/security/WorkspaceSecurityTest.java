package io.terrakube.executor.service.workspace.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.configuration.ModuleMirrorProperties;
import io.terrakube.executor.configuration.ProviderMirrorProperties;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceSecurityTest {

    private static final String SECRET = Base64.getUrlEncoder().withoutPadding().encodeToString(
            "super-secret-key-that-is-at-least-256-bits-long-for-hmac-sha256!".getBytes(StandardCharsets.UTF_8));
    private static final String CREDENTIALS_FILE_NAME = "/.terraformrc";

    private WorkspaceSecurityImpl workspaceSecurity;
    private File terraformrcFile;

    @BeforeEach
    void setUp() {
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
        if (terraformrcFile.exists()) {
            FileUtils.deleteQuietly(terraformrcFile);
        }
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
    void anUnknownOrganizationNameWritesNoMirrorBlockAndStillWritesCredentials() throws Exception {
        mirrorSecurity("registry.example.com", "", true, "")
                .addTerraformCredentials("org-1", null, "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("credentials \"registry.example.com\""), content);
        assertFalse(content.contains("provider_installation"), content);
    }

    @Test
    void cleanTerraformCredentialsAlsoRemovesTheMirrorConfiguration() {
        mirrorSecurity("registry.example.com", "", false, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        assertTrue(terraformrcFile.exists());
        workspaceSecurity.cleanTerraformCredentials();
        assertFalse(terraformrcFile.exists());
    }

    private WorkspaceSecurityImpl moduleMirrorSecurity(List<String> hosts) {
        ProviderMirrorProperties providers = new ProviderMirrorProperties();
        providers.setEnabled(true);
        ModuleMirrorProperties modules = new ModuleMirrorProperties();
        modules.setEnabled(true);
        modules.setHosts(hosts);
        return new WorkspaceSecurityImpl(new RestClientProperties(), "registry.example.com", "https://api.example.com", "",
                new InternalSecretLoader(SECRET, null), providers, modules);
    }

    @Test
    void writesNoModuleHostBlockUnlessEnabled() throws Exception {
        mirrorSecurity("registry.example.com", "", true, "")
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertFalse(content.contains("host \""), content);
        assertFalse(content.contains("registry.terraform.io"), content);
    }

    @Test
    void moduleMirrorPointsEachHostsModulesAtTheRegistryWithTheJobToken() throws Exception {
        moduleMirrorSecurity(List.of("registry.terraform.io", " registry.opentofu.org "))
                .addTerraformCredentials("org-1", "a b", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("host \"registry.terraform.io\" {"), content);
        assertTrue(content.contains("\"modules.v1\" = \"https://registry.example.com/terraform/modules/mirror/v1/a%20b/registry.terraform.io/\""), content);
        assertTrue(content.contains("\"modules.v1\" = \"https://registry.example.com/terraform/modules/mirror/v1/a%20b/registry.opentofu.org/\""), content);
        assertTrue(content.contains("credentials \"registry.terraform.io\""), content);
        assertTrue(content.contains("credentials \"registry.opentofu.org\""), content);
        assertFalse(content.contains("providers.v1"), content);
        // Providers of the redirected hosts come from the mirror only; other hosts may still install directly.
        assertTrue(content.contains("include = [\"registry.terraform.io/*/*\", \"registry.opentofu.org/*/*\"]"), content);
        assertTrue(content.contains("exclude = [\"registry.terraform.io/*/*\", \"registry.opentofu.org/*/*\"]"), content);
    }

    @Test
    void invalidModuleMirrorHostsAreSkipped() throws Exception {
        moduleMirrorSecurity(List.of("bad\"host", "registry.terraform.io"))
                .addTerraformCredentials("org-1", "acme", "ws-1", "job-1", "step-1");
        String content = FileUtils.readFileToString(terraformrcFile, StandardCharsets.UTF_8);
        assertFalse(content.contains("bad"), content);
        assertTrue(content.contains("host \"registry.terraform.io\" {"), content);
    }
}
