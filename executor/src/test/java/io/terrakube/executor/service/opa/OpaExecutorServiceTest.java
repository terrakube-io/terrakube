package io.terrakube.executor.service.opa;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.service.logs.ExecutorLogsProperties;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.executor.ExecutorJobResult;
import io.terrakube.executor.service.mode.PolicyContext;
import io.terrakube.executor.service.mode.PolicyExemptionContext;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.opa.model.OpaEvaluationResult;
import io.terrakube.executor.service.opa.model.PolicyViolation;
import io.terrakube.executor.service.opa.model.ViolationStatus;
import io.terrakube.executor.service.terraform.JobContextService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;

class OpaExecutorServiceTest {

    private OpaBinaryService opaBinaryService;
    private ThreadPoolTaskExecutor opaEvaluationExecutor;
    private ObjectMapper objectMapper;
    private JobContextService jobContextService;
    private TerraformState terraformState;
    private OpaExecutorServiceImpl opaExecutorService;

    @BeforeEach
    void setUp() {
        opaBinaryService = Mockito.mock(OpaBinaryService.class);
        opaEvaluationExecutor = new ThreadPoolTaskExecutor();
        opaEvaluationExecutor.setCorePoolSize(2);
        opaEvaluationExecutor.setMaxPoolSize(4);
        opaEvaluationExecutor.setThreadNamePrefix("test-opa-");
        opaEvaluationExecutor.initialize();

        objectMapper = new ObjectMapper();
        jobContextService = Mockito.mock(JobContextService.class);
        terraformState = Mockito.mock(TerraformState.class);

        opaExecutorService = new OpaExecutorServiceImpl(
                opaBinaryService,
                opaEvaluationExecutor,
                objectMapper,
                jobContextService,
                terraformState
        );
    }

    @Test
    void testParseOpaJsonOutput_WithDenyAndSoftMandatory() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-1")
                .policyName("azure-tagging-rules")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        String rawJson = "{\n" +
                "  \"result\": [\n" +
                "    {\n" +
                "      \"expressions\": [\n" +
                "        {\n" +
                "          \"value\": {\n" +
                "            \"deny\": [\n" +
                "              {\n" +
                "                \"rule_id\": \"azure_mandatory_tags\",\n" +
                "                \"resource\": \"azurerm_resource_group.rg1\",\n" +
                "                \"msg\": \"Resource azurerm_resource_group.rg1 is missing mandatory tags\"\n" +
                "              }\n" +
                "            ],\n" +
                "            \"soft_mandatory\": [\n" +
                "              {\n" +
                "                \"rule_id\": \"azure_environment_name\",\n" +
                "                \"resource\": \"azurerm_resource_group.rg1\",\n" +
                "                \"msg\": \"Resource Environment tag must be dev, staging or prod\"\n" +
                "              }\n" +
                "            ],\n" +
                "            \"warn\": [\n" +
                "              {\n" +
                "                \"rule_id\": \"azure_cost_center_recommended\",\n" +
                "                \"resource\": \"azurerm_resource_group.rg1\",\n" +
                "                \"msg\": \"CostCenter tag is recommended\"\n" +
                "              }\n" +
                "            ]\n" +
                "          }\n" +
                "        }\n" +
                "      ]\n" +
                "    }\n" +
                "  ]\n" +
                "}";

        List<String> logs = new ArrayList<>();
        Consumer<String> logConsumer = logs::add;

        OpaEvaluationResult result = opaExecutorService.parseOpaJsonOutput(policyContext, rawJson, 0, logConsumer);

        assertNotNull(result);
        assertEquals(3, result.getViolations().size()); // 1 deny + 1 soft_mandatory + 1 warn
        assertEquals(1, result.getWarningRules());

        PolicyViolation denyViolation = result.getViolations().get(0);
        assertEquals("azure_mandatory_tags", denyViolation.getRuleId());
        assertEquals("azurerm_resource_group.rg1", denyViolation.getAddress());
        assertTrue(denyViolation.getMessage().contains("missing mandatory tags"));

