package io.terrakube.executor.service.mode;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import io.terrakube.common.credentials.AwsWebIdentity;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// Ignores unknown fields: BatchModeServiceImpl reads it with a plain ObjectMapper, and a field a newer
// API adds must not fail an ephemeral executor.
@JsonIgnoreProperties(ignoreUnknown = true)
@ToString
@Getter
@Setter
public class TerraformJob {

    private List<Command> commandList;
    private List<Command> onFailureList;
    private String type;
    private String organizationId;
    // Used for the provider mirror URL; null when the API does not send it.
    private String organizationName;
    private String workspaceId;
    private String jobId;
    private String stepId;
    // API clock (millis) when it dispatched this step; 0 from an API that does not send it.
    private long executionEpoch;
    private String terraformVersion;
    private String source;
    private String remoteContentHostname;
    // Single-domain API base including /api. The public ingress can differ from the executor client URL.
    private String remoteContentApiBaseUrl;
    private String branch;
    private String folder;
    private String vcsType;
    @ToString.Exclude
    private String accessToken;
    private boolean exposeVcsTokenToScripts;
    private String connectionType;
    @ToString.Exclude
    private String terraformOutput;
    private boolean showHeader;
    private boolean refresh;
    private boolean refreshOnly;
    private boolean ignoreError;
    private boolean requireSavedPlan;
    @ToString.Exclude
    private String moduleSshKey;
    // Executor-only handoff between trusted workspace cloning and Terraform init. Repository code
    // receives neither this value nor an accessor that can observe it without consuming it.
    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private char[] initSshPrivateKey;
    private String commitId;
    // The branch the checked-out commit must be on before an apply or destroy step runs. Null when the workspace
    // does not restrict apply to its branch, and from an API that does not send it.
    private String requireCommitOnBranch;
    private boolean tofu;
    private String agentUrl;
    @ToString.Exclude
    private Map<String, AwsWebIdentity> awsProviderIdentities;
    // Executor-local file selected for unaliased AWS providers. Never accepted from the wire.
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.nio.file.Path awsProviderDefaultConfig;
    @ToString.Exclude
    private HashMap<String, String> environmentVariables;
    @ToString.Exclude
    private HashMap<String, String> variables;
    // Variables of a CLI run whose value is not a string, as HCL literals, written to a variable file so they keep their type.
    @ToString.Exclude
    private HashMap<String, String> hclVariables;
    private List<Map<String, Object>> liveChanges;
    private List<Map<String, Object>> jobDiagnostics;
    private List<PolicyContext> policyList;
    private List<PolicyExemptionContext> policyExemptionList;
    private List<PolicyExemptionContext> resourcePolicyExemptionList;
    private Long deliveryRevision;
    // True only once terraform plan -detailed-exitcode returned 0 for this step, the one result
    // that proves the plan succeeded with no changes. Gates the noChangePlan context marker.
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean planSucceededWithNoChanges;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long executionDurationMs;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String executionPhase;
    // Globs of the files a plan step hands to its apply step (empty when the feature is off), and
    // whether the job has a later step that could use them.
    private List<String> artifactPatterns;
    private boolean multiStepJob;
    // Set by the plan step once it stored the bundle: where, and its sha256. Recorded on the job.
    private String artifactsUrl;
    private String artifactsChecksum;
    @ToString.Exclude
    private String workspaceToken;
    @ToString.Exclude
    private String executorServiceToken;
    private Long executorServiceTokenExpiresAtEpochSeconds;
    private boolean useApiStorageStreaming;

    public String firstFolder() {
        return folder == null ? "/" : folder.split(",", -1)[0];
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSsh() {
        return vcsType != null && vcsType.startsWith("SSH");
    }

    public void stageInitSshPrivateKey(String privateKey) {
        clearInitSshPrivateKey();
        initSshPrivateKey = privateKey.toCharArray();
    }

    public char[] takeInitSshPrivateKey() {
        char[] privateKey = initSshPrivateKey;
        initSshPrivateKey = null;
        return privateKey;
    }

    public void clearInitSshPrivateKey() {
        if (initSshPrivateKey != null) {
            Arrays.fill(initSshPrivateKey, '\0');
            initSshPrivateKey = null;
        }
    }

}
