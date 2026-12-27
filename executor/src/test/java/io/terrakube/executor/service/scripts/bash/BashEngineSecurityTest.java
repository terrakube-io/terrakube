package io.terrakube.executor.service.scripts.bash;

import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BashEngineSecurityTest {

    private WorkspaceSecurity workspaceSecurity;
    private BashEngine bashEngine;
    private final org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor processExecutor =
            io.terrakube.executor.configuration.ExecutorThreadPoolConfiguration.createProcessLauncherExecutor();

    @TempDir
    File tempDir;

    @BeforeEach
    void setUp() {
        workspaceSecurity = mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateAccessToken(anyInt(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("mock-token");
        bashEngine = new BashEngine(workspaceSecurity, "http://localhost:8080", processExecutor);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        processExecutor.shutdown();
    }

    private TerraformJob createTestJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-123");
        job.setWorkspaceId("ws-123");
        job.setJobId("1");
        job.setStepId("step-1");
        job.setTerraformVersion("1.5.0");
        job.setSource("https://github.com/test/repo");
        job.setBranch("main");
        job.setEnvironmentVariables(new HashMap<>());
        job.setVariables(new HashMap<>());
        return job;
    }

    @Test
    void testSshPrivateKeyNeverExposedAsAccessTokenInBashEnvironment() {
        TerraformJob job = createTestJob();
        job.setVcsType("SSH~id_rsa");
        job.setAccessToken("-----BEGIN OPENSSH PRIVATE KEY-----SECRET-----END OPENSSH PRIVATE KEY-----");

        String script = "if [ \"$accessToken\" = \"\" ]; then\n" +
                "  echo 'SSH_KEY_PROTECTION_PASSED: accessToken is empty'\n" +
                "else\n" +
                "  echo \"LEAK: $accessToken\"\n" +
                "  exit 1\n" +
                "fi\n";
        AtomicReference<String> outputRef = new AtomicReference<>();

        boolean result = bashEngine.execute(job, script, tempDir, outputRef::set);

        assertTrue(result, "Bash script execution should succeed without leaking SSH key");
        assertNotNull(outputRef.get());
        assertTrue(outputRef.get().contains("SSH_KEY_PROTECTION_PASSED: accessToken is empty"));
    }

    @Test
    void testAccessTokenPassedWhenNotSsh() {
        TerraformJob job = createTestJob();
        job.setVcsType("GITHUB");
        job.setAccessToken("ghs_scoped_token_123");

        String script = "echo \"TOKEN: $accessToken\"\n";
        AtomicReference<String> outputRef = new AtomicReference<>();

        boolean result = bashEngine.execute(job, script, tempDir, outputRef::set);

        assertTrue(result, "Bash script execution should succeed");
        assertNotNull(outputRef.get());
        assertTrue(outputRef.get().contains("TOKEN: ghs_scoped_token_123"));
    }

    @Test
    void testPrivateExtensionRepoTokenStrippedFromBashEnvironment() {
        TerraformJob job = createTestJob();
        job.setVcsType("GITHUB");
        job.getEnvironmentVariables().put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", "secret-ext-token");

        String script = "if [ -z \"${TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN:-}\" ]; then\n" +
                "  echo 'EXT_TOKEN_STRIPPED'\n" +
                "else\n" +
                "  echo \"LEAK: $TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN\"\n" +
                "  exit 1\n" +
                "fi\n";
        AtomicReference<String> outputRef = new AtomicReference<>();

        boolean result = bashEngine.execute(job, script, tempDir, outputRef::set);

        assertTrue(result, "Bash script must not see TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN");
        assertNotNull(outputRef.get());
        assertTrue(outputRef.get().contains("EXT_TOKEN_STRIPPED"));
    }

    @Test
    void customScriptReceivesOneTemporaryRegistryConfig() throws Exception {
        TerraformJob job = createTestJob();
        job.setType("customScripts");
        var file = java.nio.file.Files.createTempFile(tempDir.toPath(), "registry", ".tfrc");
        when(workspaceSecurity.initCredentials(job)).thenReturn(file);
        var output = new AtomicReference<String>();
        assertTrue(bashEngine.execute(job, "test -f \"$TF_CLI_CONFIG_FILE\" && echo config-found", tempDir, output::set));
        assertTrue(output.get().contains("config-found"));
        org.mockito.Mockito.verify(workspaceSecurity).initCredentials(job);
        assertTrue(java.nio.file.Files.notExists(file));
    }

    @Test
    void rejectionHookDoesNotRequestRegistryCredentials() throws Exception {
        TerraformJob job = createTestJob();
        job.setType("approval");
        assertTrue(bashEngine.execute(job, "test -z \"${TF_CLI_CONFIG_FILE:-}\"", tempDir, ignored -> {}));
        org.mockito.Mockito.verify(workspaceSecurity, org.mockito.Mockito.never()).initCredentials(job);
    }
}
