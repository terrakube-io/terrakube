package io.terrakube.executor.service.infracost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.configuration.InfracostExecutorProperties;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.service.mode.PolicyContext;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.opa.OpaBinaryService;
import io.terrakube.executor.service.opa.OpaExecutorServiceImpl;
import io.terrakube.executor.service.opa.model.OpaEvaluationResult;
import io.terrakube.executor.service.opa.model.ViolationStatus;
import io.terrakube.executor.service.terraform.JobContextService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end verification across {@link InfracostExecutorServiceImpl} and {@link OpaExecutorServiceImpl}:
 * verifies usage-file detection, step-scoped context capture, numeric {@code data.infracost} JSON emission,
 * advisory/soft_mandatory/hard_mandatory budget policy enforcement, and fail-open/fail-closed error handling.
 */
class InfracostOpaEndToEndTest {

    @TempDir
    Path tempDir;

    private InfracostBinaryService infracostBinaryService;
    private OpaBinaryService opaBinaryService;
    private JobContextService jobContextService;
    private ObjectMapper objectMapper;
    private InfracostExecutorServiceImpl infracostService;
    private OpaExecutorServiceImpl opaService;
    private ThreadPoolTaskExecutor pool;

    @BeforeEach
    void setUp() {
        infracostBinaryService = Mockito.mock(InfracostBinaryService.class);
        opaBinaryService = Mockito.mock(OpaBinaryService.class);
        jobContextService = Mockito.mock(JobContextService.class);
        objectMapper = new ObjectMapper();

        Map<String, String> systemEnv = new HashMap<>();
        systemEnv.put("PATH", System.getenv("PATH"));

        infracostService = new InfracostExecutorServiceImpl(
                infracostBinaryService,
                new InfracostExecutorProperties(),
                jobContextService,
                objectMapper,
                systemEnv::get
        );

        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(4);
        pool.setThreadNamePrefix("e2e-opa-");
        pool.initialize();

        opaService = new OpaExecutorServiceImpl(
                opaBinaryService,
                pool,
                objectMapper,
                jobContextService,
                Mockito.mock(TerraformState.class)
        );
    }

