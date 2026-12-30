package io.terrakube.api.plugin.vcs;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.logs.StepOutputReader;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GithubCommitStatus;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitlabCommitStatus;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.PolicyEvaluationRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.policy.PolicyEvaluation;
import io.terrakube.api.rs.policy.PolicyEvaluationStatus;
import io.terrakube.api.rs.policy.PolicyOverride;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrCommentPolicyTest {

    @Mock
    private GitHubWebhookService gitHubWebhookService;
    @Mock
    private GitLabWebhookService gitLabWebhookService;
    @Mock
    private BitBucketWebhookService bitBucketWebhookService;
    @Mock
    private JobRepository jobRepository;
    @Mock
    private StepRepository stepRepository;
    @Mock
    private StorageTypeService storageTypeService;
    @Mock
    private StepOutputReader stepOutputReader;
    @Mock
    private PolicyEvaluationRepository policyEvaluationRepository;

    private ObjectMapper objectMapper;
    private PrCommentService prCommentService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        prCommentService = new PrCommentService(
                gitHubWebhookService,
                gitLabWebhookService,
                bitBucketWebhookService,
                jobRepository,
                stepRepository,
                storageTypeService,
                stepOutputReader,
                objectMapper,
                policyEvaluationRepository,
                org.mockito.Mockito.mock(io.terrakube.api.repository.WebhookEventRepository.class)
        );
        ReflectionTestUtils.setField(prCommentService, "uiUrl", "https://terrakube.io");
    }

    private Job createTestJob(VcsType vcsType) {
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("enterprise");

        Vcs vcs = new Vcs();
        vcs.setVcsType(vcsType);
        vcs.setApiUrl("https://api.github.com");

        Workspace ws = new Workspace();
        ws.setId(UUID.randomUUID());
        ws.setName("production-cluster");
        ws.setOrganization(org);
        ws.setVcs(vcs);

        Job job = new Job();
        job.setId(456);
        job.setWorkspace(ws);
        job.setCommitId("a1b2c3d4e5f6");
        job.setPrNumber(12);
        return job;
    }

    @Test
    void testPolicyGuardrailsSummaryWithExemption() {
        Job job = createTestJob(VcsType.GITHUB);

        String contextJson = """
                {
                  "policyEvaluation": {
                    "status": "PASSED",
                    "passedRules": 12,
                    "warningRules": 1,
                    "softMandatoryViolations": 0,
                    "hardMandatoryViolations": 0,
                    "results": [
                      {
                        "policySetName": "azure-networking",
                        "enforcementLevel": "hard-mandatory",
                        "status": "PASSED",
                        "exemptedViolations": [
                          {
                            "ruleId": "azure_apim_no_public_network",
                            "address": "azurerm_api_management.partner_gateway",
                            "resourceAddress": "azurerm_api_management.partner_gateway",
                            "ticketReference": "SEC-8842",
                            "expiresAt": "2026-12-31T00:00:00.000Z",
                            "justification": "Approved third-party integration gateway for Partner Corp"
                          }
                        ]
                      },
                      {
                        "policySetName": "enterprise-blast-radius",
                        "enforcementLevel": "advisory",
                        "status": "WARNING",
                        "violations": [
                          {
                            "ruleId": "storage_deletion_check",
                            "address": "azurerm_storage_account.sa",
                            "message": "Deleting storage account"
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        when(storageTypeService.getContext(456)).thenReturn(contextJson);
        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of());

        Optional<String> summaryOpt = prCommentService.renderPolicyGuardrailsSummary(job);
        assertTrue(summaryOpt.isPresent());
        String summary = summaryOpt.get();

        assertTrue(summary.contains("### 🛡️ Terrakube Policy Guardrails: PASSED (WITH EXEMPTION)"));
        assertTrue(summary.contains("| Policy Set | Status / Severity | Resource | Details / Justification |"));
        assertTrue(summary.contains("`azure-networking`"));
        assertTrue(summary.contains("🛡️ **EXEMPTED**"));
        assertTrue(summary.contains("`azurerm_api_management.partner_gateway`"));
        assertTrue(summary.contains("Rule: `azure_apim_no_public_network`"));
        assertTrue(summary.contains("Scope: `azurerm_api_management.partner_gateway`"));
        assertTrue(summary.contains("Ticket: **SEC-8842**"));
        assertTrue(summary.contains("(Expires: 2026-12-31)"));
        assertTrue(summary.contains("_Approved third-party integration gateway for Partner Corp_"));

        assertTrue(summary.contains("`enterprise-blast-radius`"));
        assertTrue(summary.contains("ℹ️ Advisory"));
        assertTrue(summary.contains("`azurerm_storage_account.sa`"));
        assertTrue(summary.contains("Deleting storage account"));

        assertTrue(summary.contains("[View Full Policy Evaluation in Terrakube](https://terrakube.io/organizations/"));
    }

    @Test
    void testPolicyGuardrailsSummaryFailedHardMandatory() {
        Job job = createTestJob(VcsType.GITHUB);

        String contextJson = """
                {
                  "policyEvaluation": {
                    "status": "FAILED",
                    "passedRules": 5,
                    "warningRules": 0,
                    "softMandatoryViolations": 0,
                    "hardMandatoryViolations": 1,
                    "results": [
                      {
                        "policySetName": "security-baseline",
                        "enforcementLevel": "hard-mandatory",
                        "status": "FAILED",
                        "violations": [
                          {
                            "ruleId": "no_public_ssh",
                            "address": "azurerm_network_security_rule.allow_ssh",
                            "message": "Inbound SSH port 22 open to 0.0.0.0/0"
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        when(storageTypeService.getContext(456)).thenReturn(contextJson);
        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of());

        Optional<String> summaryOpt = prCommentService.renderPolicyGuardrailsSummary(job);
        assertTrue(summaryOpt.isPresent());
        String summary = summaryOpt.get();

        assertTrue(summary.contains("### 🛡️ Terrakube Policy Guardrails: FAILED"));
        assertTrue(summary.contains("❌ **FAILED** (Hard)"));
        assertTrue(summary.contains("`azurerm_network_security_rule.allow_ssh`"));
        assertTrue(summary.contains("Inbound SSH port 22 open to 0.0.0.0/0"));
    }

    @Test
    void testPolicyGuardrailsSummaryEscapesPipesInCells() {
        Job job = createTestJob(VcsType.GITHUB);

        String contextJson = """
                {
                  "policyEvaluation": {
                    "status": "FAILED",
                    "hardMandatoryViolations": 1,
                    "results": [
                      {
                        "policySetName": "set|a",
                        "enforcementLevel": "hard-mandatory",
                        "status": "FAILED",
                        "exemptedViolations": [
                          {
                            "ruleId": "rule|x",
                            "address": "grants[\\"WH|EXEMPT\\"]",
                            "justification": "ok|fine"
                          }
                        ],
                        "violations": [
                          {
                            "ruleId": "rule|y",
                            "address": "grants[\\"WH|ANALYST\\"]",
                            "message": "a|b"
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        when(storageTypeService.getContext(456)).thenReturn(contextJson);
        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of());

        String summary = prCommentService.renderPolicyGuardrailsSummary(job).orElseThrow();

        assertTrue(summary.contains(
                "| `set\\|a` | 🛡️ **EXEMPTED** | `grants[\"WH\\|EXEMPT\"]` | Rule: `rule\\|x`<br/>Scope: All resources<br/>_ok\\|fine_ |"));
        assertTrue(summary.contains(
                "| `set\\|a` | ❌ **FAILED** (Hard) | `grants[\"WH\\|ANALYST\"]` | Rule: `rule\\|y`<br/>a\\|b |"));
    }

    @Test
    void testPolicyGuardrailsSummaryAsSentByExecutor() {
        Job job = createTestJob(VcsType.GITHUB);

        // The executor serializes every PolicyViolation field, so violations without an
        // exemption carry explicit nulls, and enforcementLevel is the enum name.
        String contextJson = """
                {
                  "policyEvaluation": {
                    "status": "FAILED",
                    "warningRules": 1,
                    "softMandatoryViolations": 1,
                    "hardMandatoryViolations": 0,
                    "results": [
                      {
                        "policySetName": "destructive-changes",
                        "enforcementLevel": "ADVISORY",
                        "violations": [
                          {
                            "ruleId": "resource_deleted",
                            "address": "example_resource.this",
                            "message": "plan destroys example_resource.this",
                            "status": "WARNING",
                            "ticketReference": null,
                            "expiresAt": null,
                            "justification": null
                          }
                        ]
                      },
                      {
                        "policySetName": "change-window",
                        "enforcementLevel": "SOFT_MANDATORY",
                        "exemptedViolations": [
                          {
                            "ruleId": "outside_change_window",
                            "address": "example_resource.exempt",
                            "message": "apply outside the change window",
                            "status": "EXEMPTED",
                            "ticketReference": "CHG-123",
                            "expiresAt": null,
                            "justification": null
                          }
                        ],
                        "violations": [
                          {
                            "ruleId": "outside_change_window",
                            "address": "global",
                            "message": "apply outside the change window",
                            "status": "FAILED",
                            "ticketReference": null,
                            "expiresAt": null,
                            "justification": null
                          }
                        ]
                      },
                      {
                        "policySetName": null,
                        "policySetId": "policy-set-id",
                        "enforcementLevel": "ADVISORY",
                        "violations": [
                          {
                            "ruleId": "tag_missing",
                            "address": null,
                            "message": "resource has no owner tag",
                            "status": null,
                            "ticketReference": null,
                            "expiresAt": null,
                            "justification": null
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        when(storageTypeService.getContext(456)).thenReturn(contextJson);
        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of());

        String summary = prCommentService.renderPolicyGuardrailsSummary(job).orElseThrow();

        assertTrue(summary.contains("| `destructive-changes` | ℹ️ Advisory | `example_resource.this` | "
                + "Rule: `resource_deleted`<br/>plan destroys example_resource.this |"));
        assertTrue(summary.contains("| `change-window` | ⚠️ **FAILED** (Soft) | `global` |"));
        // An exemption with a ticket but no expiry: the ticket is shown, the expiry is left out.
        assertTrue(summary.contains("| `change-window` | 🛡️ **EXEMPTED** | `example_resource.exempt` | "
                + "Rule: `outside_change_window`<br/>Scope: All resources<br/>Ticket: **CHG-123**<br/>apply outside the change window |"));
        // A null policySetName falls back to policySetId, and a null address to "-".
        assertTrue(summary.contains("| `policy-set-id` | ℹ️ Advisory | `-` | "
                + "Rule: `tag_missing`<br/>resource has no owner tag |"));
        assertFalse(summary.contains("❌ **FAILED** (Hard)"));
        assertFalse(summary.contains("Ticket: **null**"));
        assertFalse(summary.contains("Expires: null"));
        assertFalse(summary.contains("`null`"));
    }

    @Test
    void testPolicyCommitStatusGitHubExemptedSuccess() {
        Job job = createTestJob(VcsType.GITHUB);

        String contextJson = """
                {
                  "policyEvaluation": {
                    "status": "PASSED",
                    "hardMandatoryViolations": 0,
                    "softMandatoryViolations": 0,
                    "results": [
                      {
                        "exemptedViolations": [
                          {
                            "ruleId": "test_rule"
                          }
                        ]
                      }
                    ]
                  }
                }
                """;

        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of());
        when(storageTypeService.getContext(456)).thenReturn(contextJson);

        prCommentService.sendPolicyCommitStatus(job);

        verify(gitHubWebhookService).sendCommitStatus(
                eq(job),
                eq("terrakube/policy-check"),
                eq(GithubCommitStatus.success),
                argThat(desc -> desc.contains("exemptions"))
        );
        verify(gitLabWebhookService, never()).sendCommitStatus(any(), any(), any(), any());
    }

    @Test
    void testPolicyCommitStatusGitLabFailed() {
        Job job = createTestJob(VcsType.GITLAB);

        PolicyEvaluation eval = new PolicyEvaluation();
        eval.setStatus(PolicyEvaluationStatus.FAILED);
        eval.setHardMandatoryViolations(2);
        eval.setSoftMandatoryViolations(1);

        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of(eval));

        prCommentService.sendPolicyCommitStatus(job);

        verify(gitLabWebhookService).sendCommitStatus(
                eq(job),
                eq("terrakube/policy-check"),
                eq(GitlabCommitStatus.failed),
                argThat(desc -> desc.contains("failed") && desc.contains("2 hard"))
        );
        verify(gitHubWebhookService, never()).sendCommitStatus(any(), any(), any(), any());
    }

    @Test
    void testPolicyCommitStatusSoftMandatoryOverridden() {
        Job job = createTestJob(VcsType.GITHUB);

        PolicyEvaluation eval = new PolicyEvaluation();
        eval.setStatus(PolicyEvaluationStatus.PASSED);
        eval.setHardMandatoryViolations(0);
        eval.setSoftMandatoryViolations(1);

        PolicyOverride override = new PolicyOverride();
        override.setJustification("Urgent hotfix approved by SecOps");
        eval.setOverride(override);

        when(policyEvaluationRepository.findByJob(job)).thenReturn(List.of(eval));

        prCommentService.sendPolicyCommitStatus(job);

        verify(gitHubWebhookService).sendCommitStatus(
                eq(job),
                eq("terrakube/policy-check"),
                eq(GithubCommitStatus.success),
                argThat(desc -> desc.contains("overridden"))
        );
    }
}