        PolicyViolation softViolation = result.getViolations().get(1);
        assertEquals("azure_environment_name", softViolation.getRuleId());

        PolicyViolation warnViolation = result.getViolations().get(2);
        assertEquals("azure_cost_center_recommended", warnViolation.getRuleId());
        assertEquals(ViolationStatus.WARNING, warnViolation.getStatus());
    }

    @Test
    void exactAddressExemptsOnlyOneInstanceAndKeepsTheRunBlocked() {
        PolicyContext policy = PolicyContext.builder().policyId("pol-1").build();
        String address = "module.db.aws_instance.web[\"east\"]";
        String json = """
                {"result":{"deny":[
                  {"rule_id":"tag","resource":"  module.db.aws_instance.web[\\\"east\\\"]  "},
                  {"rule_id":"tag","address":"module.db.aws_instance.web[\\\"west\\\"]"},
                  {"rule_id":"tag","resource":null},
                  {"rule_id":"tag"}
                ]}}
                """;
        List<String> logs = new ArrayList<>();
        OpaEvaluationResult result = opaExecutorService.parseOpaJsonOutput(policy, json, 0, logs::add);
        PolicyExemptionContext exemption = PolicyExemptionContext.builder()
                .policySetId("pol-1").ruleId("tag").resourceAddress(address).ticketReference("SEC-1").build();

        opaExecutorService.applyExemptions(result, "pol-1", List.of(exemption), logs::add);
        opaExecutorService.finalizeResultStatus(result, "HARD_MANDATORY", null, logs::add);

        assertEquals(3, result.getHardMandatoryViolations());
        assertEquals(1, result.getExitCode());
        assertEquals("module.db.aws_instance.web[\"west\"]", result.getViolations().getFirst().getAddress());
        assertNull(result.getViolations().getLast().getAddress());
        assertEquals(1, result.getExemptedViolations().size());
        PolicyViolation match = result.getExemptedViolations().getFirst();
        assertEquals(address, match.getAddress());
        assertEquals(address, objectMapper.valueToTree(match).path("resourceAddress").asText());
        assertTrue(logs.stream().anyMatch(line -> line.contains("[EXEMPTED]") && line.contains("Scope: " + address)));

        exemption.setResourceAddress("   ");
        opaExecutorService.applyExemptions(result, "pol-1", List.of(exemption), logs::add);
        assertTrue(result.getViolations().isEmpty());
        assertEquals(4, result.getExemptedViolations().size());
    }

    @Test
    void ignoresMalformedScopedEntriesAndPrefersSpecificTicket() {
        TerraformJob job = new TerraformJob();
        assertTrue(OpaExecutorServiceImpl.collectExemptions(job).isEmpty());
        PolicyExemptionContext broad = PolicyExemptionContext.builder()
                .policySetId("set").ruleId("tag").ticketReference("BROAD").build();
        PolicyExemptionContext blank = PolicyExemptionContext.builder()
                .policySetId("set").ruleId("tag").resourceAddress("   ").build();
        PolicyExemptionContext exact = PolicyExemptionContext.builder()
                .policySetId("set").ruleId("tag").resourceAddress("web.a").ticketReference("EXACT").build();
        job.setResourcePolicyExemptionList(java.util.Arrays.asList(null, broad, blank, exact));
        assertEquals(List.of(exact), OpaExecutorServiceImpl.collectExemptions(job));
        job.setPolicyExemptionList(java.util.Arrays.asList(null, broad));
        List<PolicyExemptionContext> exemptions = OpaExecutorServiceImpl.collectExemptions(job);
        assertEquals(List.of(exact, broad), exemptions);

        OpaEvaluationResult result = OpaEvaluationResult.builder().build();
        result.getViolations().add(PolicyViolation.builder().ruleId("tag").address("web.a").build());
        result.getViolations().add(PolicyViolation.builder().ruleId("tag").address("web.b").build());
        opaExecutorService.applyExemptions(result, "set", exemptions, line -> {});
        assertEquals(List.of("EXACT", "BROAD"), result.getExemptedViolations().stream()
                .map(PolicyViolation::getTicketReference).toList());
    }

    @Test
    void testApplyExemptions_ActiveExemptionBypassesViolation() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-azure-networking")
                .policyName("azure-network-rules")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        PolicyViolation violation = PolicyViolation.builder()
                .ruleId("azure_apim_no_public_network")
                .address("azurerm_api_management.gateway")
                .message("Public network access is prohibited")
                .status(ViolationStatus.FAILED)
                .build();

        OpaEvaluationResult result = OpaEvaluationResult.builder()
                .policySetId(policyContext.getPolicyId())
                .policySetName(policyContext.getPolicyName())
                .enforcementLevel(policyContext.getEnforcementLevel())
                .violations(new ArrayList<>(List.of(violation)))
                .build();

        Date futureDate = new Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(30));
        PolicyExemptionContext activeExemption = PolicyExemptionContext.builder()
                .exemptionId("ex-100")
                .policySetId("pol-azure-networking")
                .ruleId("azure_apim_no_public_network")
                .ticketReference("SEC-8842")
                .justification("Approved third-party integration gateway for Partner Corp")
                .expiresAt(futureDate)
                .build();

        List<String> logs = new ArrayList<>();
        opaExecutorService.applyExemptions(result, policyContext.getPolicyId(), List.of(activeExemption), logs::add);

        // Violation should be removed from blocking violations
        assertTrue(result.getViolations().isEmpty());
        // Added to exempted violations
        assertEquals(1, result.getExemptedViolations().size());
        PolicyViolation exempted = result.getExemptedViolations().get(0);
        assertEquals(ViolationStatus.EXEMPTED, exempted.getStatus());
        assertEquals("SEC-8842", exempted.getTicketReference());
        assertEquals("Approved third-party integration gateway for Partner Corp", exempted.getJustification());
        assertEquals(futureDate, exempted.getExpiresAt());

        // Explicit notice in logs
        assertTrue(logs.stream().anyMatch(l -> l.contains("[EXEMPTED]") && l.contains("SEC-8842")));
    }


    @Test
    void testApplyExemptions_ExpiredExemptionDoesNotBypass() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-azure-networking")
                .policyName("azure-network-rules")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        PolicyViolation violation = PolicyViolation.builder()
                .ruleId("azure_apim_no_public_network")
                .address("azurerm_api_management.gateway")
                .message("Public network access is prohibited")
                .status(ViolationStatus.FAILED)
                .build();

        OpaEvaluationResult result = OpaEvaluationResult.builder()
                .policySetId(policyContext.getPolicyId())
                .policySetName(policyContext.getPolicyName())
                .enforcementLevel(policyContext.getEnforcementLevel())
                .violations(new ArrayList<>(List.of(violation)))
                .build();

        // Expired yesterday
        Date pastDate = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1));
        PolicyExemptionContext expiredExemption = PolicyExemptionContext.builder()
                .exemptionId("ex-99")
                .policySetId("pol-azure-networking")
                .ruleId("azure_apim_no_public_network")
                .ticketReference("SEC-OLD")
                .justification("Old exception")
                .expiresAt(pastDate)
                .build();

        List<String> logs = new ArrayList<>();
        opaExecutorService.applyExemptions(result, policyContext.getPolicyId(), List.of(expiredExemption), logs::add);

        // Fails closed: violation remains active and blocking
        assertEquals(1, result.getViolations().size());
        assertTrue(result.getExemptedViolations().isEmpty());
    }

    @Test
    void testApplyExemptions_UnmatchedRuleDoesNotBypass() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-azure-networking")
                .policyName("azure-network-rules")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        PolicyViolation violation = PolicyViolation.builder()
                .ruleId("azure_apim_no_public_network")
                .address("azurerm_api_management.gateway")
                .message("Public network access is prohibited")
                .status(ViolationStatus.FAILED)
                .build();

        OpaEvaluationResult result = OpaEvaluationResult.builder()
                .policySetId(policyContext.getPolicyId())
                .policySetName(policyContext.getPolicyName())
                .enforcementLevel(policyContext.getEnforcementLevel())
                .violations(new ArrayList<>(List.of(violation)))
                .build();

        PolicyExemptionContext unrelatedExemption = PolicyExemptionContext.builder()
                .exemptionId("ex-200")
                .policySetId("pol-azure-networking")
                .ruleId("unrelated_rule_id")
                .ticketReference("SEC-9999")
                .justification("Other rule")
                .build();

        List<String> logs = new ArrayList<>();
        opaExecutorService.applyExemptions(result, policyContext.getPolicyId(), List.of(unrelatedExemption), logs::add);

        assertEquals(1, result.getViolations().size());
        assertTrue(result.getExemptedViolations().isEmpty());
    }

    @Test
    void testParseOpaJsonOutput_WithCompilationErrorsFails() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-aws")
                .policyName("aws-security-baseline")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        String rawJson = "{\n" +
                "  \"errors\": [\n" +
                "    {\n" +
                "      \"message\": \"undefined function data.lib.tfplan.resources_by_type\",\n" +
                "      \"code\": \"rego_type_error\",\n" +
                "      \"location\": {\n" +
                "        \"file\": \"bundles/aws/baseline/rules.rego\",\n" +
                "        \"row\": 8,\n" +
                "        \"col\": 14\n" +
                "      }\n" +
                "    }\n" +
                "  ]\n" +
                "}";

        List<String> logs = new ArrayList<>();
        OpaEvaluationResult result = opaExecutorService.parseOpaJsonOutput(policyContext, rawJson, 2, logs::add);

        assertEquals("FAILED", result.getStatus());
        assertEquals(2, result.getExitCode());
        assertFalse(result.getViolations().isEmpty());
        assertTrue(logs.stream().anyMatch(l -> l.contains("undefined function data.lib.tfplan.resources_by_type")));

        // Finalize status should retain FAILED and set hard violations >= 1
        opaExecutorService.finalizeResultStatus(result, "HARD_MANDATORY", null, logs::add);
        assertEquals("FAILED", result.getStatus());
        assertEquals(1, result.getExitCode());
        assertTrue(result.getHardMandatoryViolations() >= 1);
    }

    @Test
    void testParseOpaJsonOutput_WithNonZeroExitCodeAndEmptyOutput() {
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-aws")
                .policyName("aws-security-baseline")
                .enforcementLevel("HARD_MANDATORY")
                .build();

        List<String> logs = new ArrayList<>();
        OpaEvaluationResult result = opaExecutorService.parseOpaJsonOutput(policyContext, "", 1, logs::add);

        assertEquals("FAILED", result.getStatus());
        assertEquals(1, result.getExitCode());
        assertFalse(result.getViolations().isEmpty());

        opaExecutorService.finalizeResultStatus(result, "HARD_MANDATORY", null, logs::add);
        assertEquals("FAILED", result.getStatus());
        assertEquals(1, result.getExitCode());
        assertTrue(result.getHardMandatoryViolations() >= 1);
    }

    @Test
    void testResolveLibDirectory_ClonedRepoAndParentHierarchy(@TempDir Path tempDir) {
        File workDir = tempDir.toFile();

        // 1. Cloned repo with lib directory
        PolicyContext policyContext = PolicyContext.builder()
                .policyId("pol-repo-test")
                .repository("https://github.com/example/policies")
                .folder("bundles/aws/baseline")
                .build();

        File cloneFolder = new File(workDir, ".terrakube-policies/pol-repo-test");
        File libFolder = new File(cloneFolder, "lib");
        assertTrue(libFolder.mkdirs());

        File bundleDir = new File(cloneFolder, "bundles/aws/baseline");
        assertTrue(bundleDir.mkdirs());

        File resolvedLib = opaExecutorService.resolveLibDirectory(workDir, bundleDir, policyContext);
        assertNotNull(resolvedLib);
        assertEquals(libFolder.getAbsolutePath(), resolvedLib.getAbsolutePath());

        // 2. Parent hierarchy without cloned repo structure
        PolicyContext localContext = PolicyContext.builder()
                .policyId("pol-local")
                .build();

        File localResolved = opaExecutorService.resolveLibDirectory(workDir, bundleDir, localContext);
        assertNotNull(localResolved);
        assertEquals(libFolder.getAbsolutePath(), localResolved.getAbsolutePath());
    }

    @Test
    void testFinalizeResultStatus_AdvisoryAndWarningRulesHandling() {
        List<String> logs = new ArrayList<>();

        // Case 1: ADVISORY policy set converts all violations to WARNING
        PolicyViolation denyV = PolicyViolation.builder().ruleId("r1").status(ViolationStatus.FAILED).build();
        PolicyViolation warnV = PolicyViolation.builder().ruleId("r2").status(ViolationStatus.WARNING).build();
        OpaEvaluationResult advisoryResult = OpaEvaluationResult.builder()
                .violations(new ArrayList<>(List.of(denyV, warnV)))
                .build();

        opaExecutorService.finalizeResultStatus(advisoryResult, "ADVISORY", null, logs::add);
        assertEquals("WARNING", advisoryResult.getStatus());
        assertEquals(0, advisoryResult.getExitCode());
        assertEquals(0, advisoryResult.getHardMandatoryViolations());
        assertEquals(0, advisoryResult.getSoftMandatoryViolations());
        assertEquals(2, advisoryResult.getWarningRules());
        assertEquals(ViolationStatus.WARNING, advisoryResult.getViolations().get(0).getStatus());

        // Case 2: HARD_MANDATORY policy set with only WARNING violation does not fail
        PolicyViolation onlyWarn = PolicyViolation.builder().ruleId("r3").status(ViolationStatus.WARNING).build();
        OpaEvaluationResult hardWithOnlyWarn = OpaEvaluationResult.builder()
                .violations(new ArrayList<>(List.of(onlyWarn)))
                .build();

        opaExecutorService.finalizeResultStatus(hardWithOnlyWarn, "HARD_MANDATORY", null, logs::add);
        assertEquals("WARNING", hardWithOnlyWarn.getStatus());
        assertEquals(0, hardWithOnlyWarn.getExitCode());
        assertEquals(0, hardWithOnlyWarn.getHardMandatoryViolations());
        assertEquals(1, hardWithOnlyWarn.getWarningRules());

        // Case 3: SOFT_MANDATORY policy set with 1 soft and 1 warning
        PolicyViolation softV = PolicyViolation.builder().ruleId("r4").status(ViolationStatus.FAILED).build();
        PolicyViolation warnV2 = PolicyViolation.builder().ruleId("r5").status(ViolationStatus.WARNING).build();
        OpaEvaluationResult softResult = OpaEvaluationResult.builder()
                .violations(new ArrayList<>(List.of(softV, warnV2)))
                .build();

        opaExecutorService.finalizeResultStatus(softResult, "SOFT_MANDATORY", null, logs::add);
        assertEquals("WAITING_APPROVAL", softResult.getStatus());
        assertEquals(0, softResult.getExitCode());
        assertEquals(0, softResult.getHardMandatoryViolations());
        assertEquals(1, softResult.getSoftMandatoryViolations());
        assertEquals(1, softResult.getWarningRules());
    }

    @Test
    void testPreparePolicyInputsFile_JsonAwareParsing(@TempDir Path tempDir) throws Exception {
        java.util.Map<String, String> inputs = new java.util.HashMap<>();
        inputs.put("max_deletions", "5");
        inputs.put("allowed_regions", "[\"us-east-1\", \"us-west-2\"]");
        inputs.put("feature_flag", "true");
        inputs.put("config", "{\"timeout\": 30, \"retries\": 3}");
        inputs.put("simple_string", "production-env");

        PolicyContext context = PolicyContext.builder()
                .policyId("ps-123")
                .policyName("test-policy")
                .inputs(inputs)
                .build();

        File inputsFile = opaExecutorService.preparePolicyInputsFile(tempDir.toFile(), context);
        assertNotNull(inputsFile);
        assertTrue(inputsFile.exists());

        com.fasterxml.jackson.databind.JsonNode rootNode = objectMapper.readTree(inputsFile);
        com.fasterxml.jackson.databind.JsonNode inputsNode = rootNode.path("terrakube").path("inputs");

        assertTrue(inputsNode.path("max_deletions").isNumber());
        assertEquals(5, inputsNode.path("max_deletions").asInt());

        assertTrue(inputsNode.path("allowed_regions").isArray());
        assertEquals(2, inputsNode.path("allowed_regions").size());
        assertEquals("us-east-1", inputsNode.path("allowed_regions").get(0).asText());
        assertEquals("us-west-2", inputsNode.path("allowed_regions").get(1).asText());

        assertTrue(inputsNode.path("feature_flag").isBoolean());
        assertTrue(inputsNode.path("feature_flag").asBoolean());

        assertTrue(inputsNode.path("config").isObject());
        assertEquals(30, inputsNode.path("config").path("timeout").asInt());
        assertEquals(3, inputsNode.path("config").path("retries").asInt());

        assertTrue(inputsNode.path("simple_string").isTextual());
        assertEquals("production-env", inputsNode.path("simple_string").asText());
    }

    @Test
    @SuppressWarnings("unchecked")
    void saveStructuredContextPatchesOnlyThePolicyEvaluationEntry() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setJobId("42");
        job.setStepId("step-1");

        opaExecutorService.saveStructuredContext(job, List.of(OpaEvaluationResult.builder().passedRules(2).build()));

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(jobContextService).patchContextFresh(eq("org-1"), eq("42"), captor.capture());
        assertEquals(Set.of("policyEvaluation"), captor.getValue().keySet());
        Map<String, Object> payload = (Map<String, Object>) captor.getValue().get("policyEvaluation");
        assertEquals(2, payload.get("passedRules"));
    }

    private File workingDirectoryWithPlan(Path tempDir) throws Exception {
        File workingDirectory = tempDir.resolve("work").toFile();
        assertTrue(workingDirectory.mkdirs());
        java.nio.file.Files.writeString(workingDirectory.toPath().resolve("plan.json"), "{}");
        return workingDirectory;
    }

    private static TerraformJob policyJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org");
        job.setWorkspaceId("ws");
        job.setJobId("1");
        job.setStepId("step");
        return job;
    }

    @Test
    void evaluateJobWritesItsOutputToTheStepBufferForTheCallerToSave(@TempDir Path tempDir) throws Exception {
        File workingDirectory = workingDirectoryWithPlan(tempDir);
        OpaExecutorServiceImpl subject = Mockito.spy(opaExecutorService);
        Mockito.doAnswer(invocation -> {
            Consumer<String> output = invocation.getArgument(4);
            output.accept("policy one: passed");
            output.accept("policy two: passed");
            return List.of();
        }).when(subject).evaluateAllPolicies(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());

        ExecutorJobResult result = subject.evaluateJob(policyJob(), workingDirectory);

        assertTrue(result.isSuccessfulExecution());
        assertEquals(0, result.getExitCode());
        assertEquals("", result.getOutputErrorLog());
        try (StepOutputBuffer output = result.getOutputBuffer()) {
            assertEquals("policy one: passed\npolicy two: passed\n", output.toString());
        }
    }

    @Test
    void evaluateJobWithoutAPlanReportsItInTheBufferAndFails(@TempDir Path tempDir) {
        File workingDirectory = tempDir.resolve("work").toFile();
        assertTrue(workingDirectory.mkdirs());

        ExecutorJobResult result = opaExecutorService.evaluateJob(policyJob(), workingDirectory);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        try (StepOutputBuffer output = result.getOutputBuffer()) {
            assertEquals("No plan.json or state found for compliance evaluation.\n", output.toString());
        }
    }

    @Test
    void evaluateJobRestoresPlanJsonFromStorageWhenMissingLocally(@TempDir Path tempDir) throws Exception {
        File workingDirectory = tempDir.resolve("work").toFile();
        assertTrue(workingDirectory.mkdirs());
        TerraformJob job = policyJob();

        Mockito.when(terraformState.downloadTerraformPlanJson(
                Mockito.eq(job.getOrganizationId()),
                Mockito.eq(job.getWorkspaceId()),
                Mockito.eq(job.getJobId()),
                Mockito.eq(job.getStepId()),
                Mockito.eq(workingDirectory))).thenAnswer(invocation -> {
            java.nio.file.Files.writeString(workingDirectory.toPath().resolve("plan.json"), "{\"resource_changes\":[]}");
            return true;
        });

        OpaExecutorServiceImpl subject = Mockito.spy(opaExecutorService);
        Mockito.doAnswer(invocation -> {
            File evaluatedPlan = invocation.getArgument(2);
            assertTrue(evaluatedPlan.exists());
            assertEquals("{\"resource_changes\":[]}", java.nio.file.Files.readString(evaluatedPlan.toPath()));
            Consumer<String> output = invocation.getArgument(4);
            output.accept("security-baseline: passed");
            return List.of();
        }).when(subject).evaluateAllPolicies(Mockito.eq(job), Mockito.eq(workingDirectory), Mockito.any(File.class), Mockito.any(), Mockito.any());

        ExecutorJobResult result = subject.evaluateJob(job, workingDirectory);

        assertTrue(result.isSuccessfulExecution());
        assertEquals(0, result.getExitCode());
        Mockito.verify(terraformState, Mockito.never()).downloadTerraformPlan(
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(File.class));
        try (StepOutputBuffer output = result.getOutputBuffer()) {
            assertEquals("security-baseline: passed\n", output.toString());
        }
    }

    @Test
    void evaluateJobFailsWhenDownloadReportsSuccessButPlanJsonFileIsMissing(@TempDir Path tempDir) throws Exception {
        File workingDirectory = tempDir.resolve("work").toFile();
        assertTrue(workingDirectory.mkdirs());
        TerraformJob job = policyJob();

        Mockito.when(terraformState.downloadTerraformPlanJson(
                job.getOrganizationId(), job.getWorkspaceId(), job.getJobId(), job.getStepId(), workingDirectory))
                .thenReturn(true);

        OpaExecutorServiceImpl subject = Mockito.spy(opaExecutorService);
        ExecutorJobResult result = subject.evaluateJob(job, workingDirectory);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        Mockito.verify(subject, Mockito.never()).evaluateAllPolicies(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
        try (StepOutputBuffer output = result.getOutputBuffer()) {
            assertEquals("No plan.json or state found for compliance evaluation.\n", output.toString());
        }
    }

    @Test
    void evaluateJobClosesTheBufferWhenEvaluationFails(@TempDir Path tempDir) throws Exception {
        File workingDirectory = workingDirectoryWithPlan(tempDir);
        ExecutorLogsProperties properties = new ExecutorLogsProperties();
        properties.setStepOutputMemoryBytes(1);
        OpaExecutorServiceImpl subject = Mockito.spy(opaExecutorService);
        subject.setLogsProperties(properties);
        Mockito.doAnswer(invocation -> {
            Consumer<String> output = invocation.getArgument(4);
            output.accept("enough output to move the buffer to a file");
            throw new IllegalStateException("evaluation failed");
        }).when(subject).evaluateAllPolicies(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());

        TerraformJob job = policyJob();
        assertThrows(IllegalStateException.class, () -> subject.evaluateJob(job, workingDirectory));

        try (var left = java.nio.file.Files.list(tempDir)) {
            assertEquals(List.of("work"), left.map(path -> path.getFileName().toString()).toList(),
                    "no spilled output file may stay next to the working directory");
        }
    }

    @Test
    void evaluatePolicySetPassesInfracostDataFlagToOpaBinary(@TempDir Path tempDir) throws Exception {
        File workDir = tempDir.toFile();
        File bundleDir = tempDir.resolve("bundle").toFile();
        assertTrue(bundleDir.mkdirs());
        File planJson = java.nio.file.Files.writeString(tempDir.resolve("plan.json"), "{}").toFile();
        File infracostData = java.nio.file.Files.writeString(
                tempDir.resolve("infracost-opa-data.json"),
                "{\"infracost\":{\"totalMonthlyCost\":\"350.00\"}}").toFile();
        File argsLog = tempDir.resolve("captured-args.txt").toFile();

        File fakeOpa = tempDir.resolve("fake-opa.sh").toFile();
        java.nio.file.Files.writeString(fakeOpa.toPath(),
                "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"" + argsLog.getAbsolutePath() + "\"\n"
                        + "echo '{\"result\":[{\"expressions\":[{\"value\":{}}]}]}'\n");
        assertTrue(fakeOpa.setExecutable(true, true));
        Mockito.when(opaBinaryService.getOpaBinary(null)).thenReturn(fakeOpa);

        PolicyContext policyContext = PolicyContext.builder()
                .policyId("finops-1")
                .policyName("finops-soft-mandatory")
                .enforcementLevel("SOFT_MANDATORY")
                .build();

        OpaEvaluationResult evalResult = opaExecutorService.evaluatePolicySet(
                policyContext,
                List.of(),
                workDir,
                planJson,
                bundleDir,
                null,
                infracostData,
                line -> {}
        );

        assertEquals("PASSED", evalResult.getStatus());
        String captured = java.nio.file.Files.readString(argsLog.toPath());
        assertTrue(captured.contains(infracostData.getAbsolutePath()),
                "Expected --data <infracostData> in OPA CLI args: " + captured);
    }

    @Test
    void evaluateJobInvokesInfracostAndForwardsOpaDataFile(@TempDir Path tempDir) throws Exception {
        File workingDirectory = workingDirectoryWithPlan(tempDir);
        TerraformJob job = policyJob();
        File infracostData = java.nio.file.Files.writeString(
                tempDir.resolve("infracost-opa-data.json"),
                "{\"infracost\":{\"totalMonthlyCost\":1500.00}}").toFile();

        io.terrakube.executor.service.infracost.InfracostExecutorService infracostService =
                Mockito.mock(io.terrakube.executor.service.infracost.InfracostExecutorService.class);
        Mockito.when(infracostService.evaluateCost(Mockito.eq(job), Mockito.eq(workingDirectory), Mockito.any(File.class), Mockito.any()))
                .thenReturn(io.terrakube.executor.service.infracost.InfracostResult.builder()
                        .status(io.terrakube.executor.service.infracost.InfracostResult.Status.SUCCESS)
                        .infracostOpaDataFile(infracostData)
                        .build());

        OpaExecutorServiceImpl subject = Mockito.spy(opaExecutorService);
        subject.setInfracostExecutorService(infracostService);
        Mockito.doReturn(List.of()).when(subject).evaluateAllPolicies(
                Mockito.eq(job), Mockito.eq(workingDirectory), Mockito.any(File.class), Mockito.eq(infracostData), Mockito.any());

        ExecutorJobResult result = subject.evaluateJob(job, workingDirectory);

        assertTrue(result.isSuccessfulExecution());
        Mockito.verify(infracostService).evaluateCost(Mockito.eq(job), Mockito.eq(workingDirectory), Mockito.any(File.class), Mockito.any());
        Mockito.verify(subject).evaluateAllPolicies(
                Mockito.eq(job), Mockito.eq(workingDirectory), Mockito.any(File.class), Mockito.eq(infracostData), Mockito.any());
    }
}