    @AfterEach
    void tearDown() {
        if (pool != null) {
            pool.shutdown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void endToEndPlanCostFlowsIntoContextAndTriggersBudgetPolicies() throws Exception {
        File workDir = tempDir.resolve("workspace").toFile();
        assertTrue(workDir.mkdirs());
        File planJson = Files.writeString(workDir.toPath().resolve("plan.json"), "{\"planned_values\":{}}").toFile();
        Files.writeString(workDir.toPath().resolve("infracost-usage.yml"), "version: 0.1\nresource_usage: {}\n");

        File fakeInfracost = writeScript("fake-infracost.sh", """
                #!/bin/sh
                set -eu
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
                  echo "expected auto-detected infracost-usage.yml" >&2
                  exit 4
                fi
                cat > "$OUT" <<'JSON'
                {
                  "version": "0.2",
                  "currency": "USD",
                  "totalMonthlyCost": "1250.50",
                  "totalHourlyCost": "1.7130",
                  "pastTotalMonthlyCost": "100.00",
                  "diffTotalMonthlyCost": "1150.50",
                  "summary": {
                    "totalDetectedResources": 5,
                    "totalSupportedResources": 3,
                    "totalUnsupportedResources": 1,
                    "totalNoPriceResources": 1
                  },
                  "projects": [
                    {
                      "name": "main",
                      "breakdown": {
                        "resources": [
                          { "name": "aws_instance.gpu", "resourceType": "aws_instance", "monthlyCost": "1250.50" }
                        ]
                      }
                    }
                  ]
                }
                JSON
                """);
        when(infracostBinaryService.getInfracostBinary(Mockito.any(), Mockito.any())).thenReturn(fakeInfracost);

        // Stub OPA binary inspects the actual --data infracost-opa-data.json file and evaluates FinOps rules.
        File fakeOpa = writeScript("fake-opa.sh", """
                #!/bin/sh
                set -eu
                INFRACOST_DATA=""
                POLICY_DIR=""
                PREV=""
                for arg in "$@"; do
                  if [ "$PREV" = "--data" ]; then
                    case "$arg" in
                      *infracost-opa-data.json) INFRACOST_DATA="$arg" ;;
                      *bundle-*) POLICY_DIR="$arg" ;;
                    esac
                  fi
                  PREV="$arg"
                done
                if [ -z "$INFRACOST_DATA" ] || [ ! -f "$INFRACOST_DATA" ]; then
                  echo "missing infracost-opa-data.json" >&2
                  exit 2
                fi
                POLICY_NAME="$(basename "$POLICY_DIR")"
                awk -v policy="$POLICY_NAME" '
                function extract_num(json, key,    s) {
                  if (match(json, "\\"" key "\\":[ \\t]*-?[0-9]+(\\\\.[0-9]+)?")) {
                    s = substr(json, RSTART, RLENGTH)
                    sub("\\"" key "\\":[ \\t]*", "", s)
                    return s + 0
                  }
                  return 0
                }
                { json = json $0 }
                END {
                  monthly = extract_num(json, "totalMonthlyCost")
                  diff = extract_num(json, "diffTotalMonthlyCost")
                  unpriced = int(extract_num(json, "totalUnsupportedResources"))
                  if (policy == "bundle-advisory" && unpriced > 0) {
                    printf "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{\\"warn\\":[{\\"rule_id\\":\\"finops_unpriced\\",\\"msg\\":\\"%d unpriced resources\\"}]}}]}]}\\n", unpriced
                  } else if (policy == "bundle-soft" && diff > 200) {
                    printf "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{\\"soft_mandatory\\":[{\\"rule_id\\":\\"finops_delta_limit\\",\\"msg\\":\\"Delta $%.2f exceeds $200\\"}]}}]}]}\\n", diff
                  } else if (policy == "bundle-hard" && monthly > 1000) {
                    printf "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{\\"deny\\":[{\\"rule_id\\":\\"finops_hard_budget\\",\\"msg\\":\\"Monthly $%.2f exceeds $1000\\"}]}}]}]}\\n", monthly
                  } else {
                    print "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{}}]}]}"
                  }
                }
                ' "$INFRACOST_DATA"
                """);
        when(opaBinaryService.getOpaBinary(Mockito.any())).thenReturn(fakeOpa);

        File advisoryDir = createPolicyBundle("bundle-advisory", "finops-advisory", "ADVISORY");
        File softDir = createPolicyBundle("bundle-soft", "finops-soft", "SOFT_MANDATORY");
        File hardDir = createPolicyBundle("bundle-hard", "finops-hard", "HARD_MANDATORY");

        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setJobId("101");
        job.setStepId("step-plan-1");
        job.setEnvironmentVariables(new HashMap<>(Map.of("INFRACOST_API_KEY", "ico-e2e-test-key")));

        InfracostResult costResult = infracostService.evaluateCost(job, workDir, planJson, line -> {});
        assertEquals(InfracostResult.Status.SUCCESS, costResult.getStatus());
        assertNotNull(costResult.getInfracostOpaDataFile());

        // Verify step-scoped /context persistence
        ArgumentCaptor<Map<String, Object>> contextCaptor = ArgumentCaptor.forClass(Map.class);
        verify(jobContextService).patchContextFresh(eq("org-1"), eq("101"), contextCaptor.capture());
        assertTrue(contextCaptor.getValue().containsKey("infracostSteps/step-plan-1"));

        // Verify numeric BigDecimal totals in infracost-opa-data.json
        JsonNode opaRoot = objectMapper.readTree(costResult.getInfracostOpaDataFile());
        JsonNode infracostNode = opaRoot.path("infracost");
        assertEquals(0, new BigDecimal("1250.50").compareTo(infracostNode.path("totalMonthlyCost").decimalValue()));
        assertEquals(0, new BigDecimal("1150.50").compareTo(infracostNode.path("diffTotalMonthlyCost").decimalValue()));
        assertEquals(1, infracostNode.path("summary").path("totalUnsupportedResources").asInt());

        // Evaluate all three policy tiers against the generated infracost-opa-data.json
        OpaEvaluationResult advisoryEval = opaService.evaluatePolicySet(
                PolicyContext.builder().policyId("p1").policyName("finops-advisory").enforcementLevel("ADVISORY").build(),
                List.of(), workDir, planJson, advisoryDir, null, costResult.getInfracostOpaDataFile(), line -> {});
        assertEquals("WARNING", advisoryEval.getStatus());
        assertEquals(1, advisoryEval.getWarningRules());
        assertEquals(ViolationStatus.WARNING, advisoryEval.getViolations().getFirst().getStatus());
        assertEquals("finops_unpriced", advisoryEval.getViolations().getFirst().getRuleId());

        OpaEvaluationResult softEval = opaService.evaluatePolicySet(
                PolicyContext.builder().policyId("p2").policyName("finops-soft").enforcementLevel("SOFT_MANDATORY").build(),
                List.of(), workDir, planJson, softDir, null, costResult.getInfracostOpaDataFile(), line -> {});
        assertEquals("WAITING_APPROVAL", softEval.getStatus());
        assertEquals(1, softEval.getSoftMandatoryViolations());
        assertEquals(ViolationStatus.FAILED, softEval.getViolations().getFirst().getStatus());
        assertEquals("finops_delta_limit", softEval.getViolations().getFirst().getRuleId());

        OpaEvaluationResult hardEval = opaService.evaluatePolicySet(
                PolicyContext.builder().policyId("p3").policyName("finops-hard").enforcementLevel("HARD_MANDATORY").build(),
                List.of(), workDir, planJson, hardDir, null, costResult.getInfracostOpaDataFile(), line -> {});
        assertEquals("FAILED", hardEval.getStatus());
        assertEquals(1, hardEval.getHardMandatoryViolations());
        assertEquals(ViolationStatus.FAILED, hardEval.getViolations().getFirst().getStatus());
        assertEquals("finops_hard_budget", hardEval.getViolations().getFirst().getRuleId());
    }

    @Test
    void infracostFailureRedactsSecretsAndAllowsFailClosedHardBudgetPolicyToDeny() throws Exception {
        File workDir = tempDir.resolve("workspace-err").toFile();
        assertTrue(workDir.mkdirs());
        File planJson = Files.writeString(workDir.toPath().resolve("plan.json"), "{}").toFile();
        String secret = "ico-super-secret-e2e-key";

        File failingInfracost = writeScript("failing-infracost.sh", """
                #!/bin/sh
                echo "API failure with key $INFRACOST_API_KEY" >&2
                exit 1
                """);
        when(infracostBinaryService.getInfracostBinary(Mockito.any(), Mockito.any())).thenReturn(failingInfracost);

        File failClosedOpa = writeScript("fail-closed-opa.sh", """
                #!/bin/sh
                set -eu
                INFRACOST_DATA=""
                PREV=""
                for arg in "$@"; do
                  if [ "$PREV" = "--data" ] && echo "$arg" | grep -q "infracost-opa-data.json"; then
                    INFRACOST_DATA="$arg"
                  fi
                  PREV="$arg"
                done
                awk '
                { json = json $0 }
                END {
                  status = ""
                  if (match(json, "\\"status\\":[ \\t]*\\"[^\\"]*\\"")) {
                    s = substr(json, RSTART, RLENGTH)
                    sub("\\"status\\":[ \\t]*\\"", "", s)
                    sub("\\"$", "", s)
                    status = s
                  }
                  if (status != "SUCCESS") {
                    printf "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{\\"deny\\":[{\\"rule_id\\":\\"require_cost_eval\\",\\"msg\\":\\"Cost status is %s\\"}]}}]}]}\\n", status
                  } else {
                    print "{\\"result\\":[{\\"expressions\\":[{\\"value\\":{}}]}]}"
                  }
                }
                ' "$INFRACOST_DATA"
                """);
        when(opaBinaryService.getOpaBinary(Mockito.any())).thenReturn(failClosedOpa);
        File hardDir = createPolicyBundle("bundle-fail-closed", "require-cost", "HARD_MANDATORY");

        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setJobId("102");
        job.setStepId("step-plan-2");
        job.setEnvironmentVariables(new HashMap<>(Map.of("INFRACOST_API_KEY", secret)));

        StringBuilder logs = new StringBuilder();
        InfracostResult costResult = infracostService.evaluateCost(job, workDir, planJson, logs::append);

        assertEquals(InfracostResult.Status.ERROR, costResult.getStatus());
        assertTrue(costResult.getErrorMessage().contains("API failure with key"));
        assertFalse(costResult.getErrorMessage().contains(secret));
        assertFalse(logs.toString().contains(secret));
        assertNotNull(costResult.getInfracostOpaDataFile());

        OpaEvaluationResult eval = opaService.evaluatePolicySet(
                PolicyContext.builder().policyId("p-strict").policyName("require-cost").enforcementLevel("HARD_MANDATORY").build(),
                List.of(), workDir, planJson, hardDir, null, costResult.getInfracostOpaDataFile(), line -> {});
        assertEquals("FAILED", eval.getStatus());
        assertEquals(1, eval.getHardMandatoryViolations());
        assertEquals("require_cost_eval", eval.getViolations().getFirst().getRuleId());
        assertTrue(eval.getViolations().getFirst().getMessage().contains("Cost status is ERROR"));
    }

    private File writeScript(String name, String content) throws IOException {
        File file = tempDir.resolve(name).toFile();
        Files.writeString(file.toPath(), content);
        assertTrue(file.setExecutable(true, true));
        return file;
    }

    private File createPolicyBundle(String dirName, String id, String level) throws IOException {
        File bundleDir = tempDir.resolve(dirName).toFile();
        assertTrue(bundleDir.mkdirs());
        Files.writeString(bundleDir.toPath().resolve("policy.rego"),
                "package terraform.analysis\n# " + id + " (" + level + ")\n");
        return bundleDir;
    }
}
