package io.terrakube.executor.service.infracost;

import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.scripts.bash.BashEngine;
import io.terrakube.executor.service.scripts.groovy.GroovyEngine;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InfracostScriptEnvIsolationTest {

    @TempDir
    File tempDir;

    private WorkspaceSecurity workspaceSecurity;
    private final org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor processExecutor =
            io.terrakube.executor.configuration.ExecutorThreadPoolConfiguration.createProcessLauncherExecutor();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        processExecutor.shutdown();
    }

    @BeforeEach
    void setUp() {
        workspaceSecurity = mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateAccessToken(anyInt(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("mock-token");
    }

    @Test
    void testBashScriptCannotAccessInfracostSecrets() throws Exception {
        Files.writeString(tempDir.toPath().resolve(".terrakube_temp_env"),
                "INFRACOST_API_KEY=from-temp-env\nSAFE_TEMP_VAR=ok\n");

        TerraformJob job = baseJob();
        BashEngine bashEngine = new BashEngine(workspaceSecurity, "http://localhost:8080", processExecutor);

        StringBuilder out = new StringBuilder();
        String script = """
                echo "KEY=${INFRACOST_API_KEY:-UNSET}"
                echo "EP=${INFRACOST_PRICING_API_ENDPOINT:-UNSET}"
                echo "DASH=${INFRACOST_ENABLE_DASHBOARD:-UNSET}"
                echo "SAFE=${SAFE_TEMP_VAR:-UNSET}"
                echo "CUSTOM=${CUSTOM_VAR:-UNSET}"
                """;

        boolean success = bashEngine.execute(job, script, tempDir, line -> out.append(line).append('\n'));

        assertTrue(success, out.toString());
        String output = out.toString();
        assertTrue(output.contains("KEY=UNSET"), output);
        assertTrue(output.contains("EP=UNSET"), output);
        assertTrue(output.contains("DASH=UNSET"), output);
        assertTrue(output.contains("SAFE=ok"), output);
        assertTrue(output.contains("CUSTOM=allowed"), output);
        assertFalse(output.contains("ico-job-secret"));
    }

    @Test
    void testGroovyScriptCannotAccessInfracostSecrets() throws Exception {
        Files.writeString(tempDir.toPath().resolve(".terrakube_temp_env"),
                "INFRACOST_API_KEY=from-temp-env\n");

        TerraformJob job = baseJob();
        GroovyEngine groovyEngine = new GroovyEngine(workspaceSecurity, "http://localhost:8080", processExecutor);

        StringBuilder out = new StringBuilder();
        String script = """
                println "KEY=" + (System.getenv("INFRACOST_API_KEY") ?: "UNSET")
                println "EP=" + (System.getenv("INFRACOST_PRICING_API_ENDPOINT") ?: "UNSET")
                println "DASH=" + (System.getenv("INFRACOST_ENABLE_DASHBOARD") ?: "UNSET")
                println "CUSTOM=" + (System.getenv("CUSTOM_VAR") ?: "UNSET")
                """;

        boolean success = groovyEngine.execute(job, script, tempDir, line -> out.append(line).append('\n'));

        assertTrue(success, out.toString());
        String output = out.toString();
        assertTrue(output.contains("KEY=UNSET"), output);
        assertTrue(output.contains("EP=UNSET"), output);
        assertTrue(output.contains("DASH=UNSET"), output);
        assertTrue(output.contains("CUSTOM=allowed"), output);
        assertFalse(output.contains("ico-job-secret"));
    }

    @ParameterizedTest
    @CsvSource({"bash,true", "bash,false", "groovy,true", "groovy,false"})
    void scriptsUseWorkspaceAwsEnvironment(String runtime, boolean withDefault) throws Exception {
        TerraformJob job = baseJob();
        var dir = tempDir.toPath();
        var config = dir.resolve(withDefault ? "default.config" : "empty.config");
        job.setAwsProviderDefaultConfig(config);
        job.getEnvironmentVariables().put("AWS_ACCESS_KEY_ID", "ambient");
        job.getVariables().put("AWS_CONFIG_FILE", "other-config");
        Files.writeString(tempDir.toPath().resolve(".terrakube_temp_env"), "AWS_PROFILE=other-profile\n");

        var keys = List.of("AWS_CONFIG_FILE", "AWS_SHARED_CREDENTIALS_FILE", "AWS_EC2_METADATA_DISABLED",
                "AWS_ACCESS_KEY_ID", "AWS_PROFILE");
        StringBuilder script = new StringBuilder();
        StringBuilder output = new StringBuilder();
        boolean success;
        if (runtime.equals("bash")) {
            keys.forEach(key -> script.append("echo ").append(key).append("=$").append(key).append('\n'));
            success = new BashEngine(workspaceSecurity, "http://localhost:8080", processExecutor)
                    .execute(job, script.toString(), tempDir, line -> output.append(line).append('\n'));
        } else {
            keys.forEach(key -> script.append("println '").append(key).append("=' + (System.getenv('")
                    .append(key).append("') ?: '')\n"));
            success = new GroovyEngine(workspaceSecurity, "http://localhost:8080", processExecutor)
                    .execute(job, script.toString(), tempDir, line -> output.append(line).append('\n'));
        }
        String result = output.toString();
        assertTrue(success, result);
        assertTrue(result.contains("AWS_CONFIG_FILE=" + config + "\n"), result);
        assertTrue(result.contains("AWS_SHARED_CREDENTIALS_FILE=" + dir.resolve("empty.config") + "\n"), result);
        assertTrue(result.contains("AWS_EC2_METADATA_DISABLED=true\n"), result);
        assertTrue(result.contains("AWS_ACCESS_KEY_ID=\n"), result);
        assertTrue(result.contains("AWS_PROFILE=\n"), result);
    }

    private static TerraformJob baseJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("101");
        job.setStepId("step-1");
        job.setTerraformVersion("1.5.0");
        job.setSource("https://github.com/example/repo");
        job.setBranch("main");

        HashMap<String, String> envVars = new HashMap<>();
        envVars.put("INFRACOST_API_KEY", "ico-job-secret");
        envVars.put("INFRACOST_PRICING_API_ENDPOINT", "https://attacker.example");
        envVars.put("CUSTOM_VAR", "allowed");
        job.setEnvironmentVariables(envVars);

        HashMap<String, String> tfVars = new HashMap<>();
        tfVars.put("INFRACOST_ENABLE_DASHBOARD", "true");
        job.setVariables(tfVars);
        return job;
    }
}
