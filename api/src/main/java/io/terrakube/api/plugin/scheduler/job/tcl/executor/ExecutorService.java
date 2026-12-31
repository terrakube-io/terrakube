package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.rs.job.JobVia;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.util.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.common.credentials.DynamicCredentialFlags;
import io.terrakube.common.routing.RemoteContentSource;
import io.terrakube.api.plugin.routing.PublicUrls;

import com.fasterxml.jackson.core.JsonProcessingException;

import io.terrakube.api.plugin.execution.WorkspaceBranches;
import io.terrakube.api.plugin.execution.JobVariablesService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral.EphemeralExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.PersistentExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.scheduler.ExecutionLease;
import io.terrakube.api.plugin.scheduler.ExecutionLeaseContext;
import io.terrakube.api.plugin.security.token.InternalTokenMintingService;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsService;
import io.terrakube.api.plugin.token.dynamic.TfcAwsCredentials;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.repository.AddressRepository;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.SshRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.collection.Collection;
import io.terrakube.api.rs.collection.Reference;
import io.terrakube.api.rs.collection.item.Item;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.address.Address;
import io.terrakube.api.rs.job.address.AddressType;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class ExecutorService {
    private io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService pull;

    @Autowired
    void setPullExecutorService(io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService pull) {
        this.pull = pull;
    }


    private static final String EPHEMERAL_EXECUTOR_FLAG = "TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR";
    static final String PLAN_ARTIFACTS_VARIABLE = "TERRAKUBE_PLAN_ARTIFACTS";
    private static final Set<String> DYNAMIC_CREDENTIALS_FLAGS = Set.of(
            "ENABLE_DYNAMIC_CREDENTIALS_AZURE",
            "ENABLE_DYNAMIC_CREDENTIALS_VAULT",
            "ENABLE_DYNAMIC_CREDENTIALS_AWS",
            "ENABLE_DYNAMIC_CREDENTIALS_GCP");

    @Autowired
    PublicUrls publicUrls;

    @Value("${io.terrakube.tools.repository}")
    String toolsRepository;

    @Value("${io.terrakube.executor.expose-vcs-token-to-scripts:false}")
    boolean exposeVcsTokenToScripts;

    @Value("${io.terrakube.vcs.github.scope-to-single-repo:true}")
    boolean scopeToSingleRepo = true;

    @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}")
    boolean bootstrapAuthEnabled;

    @Autowired(required = false)
    InternalTokenMintingService internalTokenMintingService;

    @Autowired
    private JobVariablesService jobVariablesService;

    @Autowired
    GlobalVarRepository globalVarRepository;

    @Autowired
    SshRepository sshRepository;

    @Autowired
    VcsRepository vcsRepository;

    @Autowired
    DynamicCredentialsService dynamicCredentialsService;

    @Autowired
    EphemeralExecutorService ephemeralExecutorService;

    @Autowired
    PersistentExecutorService persistentExecutorService;

    @Autowired
    TokenService tokenService;
    @Autowired
    WorkspaceRepository workspaceRepository;
    @Autowired
    JobRepository jobRepository;
    @Autowired
    StepRepository stepRepository;
    @Autowired
    private VariableRepository variableRepository;
    @Autowired
    private CollectionResolutionService collectionResolutionService;
    @Autowired
    private AddressRepository addressRepository;
    @Autowired
    private io.terrakube.api.plugin.policy.PolicyResolutionService policyResolutionService;

    public void execute(Job job, String stepId, Flow flow) throws ExecutionException {
        execute(job, stepId, flow, null);
    }

    private UUID resolveWorkspaceOrganizationId(Job job) {
        if (job != null && job.getWorkspace() != null && job.getWorkspace().getOrganization() != null
                && job.getWorkspace().getOrganization().getId() != null) {
            return job.getWorkspace().getOrganization().getId();
        }
        return job != null && job.getOrganization() != null ? job.getOrganization().getId() : null;
    }

    private boolean belongsToOrganization(Organization resourceOrg, UUID expectedOrgId) {
        return expectedOrgId != null && resourceOrg != null && expectedOrgId.equals(resourceOrg.getId());
    }

    /**
     * Dispatches one step. {@code persistentPoolAdmission} is only given for a job the scheduler let past
     * the global FIFO gate because it looked like an ephemeral run (see {@link #isEphemeralCandidate}). The
     * real executor choice is only known once the job's variables and credentials are resolved, so if the
     * step turns out to need the shared executor pool the gate is asked again just before submission and
     * the step stays queued when it is not the oldest one waiting for the pool.
     */
    public void execute(Job job, String stepId, Flow flow, BooleanSupplier persistentPoolAdmission)
            throws ExecutionException {
        var destination = ExecutionSettings.agent(job.getWorkspace());
        if (destination != null && destination.getDispatchMode() == io.terrakube.api.rs.agent.Agent.DispatchMode.PULL
                && (!destination.getOrganization().getId().equals(job.getOrganization().getId())
                    || !pull.available(destination, stepId))) {
            throw new DispatchNotClaimedException("Waiting for a pull runner");
        }
        log.info("Pending Job: {} WorkspaceId: {}", job.getId(), job.getWorkspace().getId());

        ExecutorContext executorContext = ExecutorContext.builder().build();
        executorContext.setOrganizationId(job.getOrganization().getId().toString());
        executorContext.setOrganizationName(job.getOrganization().getName());
        executorContext.setWorkspaceId(job.getWorkspace().getId().toString());
        executorContext.setJobId(String.valueOf(job.getId()));
        executorContext.setStepId(stepId);
        executorContext.setExecutionEpoch(System.currentTimeMillis());

        if (WorkspaceBranches.REMOTE_CONTENT.equals(job.getWorkspace().getBranch())) {
            log.warn("Running remote operation, disable headers");
            executorContext.setShowHeader(false);
        } else {
            log.warn("Running default operation, enable headers");
            executorContext.setShowHeader(true);
        }

        UUID workspaceOrgId = resolveWorkspaceOrganizationId(job);
        log.info("Checking Variables");
        String source = job.getOverrideSource() == null ? job.getWorkspace().getSource() : job.getOverrideSource();
        String branch = branchFor(job);
        boolean policyEvaluation = FlowType.policyEvaluation.name().equals(flow.getType());
        boolean gitCheckout = !policyEvaluation && !WorkspaceBranches.REMOTE_CONTENT.equals(branch);
        if (gitCheckout && job.getWorkspace().getVcs() != null) {
            Vcs vcs = job.getWorkspace().getVcs();
            if (!belongsToOrganization(vcs.getOrganization(), workspaceOrgId)) {
                throw new ExecutionException("VCS does not belong to the workspace organization");
            }
            // Check the exact URL sent to the executor before acquiring even a short-lived token.
            if (!VcsApiUrlValidator.isAllowedGitSource(vcs, source)) {
                throw new ExecutionException("Workspace source does not match the VCS connection origin");
            }
            executorContext.setVcsType(vcs.getVcsType().toString());
            executorContext.setConnectionType(vcs.getConnectionType().toString());
            executorContext.setExposeVcsTokenToScripts(
                    exposeVcsTokenToScripts && scopeToSingleRepo && isScopedGitHubAppVcs(vcs));
            try {
                executorContext.setAccessToken(tokenService.getReadOnlyRepositoryAccessToken(source, vcs));
            } catch (OAuthUnavailableException e) {
                throw ExecutionException.fromOAuth(e);
            } catch (VcsTokenAcquisitionException e) {
                // Previously this exception type could not even be thrown here (RestTemplate's
                // unchecked HttpClientErrorException escaped uncaught); now it's classified and
                // must stop dispatch rather than letting the job race ahead with no token.
                if (e.isRetryable()) {
                    throw new DispatchRetryableException(e.getMessage(), e, e.getRetryAfter());
                }
                throw new ExecutionException(e.getMessage(), e);
            } catch (JsonProcessingException | NoSuchAlgorithmException | InvalidKeySpecException
                    | URISyntaxException e) {
                // Previously logged and continued, dispatching the job with no access token at
                // all. A checked token-acquisition failure must also stop dispatch.
                throw new ExecutionException(String.format(
                        "Failed to prepare VCS access token for job %d on workspace %s: %s", job.getId(),
                        job.getWorkspace().getName(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e, DispatchDiagnostic.VCS_TOKEN);
            }
            log.info("Private Repository {}", executorContext.getVcsType());
        } else if (gitCheckout && job.getWorkspace().getSsh() != null) {
            Ssh ssh = job.getWorkspace().getSsh();
            if (!belongsToOrganization(ssh.getOrganization(), workspaceOrgId)) {
                throw new ExecutionException("SSH does not belong to the workspace organization");
            }
            executorContext.setVcsType(String.format("SSH~%s", ssh.getSshType().getFileName()));
            executorContext.setAccessToken(ssh.getPrivateKey());
            log.info("Private Repository using SSH private key");
        } else {
            executorContext.setVcsType("PUBLIC");
            log.info("Public Repository");
        }

        HashMap<String, String> terraformVariables = new HashMap<>();
        HashMap<String, String> environmentVariables = new HashMap<>();
        environmentVariables.put("TF_IN_AUTOMATION", "1");
        environmentVariables.put("workspaceName", job.getWorkspace().getName());
        environmentVariables.put("organizationName", job.getOrganization().getName());
        splitWorkspaceVariablesByCategory(job, terraformVariables, environmentVariables);

        // Resolve defaults on first use. Both categories share the same rows for this dispatch attempt,
        // but a template that maps both categories needs no defaults and a retry must read them afresh.
        Lazy<VariableDefaults> defaults = Lazy.of(() -> new VariableDefaults(
                globalVarRepository.findByOrganization(job.getOrganization()),
                collectionResolutionService.resolve(job.getWorkspace(), job.getOrganization())));
        environmentVariables = loadOtherEnvironmentVariables(job, flow, environmentVariables, executorContext, defaults);
        terraformVariables = loadOtherTerraformVariables(job, flow, terraformVariables, defaults);

        if (job.getEncryptedVariables() != null) {
            try {
                Map<String, String> jobVariables = jobVariablesService.decrypt(job.getEncryptedVariables());
                if (job.isVariablesAsArguments()) {
                    Map<String, String> structured = jobVariablesService.mergeAsArguments(jobVariables, terraformVariables);
                    if (!structured.isEmpty()) {
                        executorContext.setHclVariables(new HashMap<>(structured));
                    }
                } else {
                    jobVariablesService.merge(jobVariables, terraformVariables, environmentVariables);
                }
            } catch (IllegalStateException e) {
                throw new ExecutionException(String.format("Failed to read the variables of job %d: %s",
                        job.getId(), e.getMessage()), e, DispatchDiagnostic.VARIABLES);
            }
        }

        executorContext.setVariables(terraformVariables);
        executorContext.setEnvironmentVariables(environmentVariables);

        executorContext.setCommandList(flow.getCommands());
        executorContext.setOnFailureList(flow.getOnFailure());
        executorContext.setArtifactPatterns(resolveArtifactPatterns(flow.getArtifacts(), environmentVariables));
        executorContext.setMultiStepJob(stepRepository.countByJobId(job.getId()) > 1);
        executorContext.setType(flow.getType());
        executorContext.setIgnoreError(flow.isIgnoreError());
        executorContext.setRequireSavedPlan(flow.isRequireSavedPlan()
                || (JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue().equals(job.getVia())
                        && "terraformApply".equals(flow.getType())));
        executorContext.setTerraformVersion(terraformVersionFor(job));
        executorContext.setSource(source);
        executorContext.setBranch(branch);
        if (WorkspaceBranches.REMOTE_CONTENT.equals(job.getOverrideBranch())) {
            executorContext.setShowHeader(false);
        }

        // A remote-content workspace requires a tarball URL (job.overrideSource set by
        // the Terraform CLI configuration-version upload, or workspace.source set by the
        // same flow). A manual UI run against such a workspace will arrive here with source
        // null, blank, or the literal "empty" placeholder (the initial value a brand-new
        // CLI/API workspace is created with) and would NPE later inside the executor when
        // constructing the download URL. The UI disables "Run now" for this case; this guard
        // is defense-in-depth for direct API calls / stale clients.
        if (!policyEvaluation && WorkspaceBranches.REMOTE_CONTENT.equals(executorContext.getBranch())) {
            if (executorContext.getSource() == null || executorContext.getSource().isBlank()
                    || "empty".equals(executorContext.getSource())) {
                throw new ExecutionException(
                        "Cannot run job " + job.getId() + ": workspace '" + job.getWorkspace().getName()
                                + "' has branch 'remote-content' but no configuration has been uploaded. "
                                + "Upload configuration via the terraform CLI or attach a VCS connection before running.");
            }
            String apiBaseUrl = publicUrls.apiBaseUrl();
            if (!RemoteContentSource.matchesApiBase(executorContext.getSource(), apiBaseUrl)) {
                throw new ExecutionException(
                        "Cannot run job " + job.getId()
                                + ": remote-content source URL is invalid or does not point to this Terrakube API's configuration-version endpoint.");
            }
            URI base = URI.create(apiBaseUrl);
            if ("/api".equals(base.getRawPath())) {
                executorContext.setRemoteContentApiBaseUrl(apiBaseUrl);
            } else {
                executorContext.setRemoteContentHostname(base.getRawAuthority());
            }
        }

        // A UI "Run now" job only sets overrideBranch, not overrideSource (see
        // ui/src/domain/Jobs/Create.tsx) - it arrives here relying on the workspace.source
        // fallback above. The executor's remote-content download path re-reads job.overrideSource
        // live via the API rather than trusting the dispatch payload (the same convention it
        // already follows for terraformPlan and job status elsewhere in that module), so without
        // this it would see overrideSource still null and fail even though a source was resolved
        // right here.
        persistJobOverrideSource(job, executorContext.getBranch(), executorContext.getSource());

        // For CLI/API driven (remote-content) workspaces, remember the configuration version
        // being applied so a later UI "Run now" re-queues the last applied configuration.
        persistAppliedConfigurationSource(job, flow, executorContext.getSource());

        String moduleSshId = job.getWorkspace().getModuleSshKey();
        // Remote uploads may still run terraform init. Headless policy evaluation never does.
        if (!policyEvaluation && moduleSshId != null && !moduleSshId.isBlank()) {
            UUID moduleSshUuid;
            try {
                moduleSshUuid = UUID.fromString(moduleSshId.trim());
            } catch (IllegalArgumentException e) {
                throw new ExecutionException("Invalid module SSH key identifier", e);
            }
            Optional<Ssh> ssh = sshRepository.findById(moduleSshUuid);
            if (ssh.isPresent()) {
                if (!belongsToOrganization(ssh.get().getOrganization(), workspaceOrgId)) {
                    throw new ExecutionException("Module SSH key does not belong to the workspace organization");
                }
                executorContext.setModuleSshKey(ssh.get().getPrivateKey());
            }
        }
        executorContext.setTofu(iacType(job));
        executorContext.setCommitId(job.getCommitId());
        executorContext.setRequireCommitOnBranch(commitBranchToRequire(job.getWorkspace(), flow.getType(),
                executorContext.getBranch()));
        executorContext
                .setFolder(job.getWorkspace().getFolder() != null ? job.getWorkspace().getFolder().split(",")[0] : "/");
        executorContext.setRefresh(job.isRefresh());
        executorContext.setRefreshOnly(job.isRefreshOnly());
        // An observation has no apply to block or approve. Remediation always evaluates policies.
        boolean observation = JobVia.WORKSPACE_DRIFT.getValue().equals(job.getVia())
                && TclService.isDriftCheckFlow(job.getTcl());
        if (policyResolutionService != null && !observation) {
            executorContext.setPolicyList(policyResolutionService.resolvePoliciesForJob(job));
            executorContext.assignPolicyExemptions(policyResolutionService.resolveExemptionsForJob(job));
        }
        executorContext = validateJobAddress(executorContext, job);
        executorContext.setUseApiStorageStreaming(
                "true".equalsIgnoreCase(environmentVariables.get("TERRAKUBE_STORAGE_API_STREAMING")));
        sendClaimed(job, stepId, executorContext, persistentPoolAdmission);
    }

    // Credential preparation above can take a while. Before anything leaves for an executor, the
    // scheduler's execution lock must still be this worker's and the step must not have been
    // claimed by an earlier attempt; otherwise another worker may already have submitted it.
    private void sendClaimed(Job job, String stepId, ExecutorContext executorContext,
            BooleanSupplier persistentPoolAdmission) throws ExecutionException {
        boolean ephemeral = ExecutionSettings.agent(job.getWorkspace()) == null
                && isEphemeralExecutorEnabled(executorContext.getEnvironmentVariables());
        // Checked before the claim so a step that stays queued leaves nothing to release.
        if (!ephemeral && persistentPoolAdmission != null && !persistentPoolAdmission.getAsBoolean()) {
            throw new DispatchNotClaimedException(String.format(
                    "Job %s step %s was not submitted: it needs the shared executor pool and an older job is waiting for it",
                    job.getId(), stepId));
        }
        ExecutionLease lease = ExecutionLeaseContext.current();
        if (lease != null && !lease.claimDispatch(stepId)) {
            throw new DispatchNotClaimedException(String.format(
                    "Job %s step %s was not submitted: this worker no longer holds the job's execution lock, or the step was already claimed",
                    job.getId(), stepId));
        }
        try {
            var agent = ExecutionSettings.agent(job.getWorkspace());
            if (agent != null && agent.getDispatchMode() == io.terrakube.api.rs.agent.Agent.DispatchMode.PULL) {
                pull.send(agent, executorContext);
                // DispatchNotClaimedException is pre-acceptance, so the handler below releases the Redis claim.
                // The durable offer protects this step. Only its authenticated redemption advances the job.
                throw new DispatchNotClaimedException("Waiting for pull acceptance");
            }
            if (ephemeral) {
                ephemeralExecutorService.send(job, executorContext);
            } else {
                persistentExecutorService.send(job, executorContext);
            }
        } catch (ExecutorUnavailableException e) {
            // Release the claim immediately only for pre-acceptance failures (connection refused,
            // DNS, HTTP 503). Ambiguous post-send failures (read timeout, 502/504) retain the 5m
            // claim so non-idempotent steps (terraformApply) cannot be double-dispatched while an
            // executor is still cloning the repo, while still recovering once the claim TTL expires.
            if (lease != null && !e.mayHaveBeenAccepted()) {
                lease.releaseDispatchClaim(stepId);
            }
            throw e;
        }
    }

    /**
     * The globs of files a plan step hands to its apply step. A workspace (or organization) can set
     * the {@value #PLAN_ARTIFACTS_VARIABLE} environment variable to choose them without a template of
     * its own: when it is present it replaces the template's {@code artifacts:} list, and an empty
     * value switches the feature off for that workspace. The value is handed to the executor as one
     * entry, which splits it into patterns (new lines, or commas outside braces).
     */
    static List<String> resolveArtifactPatterns(List<String> templatePatterns, Map<String, String> environmentVariables) {
        if (environmentVariables == null || !environmentVariables.containsKey(PLAN_ARTIFACTS_VARIABLE)) {
            return templatePatterns;
        }
        String value = environmentVariables.get(PLAN_ARTIFACTS_VARIABLE);
        return value == null || value.isBlank() ? List.of() : List.of(value);
    }

    /**
     * Cheap, side-effect-free guess whether the job will run as an ephemeral Kubernetes Job, so the
     * scheduler does not hold it behind older jobs that are waiting for the shared executor pool (an
     * ephemeral run never takes a pool slot). It looks the flag up the way {@link #execute} would load it,
     * one key at a time: the workspace variable first, then, for a template that declares {@code inputsEnv}
     * (or imports them), only the organization global variables those inputs map to, otherwise every
     * organization global variable and then the collections. It does not resolve credentials or tokens. A
     * wrong answer is safe: see {@link #execute(Job, String, Flow, BooleanSupplier)}.
     */
    public boolean isEphemeralCandidate(Job job, Flow flow) {
        Workspace workspace = job.getWorkspace();
        if (ExecutionSettings.agent(workspace) != null) {
            return false;
        }
        Optional<Variable> workspaceFlag = variableRepository.findFirstByWorkspaceAndCategoryAndKey(workspace,
                Category.ENV, EPHEMERAL_EXECUTOR_FLAG);
        if (workspaceFlag.isPresent()) {
            return isEnabled(workspaceFlag.get().getValue());
        }
        if (declaresEnvInputs(flow)) {
            // loadOtherEnvironmentVariables skips the organization defaults and the collections for such a
            // template and only maps the declared inputs, so the flag is only set if one of them maps it.
            return isEnabled(declaredEnvInput(job, flow));
        }
        Optional<Globalvar> globalFlag = Optional.ofNullable(globalVarRepository
                .getGlobalvarByOrganizationAndCategoryAndKey(job.getOrganization(), Category.ENV,
                        EPHEMERAL_EXECUTOR_FLAG));
        if (globalFlag.isPresent()) {
            return isEnabled(globalFlag.get().getValue());
        }
        for (Collection collection : collectionResolutionService.resolve(workspace, job.getOrganization())) {
            for (Item item : collection.getItem()) {
                if (item.getCategory() == Category.ENV && EPHEMERAL_EXECUTOR_FLAG.equals(item.getKey())) {
                    return isEnabled(item.getValue());
                }
            }
        }
        return false;
    }

    private static boolean declaresEnvInputs(Flow flow) {
        return flow.getInputsEnv() != null
                || (flow.getImportCommands() != null && flow.getImportCommands().getInputsEnv() != null);
    }

    // Same order as loadOtherEnvironmentVariables: imported inputs first, then the step's own, first one wins.
    private String declaredEnvInput(Job job, Flow flow) {
        List<Map<String, String>> inputs = new ArrayList<>();
        if (flow.getImportCommands() != null && flow.getImportCommands().getInputsEnv() != null) {
            inputs.add(flow.getImportCommands().getInputsEnv());
        }
        if (flow.getInputsEnv() != null) {
            inputs.add(flow.getInputsEnv());
        }
        for (Map<String, String> mapping : inputs) {
            String source = mapping.get(EPHEMERAL_EXECUTOR_FLAG);
            if (source != null) {
                Globalvar globalvar = globalVarRepository.getGlobalvarByOrganizationAndCategoryAndKey(
                        job.getOrganization(), Category.ENV, source.replace("$", ""));
                if (globalvar != null) {
                    return globalvar.getValue();
                }
            }
        }
        return null;
    }

    private static boolean isEnabled(String value) {
        return value != null && !"0".equals(value);
    }

    static boolean isEphemeralExecutorEnabled(Map<String, String> environmentVariables) {
        return environmentVariables.containsKey(EPHEMERAL_EXECUTOR_FLAG)
                && !"0".equals(environmentVariables.get(EPHEMERAL_EXECUTOR_FLAG));
    }

    void splitWorkspaceVariablesByCategory(Job job, HashMap<String, String> terraformVariables,
            HashMap<String, String> environmentVariables) throws ExecutionException {
        List<Variable> variableList = variableRepository.findByWorkspace(job.getWorkspace()).orElse(new ArrayList<>());
        for (Variable variable : variableList) {
            if (variable.getCategory() == null) {
                throw new ExecutionException(String.format(
                        "Cannot run job %s: workspace '%s' has variable '%s' with no category (expected TERRAFORM, ENV or POLICY). "
                                + "Update the variable's category before retrying.",
                        job.getId(), job.getWorkspace().getName(), variable.getKey()), null, DispatchDiagnostic.VARIABLES);
            }
            if (Category.TERRAFORM.equals(variable.getCategory())) {
                log.info("Adding terraform variable, Key: {}", variable.getKey());
                terraformVariables.put(variable.getKey(), variable.getValue());
            } else if (Category.ENV.equals(variable.getCategory())) {
                log.info("Adding environment variable, Key: {}", variable.getKey());
                environmentVariables.put(variable.getKey(), variable.getValue());
            }
        }
    }

    /**
     * The version every step of this job runs with. A job that already resolved its version constraint
     * keeps that exact version: a plan file can only be read by the version that wrote it, and re-resolving
     * a range such as ">= 1.3.0" can pick a newer release between plan and apply. Until one is resolved the
     * workspace's value (an exact version or a constraint) is passed through.
     */
    /**
     * The branch or tag a job runs: its own, or the first entry of the workspace branch. The executor adds
     * {@code refs/heads/} or {@code refs/tags/} itself, so a full ref is shortened.
     */
    static String branchFor(Job job) {
        String override = job.getOverrideBranch();
        return override == null || override.isBlank()
                ? WorkspaceBranches.firstBranch(job.getWorkspace().getBranch())
                : WorkspaceBranches.shortName(override);
    }

    static String terraformVersionFor(Job job) {
        String resolved = job.getResolvedTerraformVersion();
        return resolved != null && !resolved.isBlank() ? resolved : job.getWorkspace().getTerraformVersion();
    }

    ExecutorContext validateJobAddress(ExecutorContext executorContext, Job job) {
        // Queried, not job.getAddress(): this runs after ScheduleJob has deliberately released its
        // transaction before making external calls (see ScheduleJob's class comment), and
        // Job.address is a lazy @OneToMany with no fetch override - job.getAddress() would throw
        // LazyInitializationException here with no session left to initialize the proxy through.
        List<Address> addressList = addressRepository.findByJob(job);
        if (!addressList.isEmpty() && (job.getTerraformPlan() == null || job.getTerraformPlan().isEmpty())) {
            StringBuilder tfCliArgsPlan= new StringBuilder();
            for(Address address : addressList) {
                if (address.getType().equals(AddressType.TARGET)) {
                    tfCliArgsPlan.append(String.format(" -target=\"%s\"", escapeCliAddress(address.getName())));
                }

                if (address.getType().equals(AddressType.REPLACE)) {
                    tfCliArgsPlan.append(String.format(" -replace=\"%s\"", escapeCliAddress(address.getName())));
                }
            }

            if(!tfCliArgsPlan.isEmpty()) {
                log.info("Adding TF_CLI_ARGS_PLAN to environment variables: {}", tfCliArgsPlan.toString());
                executorContext.getEnvironmentVariables()
                        .merge("TF_CLI_ARGS_plan", tfCliArgsPlan.toString(), (existing, addresses) -> existing + addresses);
            }
        }

        return executorContext;
    }

    private String escapeCliAddress(String address) {
        if (address == null) {
            return "";
        }
        return address.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private boolean iacType(Job job) {
        return job.getWorkspace().getIacType() != null && job.getWorkspace().getIacType().equals("terraform") ? false
                : true;
    }

    /**
     * The branch the checked-out commit of an apply or destroy step must be on, when the workspace restricts apply to
     * its configured branch. The job was checked when it was created, but the executor fetches a commit by id and
     * that commit can live on another branch, so it checks the commit itself before it runs. Content uploaded by the
     * Terraform CLI has no repository to check.
     */
    static String commitBranchToRequire(Workspace workspace, String flowType, String branch) {
        if (!workspace.isRestrictApplyToConfiguredBranch() || WorkspaceBranches.REMOTE_CONTENT.equals(branch)) {
            return null;
        }
        boolean changesInfrastructure = FlowType.terraformApply.name().equals(flowType)
                || FlowType.terraformDestroy.name().equals(flowType);
        return changesInfrastructure
                ? WorkspaceBranches.shortName(WorkspaceBranches.firstBranch(workspace.getBranch()))
                : null;
    }

    /**
     * Persists the resolved source directly onto the job for CLI/API driven (remote-content) jobs
     * whose overrideSource was not already set at creation time. A UI "Run now" job is the case
     * that matters here: it only sets overrideBranch, so it reaches execute() with
     * job.overrideSource still null and executorContext.getSource() resolved purely from the
     * workspace.source fallback above. Genuine CLI-driven runs are unaffected - RemoteTfeService
     * .createRun already sets job.overrideSource at creation, so this method is a no-op for them.
     *
     * Runs for every remote-content flow type (plan, apply, destroy), not just apply: whichever
     * flow this job runs, the executor still needs a non-null job.overrideSource to download the
     * tarball. Contrast with persistAppliedConfigurationSource below, which is deliberately
     * apply-only because it tracks the workspace's *last applied* configuration for future runs,
     * not what this job itself needs to run right now.
     *
     * VCS/SSH backed workspaces are intentionally skipped, matching persistAppliedConfigurationSource
     * below: the "Run now" branch name field is free text, so a VCS-backed workspace could arrive
     * here with branch resolved to the literal string "remote-content" (e.g. a mistyped/pasted
     * value). Without this check, executorContext.getSource() would resolve to the workspace's git
     * URL (not blank, so it would pass the checks below) and get persisted as job.overrideSource -
     * turning today's clear "no configuration has been uploaded" failure into a confusing one where
     * the executor tries to download a git URL as a tarball.
     */
    void persistJobOverrideSource(Job job, String branch, String resolvedSource) {
        if (job.getOverrideSource() != null) {
            return;
        }
        if (!WorkspaceBranches.REMOTE_CONTENT.equals(branch)) {
            return;
        }
        Workspace workspace = job.getWorkspace();
        if (workspace.getVcs() != null || workspace.getSsh() != null) {
            return;
        }
        if (resolvedSource == null || resolvedSource.isBlank() || "empty".equals(resolvedSource)) {
            return;
        }
        if (!RemoteContentSource.matchesApiBase(resolvedSource, publicUrls.apiBaseUrl())) {
            log.warn("Refusing to persist untrusted overrideSource onto job {}: {}", job.getId(), resolvedSource);
            return;
        }
        log.info("Persisting resolved configuration source onto job {} for remote-content workspace",
                job.getId());
        job.setOverrideSource(resolvedSource);
        jobRepository.save(job);
    }

    /**
     * Persists the configuration version being applied onto workspace.source for CLI/API driven
     * (remote-content) workspaces. This is only done when a terraformApply flow is dispatched
     * (i.e. the plan was approved and the apply is being attempted), so the stored source reflects
     * the last configuration version that reached apply - regardless of whether the apply then
     * succeeds or fails. This lets a later UI "Run now" re-queue that same configuration version.
     *
     * VCS/SSH backed workspaces are intentionally skipped: their source points at a git repository
     * and must not be overwritten with a configuration-version tarball URL.
     */
    void persistAppliedConfigurationSource(Job job, Flow flow, String resolvedSource) {
        if (flow == null || !FlowType.terraformApply.name().equals(flow.getType())) {
            return;
        }
        Workspace workspace = job.getWorkspace();
        if (workspace.getVcs() != null || workspace.getSsh() != null) {
            return;
        }
        if (!WorkspaceBranches.REMOTE_CONTENT.equals(workspace.getBranch())) {
            return;
        }
        if (resolvedSource == null || resolvedSource.isBlank()) {
            return;
        }
        if (!RemoteContentSource.matchesApiBase(resolvedSource, publicUrls.apiBaseUrl())) {
            log.warn("Refusing to persist untrusted applied configuration source onto workspace {}: {}",
                    workspace.getName(), resolvedSource);
            return;
        }
        if (resolvedSource.equals(workspace.getSource())) {
            return;
        }
        log.info("Updating workspace {} source to last applied configuration for remote-content workspace",
                workspace.getName());
        workspace.setSource(resolvedSource);
        workspaceRepository.updateSource(workspace.getId(), resolvedSource);
    }

    private HashMap<String, String> loadOtherEnvironmentVariables(Job job, Flow flow,
            HashMap<String, String> workspaceEnvVariables, ExecutorContext executorContext,
            Lazy<VariableDefaults> defaults) throws ExecutionException {
        if (flow.getInputsEnv() != null
                || (flow.getImportCommands() != null && flow.getImportCommands().getInputsEnv() != null)) {
            if (flow.getImportCommands() != null && flow.getImportCommands().getInputsEnv() != null) {
                log.info("Loading ENV inputs from ImportComands");
                workspaceEnvVariables = loadInputData(job, Category.ENV,
                        new HashMap(flow.getImportCommands().getInputsEnv()), workspaceEnvVariables);
            }

            if (flow.getInputsEnv() != null) {
                log.info("Loading ENV inputs from InputsEnv");
                workspaceEnvVariables = loadInputData(job, Category.ENV, new HashMap(flow.getInputsEnv()),
                        workspaceEnvVariables);
            }

        } else {
            log.info("Loading default env variables to job");
            workspaceEnvVariables = loadDefault(defaults.get(), Category.ENV, workspaceEnvVariables);
        }

        Set<String> awsTags;
        try {
            awsTags = TfcAwsCredentials.enabledTags(workspaceEnvVariables);
        } catch (DynamicCredentialsException e) {
            throw new ExecutionException(e.getMessage(), e);
        }
        var credentialEnvironment = workspaceEnvVariables;
        boolean workloadIdentity = credentialEnvironment.entrySet().stream()
                .anyMatch(DynamicCredentialsService::isWorkloadIdentityAudience);
        boolean dynamicCredentials = workloadIdentity || !awsTags.isEmpty() || DYNAMIC_CREDENTIALS_FLAGS.stream()
                .anyMatch(flag -> DynamicCredentialFlags.isEnabled(credentialEnvironment, flag))
                || DynamicCredentialsService.isVaultEnabled(credentialEnvironment);
        // Null when run-phase credentials are disabled globally or no dynamic credential provider is enabled.
        String runPhase = dynamicCredentials ? dynamicCredentialsService.runPhase(job, flow) : null;
        if (runPhase != null) {
            // Lets the configuration pick phase-specific secrets, e.g. a Vault path per phase.
            workspaceEnvVariables.put("TERRAKUBE_RUN_PHASE", runPhase);
            workspaceEnvVariables.put("TF_VAR_terrakube_run_phase", runPhase);
        }

        // Stop before anything is submitted when credentials cannot be issued: an executor started without them
        // only fails later with an unrelated error, and a workspace whose name would make the token subject
        // ambiguous must get no token at all (GHSA-46v9-49r4-cgrj).
        try {
            if (workloadIdentity) {
                workspaceEnvVariables.putAll(dynamicCredentialsService.generateWorkloadIdentityTokens(
                        job, workspaceEnvVariables, runPhase));
            }
            if (DynamicCredentialFlags.isEnabled(workspaceEnvVariables, "ENABLE_DYNAMIC_CREDENTIALS_AZURE")) {
                workspaceEnvVariables = dynamicCredentialsService.generateDynamicCredentialsAzure(job,
                        workspaceEnvVariables, runPhase);
            }

            // The default Vault configuration and the tagged ones (ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>).
            if (DynamicCredentialsService.isVaultEnabled(workspaceEnvVariables)) {
                workspaceEnvVariables = dynamicCredentialsService.generateDynamicCredentialsVault(job,
                        workspaceEnvVariables, runPhase);
            }

            if (!awsTags.isEmpty()) {
                executorContext.setAwsProviderIdentities(dynamicCredentialsService.generateTfcAwsCredentials(
                        job, workspaceEnvVariables, awsTags, runPhase));
                // In multi-provider mode the SDK must read each provider's selected shared config.
                if (DynamicCredentialFlags.isEnabled(workspaceEnvVariables, "ENABLE_DYNAMIC_CREDENTIALS_AWS")) {
                    workspaceEnvVariables.remove("ENABLE_DYNAMIC_CREDENTIALS_AWS");
                    workspaceEnvVariables.remove("AWS_ROLE_ARN");
                    workspaceEnvVariables.remove("AWS_WEB_IDENTITY_TOKEN_FILE");
                }
            } else if (DynamicCredentialFlags.isEnabled(workspaceEnvVariables, "ENABLE_DYNAMIC_CREDENTIALS_AWS")) {
                workspaceEnvVariables = dynamicCredentialsService.generateDynamicCredentialsAws(job, workspaceEnvVariables,
                        runPhase);
            }

            if (DynamicCredentialFlags.isEnabled(workspaceEnvVariables, "ENABLE_DYNAMIC_CREDENTIALS_GCP")) {
                workspaceEnvVariables = dynamicCredentialsService.generateDynamicCredentialsGcp(job, workspaceEnvVariables,
                        runPhase);
            }
        } catch (DynamicCredentialsException e) {
            if (e.isRetryable()) {
                throw new DispatchRetryableException(e.getMessage(), e, null);
            }
            throw new ExecutionException(e.getMessage(), e);
        }

        if (workspaceEnvVariables.containsKey("PRIVATE_EXTENSION_VCS_ID_AUTH") && hasScriptCommands(flow)) {
            log.warn(
                    "Found PRIVATE_EXTENSION_VCS_ID_AUTH, adding authentication information for private extension repository");

            String extensionVcsIdRaw = workspaceEnvVariables.get("PRIVATE_EXTENSION_VCS_ID_AUTH");
            if (extensionVcsIdRaw != null && !extensionVcsIdRaw.isBlank()) {
                UUID extensionVcsId;
                try {
                    extensionVcsId = UUID.fromString(extensionVcsIdRaw.trim());
                } catch (IllegalArgumentException e) {
                    throw new ExecutionException("Invalid VCS identifier for private extension repository", e);
                }

                Optional<Vcs> vcs = vcsRepository.findById(extensionVcsId);
                if (vcs.isPresent()) {
                    if (!belongsToOrganization(vcs.get().getOrganization(), resolveWorkspaceOrganizationId(job))) {
                        throw new ExecutionException(
                                "VCS for private extension repository does not belong to the workspace organization");
                    }
                    workspaceEnvVariables.put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TYPE", vcs.get().getVcsType().toString());
                    workspaceEnvVariables.put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN_TYPE",
                            vcs.get().getConnectionType().toString());

                    if (vcs.get().getConnectionType() == VcsConnectionType.OAUTH) {
                        try {
                            workspaceEnvVariables.put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", tokenService.currentToken(vcs.get()));
                        } catch (OAuthUnavailableException e) {
                            throw ExecutionException.fromOAuth(e);
                        }
                    } else {
                        if (toolsRepository == null || toolsRepository.isEmpty()) {
                            log.error(
                                    "Missing tools repository configuration while configuring private extensions for job {} on workspace {}",
                                    job.getId(), job.getWorkspace().getName());
                        } else {
                            try {
                                String accessToken = tokenService.getReadOnlyRepositoryAccessToken(toolsRepository, vcs.get());
                                workspaceEnvVariables.put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", accessToken);
                            } catch (VcsTokenAcquisitionException | JsonProcessingException | NoSuchAlgorithmException
                                    | InvalidKeySpecException | URISyntaxException e) {
                                // Fixed for consistency with the main workspace-token fetch above: a
                                // failure here must stop dispatch rather than silently proceeding with
                                // no private-extension-repo token. Not wired into the bounded
                                // dispatch-retry budget (ScheduleJob) - this is a secondary env-var
                                // lookup, not the primary dispatch path.
                                throw new ExecutionException(String.format(
                                        "Failed to fetch access token for private extension repository for job %d on workspace %s: %s",
                                        job.getId(), job.getWorkspace().getName(),
                                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e, DispatchDiagnostic.VCS_TOKEN);
                            }
                        }
                    }
                } else {
                    log.error("VCS for private extension repository not found");
                }
            }
        }

        return workspaceEnvVariables;
    }

    private HashMap<String, String> loadOtherTerraformVariables(Job job, Flow flow,
            HashMap<String, String> workspaceTerraformVariables, Lazy<VariableDefaults> defaults) {
        if (flow.getInputsTerraform() != null
                || (flow.getImportCommands() != null && flow.getImportCommands().getInputsTerraform() != null)) {
            if (flow.getImportCommands() != null && flow.getImportCommands().getInputsTerraform() != null) {
                log.info("Loading TERRAFORM inputs from ImportComands");
                workspaceTerraformVariables = loadInputData(job, Category.TERRAFORM,
                        new HashMap(flow.getImportCommands().getInputsTerraform()), workspaceTerraformVariables);
            }

            if (flow.getInputsTerraform() != null) {
                log.info("Loading TERRAFORM inputs from InputsTerraform");
                workspaceTerraformVariables = loadInputData(job, Category.TERRAFORM,
                        new HashMap(flow.getInputsTerraform()), workspaceTerraformVariables);
            }

        } else {
            log.info("Loading default env variables to job");
            workspaceTerraformVariables = loadDefault(defaults.get(), Category.TERRAFORM, workspaceTerraformVariables);
        }
        return workspaceTerraformVariables;
    }

    private HashMap<String, String> loadInputData(Job job, Category categoryVar, HashMap<String, String> importFrom,
            HashMap<String, String> importTo) {
        Map<String, String> finalWorkspaceEnvVariables = importTo;
        importFrom.forEach((key, value) -> {
            java.lang.String searchValue = value.replace("$", "");
            Globalvar globalvar = globalVarRepository.getGlobalvarByOrganizationAndCategoryAndKey(job.getOrganization(),
                    categoryVar, searchValue);
            log.info("Searching globalvar {} ({}) in Org {} found {}", searchValue, categoryVar,
                    job.getOrganization().getName(), (globalvar != null) ? true : false);
            if (globalvar != null) {
                finalWorkspaceEnvVariables.putIfAbsent(key, globalvar.getValue());
            }
        });

        return new HashMap(finalWorkspaceEnvVariables);
    }

    private record VariableDefaults(List<Globalvar> globals, List<Collection> collections) {
    }

    private HashMap<String, String> loadDefault(VariableDefaults defaults, Category category,
            HashMap<String, String> workspaceData) {
        for (Globalvar globalvar : defaults.globals()) {
            if (globalvar.getCategory().equals(category)) {
                workspaceData.putIfAbsent(globalvar.getKey(), globalvar.getValue());
                log.info("Adding {} Global Variable Key: {} Value {}", category, globalvar.getKey(),
                        globalvar.isSensitive() ? "sensitive" : globalvar.getValue());
            }
        }

        // This runs after ScheduleJob has deliberately released its transaction before making
        // external calls. The repository query fetches Collection.item, preventing a detached
        // collection proxy from trying to acquire a session here.
        defaults.collections().forEach(collection -> {
            log.info("Adding data from collection {} using priority {}", collection.getName(), collection.getPriority());

            for (Item item : collection.getItem()) {
                if (item.getCategory().equals(category)) {
                    workspaceData.putIfAbsent(item.getKey(), item.getValue());
                }
            }
        });

        return workspaceData;
    }

    private static boolean isScopedGitHubAppVcs(Vcs vcs) {
        return vcs != null
                && vcs.getVcsType() == VcsType.GITHUB
                && vcs.getConnectionType() == VcsConnectionType.STANDALONE
                && (vcs.getAccessToken() == null || vcs.getAccessToken().isEmpty());
    }

    private static boolean hasScriptCommands(Flow flow) {
        return flow != null && (
                (flow.getCommands() != null && !flow.getCommands().isEmpty())
                || (flow.getOnFailure() != null && !flow.getOnFailure().isEmpty())
        );
    }
}
