package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Command;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.model.PolicyExemptionContext;

import io.terrakube.common.credentials.AwsWebIdentity;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@ToString
@Getter
@Setter
public class ExecutorContext {
    private List<Command> commandList;
    private List<Command> onFailureList;
    private List<String> artifactPatterns;
    private boolean multiStepJob;
    private String type;
    private String organizationId;
    // The name the registry takes in the provider mirror URL; null from an API that does not send it.
    private String organizationName;
    private String workspaceId;
    private String jobId;
    private String stepId;
    // The API's System.currentTimeMillis() when it dispatched this step. The executor builds its
    // context revisions from it, so a re-dispatched step always outranks the execution it replaces.
    private long executionEpoch;
    private String terraformVersion;
    private String source;
    // Public API hostname (io.terrakube.hostname) used by RemoteTfeService for remote-content
    // URLs; forwarded so the executor validates against the same trusted host even when
    // io.terrakube.api.url points to an internal service URL.
    private String remoteContentHostname;
    // Single-domain API base including /api. The public ingress can differ from the executor client URL.
    private String remoteContentApiBaseUrl;
    private String branch;
    private String folder;
    private String vcsType;
    private String connectionType;
    private boolean refresh;
    private boolean refreshOnly;
    private boolean showHeader;
    private boolean ignoreError;
    private boolean requireSavedPlan;
    private String accessToken;
    private boolean exposeVcsTokenToScripts;
    private String moduleSshKey;
    private String commitId;
    // The branch the checked-out commit must be on before this apply or destroy step runs, set when the workspace
    // restricts apply to its configured branch. Null otherwise, and for executors that do not read it.
    private String requireCommitOnBranch;
    private boolean tofu;
    @ToString.Exclude
    private Map<String, AwsWebIdentity> awsProviderIdentities;
    @ToString.Exclude
    private HashMap<String, String> environmentVariables;
    @ToString.Exclude
    private HashMap<String, String> variables;
    // Variables of a CLI run whose value is not a string (a list, object, number or boolean), as HCL literals.
    // They are also in variables as --var text for executors that do not read this field. An executor that does
    // writes them to a variable file instead, which keeps their type for a variable without a type constraint.
    @ToString.Exclude
    private HashMap<String, String> hclVariables;
    private List<io.terrakube.api.plugin.scheduler.job.tcl.executor.model.PolicyContext> policyList;
    private List<PolicyExemptionContext> policyExemptionList;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private List<PolicyExemptionContext> resourcePolicyExemptionList;

    @ToString.Exclude
    private String workspaceToken;
    // API-only dispatch handle, removed before returning the encrypted claim.
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String bootstrapAttempt;
    @ToString.Exclude
    private String executorServiceToken;
    private Long executorServiceTokenExpiresAtEpochSeconds;
    private boolean useApiStorageStreaming;

    // Older executors treat every entry in policyExemptionList as a rule-wide waiver.
    public void assignPolicyExemptions(List<PolicyExemptionContext> exemptions) {
        var scoped = Objects.requireNonNullElse(exemptions, List.<PolicyExemptionContext>of()).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.partitioningBy(
                        e -> e.getResourceAddress() != null && !e.getResourceAddress().isBlank()));
        policyExemptionList = scoped.get(false);
        resourcePolicyExemptionList = scoped.get(true);
    }
}
