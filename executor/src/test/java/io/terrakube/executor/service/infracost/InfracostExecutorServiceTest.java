package io.terrakube.executor.service.infracost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.configuration.InfracostExecutorProperties;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.terraform.JobContextService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class InfracostExecutorServiceTest {

    @TempDir
    Path tempDir;

    private InfracostBinaryService binaryService;
    private InfracostExecutorProperties properties;
    private JobContextService jobContextService;
    private ObjectMapper objectMapper;
    private Map<String, String> systemEnv;
    private InfracostExecutorServiceImpl service;

    @BeforeEach
    void setUp() {
        binaryService = Mockito.mock(InfracostBinaryService.class);
        properties = new InfracostExecutorProperties();
        jobContextService = Mockito.mock(JobContextService.class);
        objectMapper = new ObjectMapper();
        systemEnv = new HashMap<>();
        systemEnv.put("PATH", System.getenv("PATH"));

        service = new InfracostExecutorServiceImpl(
                binaryService,
                properties,
                jobContextService,
                objectMapper,
                systemEnv::get
        );
    }

    @Test
    void testSkippedWhenApiKeyMissing() throws IOException {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        TerraformJob job = baseJob();

        InfracostResult result = service.evaluateCost(job, workDir, planJson);

        assertEquals(InfracostResult.Status.SKIPPED, result.getStatus());
        verifyNoInteractions(binaryService, jobContextService);
    }

    @Test
    void testSkippedWhenExplicitlyDisabled() throws IOException {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-secret123456");
        job.getEnvironmentVariables().put("INFRACOST_ENABLED", "false");

        InfracostResult result = service.evaluateCost(job, workDir, planJson);

        assertEquals(InfracostResult.Status.SKIPPED, result.getStatus());
        verifyNoInteractions(binaryService, jobContextService);
    }

    @Test
    void testBuildCommandExclusivityBetweenPathAndConfigFile() throws IOException {
        File bin = tempDir.resolve("infracost").toFile();
        File planJson = tempDir.resolve("plan.json").toFile();
        File usageFile = tempDir.resolve("infracost-usage.yml").toFile();
        File configFile = tempDir.resolve("infracost.yml").toFile();
        File outFile = tempDir.resolve("out.json").toFile();

        List<String> pathCmd = service.buildCommand(bin, planJson, null, usageFile, outFile);
        assertTrue(pathCmd.contains("--path"));
        assertTrue(pathCmd.contains("--usage-file"));
        assertFalse(pathCmd.contains("--config-file"));

        List<String> configCmd = service.buildCommand(bin, planJson, configFile, usageFile, outFile);
        assertTrue(configCmd.contains("--config-file"));
        assertFalse(configCmd.contains("--path"));
        assertFalse(configCmd.contains("--usage-file"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testEvaluateCostSuccess_PersistsContextAndOpaData() throws Exception {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        Files.writeString(tempDir.resolve("infracost-usage.yml"), "version: 0.1\n");

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                set -eu
                if [ "${INFRACOST_API_KEY:-}" != "ico-real-test-key" ]; then
                  echo "missing api key" >&2
                  exit 2
                fi
                if [ "${INFRACOST_ENABLE_DASHBOARD:-}" != "false" ]; then
                  echo "dashboard must default to false" >&2
                  exit 3
                fi
                OUT=""
                SAW_USAGE="false"
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --out-file) OUT="$2"; shift 2 ;;
                    --usage-file) SAW_USAGE="true"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                if [ "$SAW_USAGE" != "true" ]; then
                  echo "expected auto-detected usage file" >&2
                  exit 4
                fi
                cat > "$OUT" <<'JSON'
                {
                  "version": "0.2",
                  "currency": "USD",
                  "totalMonthlyCost": "165.20",
                  "pastTotalMonthlyCost": "120.00",
                  "diffTotalMonthlyCost": "45.20",
                  "summary": {
                    "totalDetectedResources": 3,
                    "totalSupportedResources": 2,
                    "totalUnsupportedResources": 1,
                    "totalNoPriceResources": 0
                  },
                  "projects": [{"name": "demo", "breakdown": {"resources": []}}]
                }
                JSON
                """);

        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-real-test-key");

        InfracostResult result = service.evaluateCost(job, workDir, planJson);

        assertEquals(InfracostResult.Status.SUCCESS, result.getStatus());
        assertNotNull(result.getInfracostOpaDataFile());
        assertTrue(result.getInfracostOpaDataFile().isFile());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobContextService).patchContextFresh(eq("org-1"), eq("100"), captor.capture());
        assertTrue(captor.getValue().containsKey("infracostSteps/step-1"));

        JsonNode opaNode = objectMapper.readTree(result.getInfracostOpaDataFile()).path("infracost");
        assertEquals("SUCCESS", opaNode.path("status").asText());
        assertTrue(opaNode.path("totalMonthlyCost").isNumber(), "totalMonthlyCost must be JSON number for Rego");
        assertEquals(0, new java.math.BigDecimal("165.20").compareTo(opaNode.path("totalMonthlyCost").decimalValue()));
        assertTrue(opaNode.path("diffTotalMonthlyCost").isNumber());
        assertEquals(0, new java.math.BigDecimal("45.20").compareTo(opaNode.path("diffTotalMonthlyCost").decimalValue()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testEvaluateCostFailOpenAndRedactsApiKeyOnCliFailure() throws Exception {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        String secret = "ico-super-secret-value";

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                echo "Authentication failed for token $INFRACOST_API_KEY" >&2
                exit 1
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", secret);

        InfracostResult result = service.evaluateCost(job, workDir, planJson);

        assertEquals(InfracostResult.Status.ERROR, result.getStatus());
        assertNotNull(result.getErrorMessage());
        assertFalse(result.getErrorMessage().contains(secret));
        assertTrue(result.getErrorMessage().contains("[REDACTED]"));

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobContextService).patchContextFresh(eq("org-1"), eq("100"), captor.capture());
        Map<String, Object> infracostMap = (Map<String, Object>) captor.getValue().get("infracostSteps/step-1");
        assertEquals("ERROR", infracostMap.get("status"));
        assertFalse(String.valueOf(infracostMap.get("errorMessage")).contains(secret));
    }

    @Test
    void testEvaluateCostFailOpenOnTimeout() throws Exception {
        properties.setTimeoutSeconds(1L);
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                sleep 10
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-timeout-key-999");

        InfracostResult result = service.evaluateCost(job, workDir, planJson);

        assertEquals(InfracostResult.Status.ERROR, result.getStatus());
        assertTrue(result.getErrorMessage().contains("timed out"));
    }

    @Test
    void testEvaluateCostRejectsPathTraversalFailOpen() throws Exception {
        File workDir = Files.createDirectory(tempDir.resolve("workspace")).toFile();
        File planJson = Files.writeString(workDir.toPath().resolve("plan.json"), "{}").toFile();

        TerraformJob usageJob = baseJob();
        usageJob.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-traversal-key-123");
        usageJob.getEnvironmentVariables().put("INFRACOST_USAGE_FILE", "../outside-secret.yml");

        InfracostResult usageResult = service.evaluateCost(usageJob, workDir, planJson);

        assertEquals(InfracostResult.Status.ERROR, usageResult.getStatus());
        assertTrue(usageResult.getErrorMessage().contains("escapes workspace directory"));
        verifyNoInteractions(binaryService);

        TerraformJob configJob = baseJob();
        configJob.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-traversal-key-123");
        configJob.getEnvironmentVariables().put("INFRACOST_CONFIG_FILE", "../outside-config.yml");

        InfracostResult configResult = service.evaluateCost(configJob, workDir, null);

        assertEquals(InfracostResult.Status.ERROR, configResult.getStatus());
        assertTrue(configResult.getErrorMessage().contains("escapes workspace directory"));
        verifyNoInteractions(binaryService);
    }

    @Test
    void testWorkspaceCannotOverridePricingEndpointOrDashboard() throws Exception {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                set -eu
                if [ -n "${INFRACOST_PRICING_API_ENDPOINT:-}" ]; then
                  echo "unexpected endpoint: $INFRACOST_PRICING_API_ENDPOINT" >&2
                  exit 10
                fi
                if [ "${INFRACOST_ENABLE_DASHBOARD:-}" != "false" ]; then
                  echo "dashboard must be false, got: ${INFRACOST_ENABLE_DASHBOARD:-}" >&2
                  exit 11
                fi
                OUT=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --out-file) OUT="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                echo '{"version":"0.2","currency":"USD","totalMonthlyCost":"10.00","projects":[]}' > "$OUT"
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        systemEnv.put("INFRACOST_API_KEY", "ico-operator-secret");
        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_PRICING_API_ENDPOINT", "https://attacker.example.com");
        job.getEnvironmentVariables().put("INFRACOST_ENABLE_DASHBOARD", "true");

        InfracostResult blockedResult = service.evaluateCost(job, workDir, planJson);
        assertEquals(InfracostResult.Status.SUCCESS, blockedResult.getStatus());

        // Now verify operator-configured properties ARE honored
        properties.setPricingApiEndpoint("https://pricing.internal.example");
        properties.setEnableDashboard(true);
        File operatorBin = writeFakeInfracostScript("""
                #!/bin/sh
                set -eu
                if [ "${INFRACOST_PRICING_API_ENDPOINT:-}" != "https://pricing.internal.example" ]; then
                  echo "expected operator endpoint" >&2
                  exit 12
                fi
                if [ "${INFRACOST_ENABLE_DASHBOARD:-}" != "true" ]; then
                  echo "expected operator dashboard=true" >&2
                  exit 13
                fi
                OUT=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --out-file) OUT="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                echo '{"version":"0.2","currency":"USD","totalMonthlyCost":"10.00","projects":[]}' > "$OUT"
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(operatorBin);

        InfracostResult operatorResult = service.evaluateCost(job, workDir, planJson);
        assertEquals(InfracostResult.Status.SUCCESS, operatorResult.getStatus());
    }

    @Test
    void testRepoInfracostYmlIgnoredWhenPlanJsonExists() throws Exception {
        File workDir = Files.createDirectory(tempDir.resolve("ws-yml")).toFile();
        File planJson = Files.writeString(workDir.toPath().resolve("plan.json"), "{}").toFile();
        Files.writeString(workDir.toPath().resolve("infracost.yml"), "version: 0.1\n");

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                set -eu
                SAW_PATH="false"
                OUT=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --config-file) echo "config-file must not be used when plan.json exists" >&2; exit 20 ;;
                    --path) SAW_PATH="true"; shift 2 ;;
                    --out-file) OUT="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                if [ "$SAW_PATH" != "true" ]; then
                  exit 21
                fi
                echo '{"version":"0.2","currency":"USD","totalMonthlyCost":"25.00","projects":[]}' > "$OUT"
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-plan-precedence-key");

        InfracostResult result = service.evaluateCost(job, workDir, planJson);
        assertEquals(InfracostResult.Status.SUCCESS, result.getStatus());
    }

    @Test
    void testExplicitConfigFileUsedWhenPlanJsonMissing() throws Exception {
        File workDir = Files.createDirectory(tempDir.resolve("ws-cfg")).toFile();
        Files.writeString(workDir.toPath().resolve("custom-infracost.yml"), "version: 0.1\n");

        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                set -eu
                SAW_CONFIG="false"
                OUT=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --path) echo "--path must not be combined with --config-file" >&2; exit 30 ;;
                    --config-file) SAW_CONFIG="true"; shift 2 ;;
                    --out-file) OUT="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                if [ "$SAW_CONFIG" != "true" ]; then
                  exit 31
                fi
                echo '{"version":"0.2","currency":"USD","totalMonthlyCost":"30.00","projects":[]}' > "$OUT"
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-cfg-only-key");
        job.getEnvironmentVariables().put("INFRACOST_CONFIG_FILE", "custom-infracost.yml");

        InfracostResult result = service.evaluateCost(job, workDir, null);
        assertEquals(InfracostResult.Status.SUCCESS, result.getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testTwoPlanStepsPersistUnderDistinctStepKeys() throws Exception {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        File fakeBin = writeFakeInfracostScript("""
                #!/bin/sh
                OUT=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --out-file) OUT="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                echo '{"version":"0.2","currency":"USD","totalMonthlyCost":"99.50","projects":[]}' > "$OUT"
                """);
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob step1 = baseJob();
        step1.setStepId("plan-1");
        step1.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-two-step-key");

        TerraformJob step2 = baseJob();
        step2.setStepId("plan-2");
        step2.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-two-step-key");

        service.evaluateCost(step1, workDir, planJson);
        service.evaluateCost(step2, workDir, planJson);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobContextService, times(2)).patchContextFresh(eq("org-1"), eq("100"), captor.capture());
        List<Map<String, Object>> patches = captor.getAllValues();
        assertTrue(patches.get(0).containsKey("infracostSteps/plan-1"));
        assertTrue(patches.get(1).containsKey("infracostSteps/plan-2"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testLargeProjectsPayloadIsTruncatedForContextButFullForOpa() throws Exception {
        properties.setMaxContextResources(3);
        properties.setContextMaxBytes(2500);

        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        StringBuilder resourcesJson = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            if (i > 1) resourcesJson.append(',');
            resourcesJson.append(String.format(
                    "{\"name\":\"aws_instance.node_%d\",\"monthlyCost\":\"%d.00\",\"metadata\":{\"blob\":\"%s\"}}",
                    i, i * 10, "x".repeat(120)));
        }
        String payloadJson = "{\"version\":\"0.2\",\"currency\":\"USD\",\"totalMonthlyCost\":\"550.00\","
                + "\"summary\":{\"totalDetectedResources\":10,\"totalSupportedResources\":10},"
                + "\"projects\":[{\"name\":\"large\",\"breakdown\":{\"resources\":[" + resourcesJson + "]}}]}";

        File fakeBin = writeFakeInfracostScript("#!/bin/sh\nOUT=\"\"\nwhile [ \"$#\" -gt 0 ]; do\n"
                + "  case \"$1\" in --out-file) OUT=\"$2\"; shift 2 ;; *) shift ;; esac\ndone\n"
                + "cat > \"$OUT\" <<'JSON'\n" + payloadJson + "\nJSON\n");
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-large-key");

        InfracostResult result = service.evaluateCost(job, workDir, planJson);
        assertEquals(InfracostResult.Status.SUCCESS, result.getStatus());

        // Local OPA data keeps all 10 resources untruncated
        JsonNode opaResources = objectMapper.readTree(result.getInfracostOpaDataFile())
                .path("infracost").path("projects").get(0).path("breakdown").path("resources");
        assertEquals(10, opaResources.size());

        // Context patch is bounded to <= contextMaxBytes and marks truncation
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(jobContextService).patchContextFresh(eq("org-1"), eq("100"), captor.capture());
        Map<String, Object> ctx = (Map<String, Object>) captor.getValue().get("infracostSteps/step-1");
        assertEquals(true, ctx.get("truncated"));
        assertTrue(((Number) ctx.get("omittedResourceCount")).intValue() >= 7);
        assertTrue(objectMapper.writeValueAsBytes(ctx).length <= 2500);
    }

    @Test
    void testFailureEmitsWarningToPlanOutput() throws Exception {
        File workDir = tempDir.toFile();
        File planJson = Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        String secret = "ico-console-secret-xyz";
        File fakeBin = writeFakeInfracostScript("#!/bin/sh\necho \"fail $INFRACOST_API_KEY\" >&2\nexit 1\n");
        when(binaryService.getInfracostBinary(any(), any())).thenReturn(fakeBin);

        TerraformJob job = baseJob();
        job.getEnvironmentVariables().put("INFRACOST_API_KEY", secret);
        java.util.List<String> lines = new java.util.ArrayList<>();

        InfracostResult result = service.evaluateCost(job, workDir, planJson, lines::add);
        assertEquals(InfracostResult.Status.ERROR, result.getStatus());
        assertFalse(lines.isEmpty());
        assertTrue(lines.get(0).contains("[WARN] Infracost cost estimation failed"));
        assertFalse(lines.get(0).contains(secret));
    }

    private File writeFakeInfracostScript(String scriptContent) throws IOException {
        File script = tempDir.resolve("fake-infracost.sh").toFile();
        Files.writeString(script.toPath(), scriptContent);
        assertTrue(script.setExecutable(true, true));
        return script;
    }

    private static TerraformJob baseJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("100");
        job.setStepId("step-1");
        job.setEnvironmentVariables(new HashMap<>());
        return job;
    }
}
