package io.terrakube.api.plugin.state;

import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.JobStatusChangeService;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.plugin.state.model.apply.ApplyRunData;
import io.terrakube.api.plugin.state.model.apply.ApplyRunModel;
import io.terrakube.api.plugin.state.model.configuration.ConfigurationData;
import io.terrakube.api.plugin.state.model.configuration.ConfigurationModel;
import io.terrakube.api.plugin.state.model.entitlement.EntitlementData;
import io.terrakube.api.plugin.state.model.entitlement.EntitlementModel;
import io.terrakube.api.plugin.state.model.generic.Resource;
import io.terrakube.api.plugin.state.model.organization.OrganizationData;
import io.terrakube.api.plugin.state.model.organization.OrganizationModel;
import io.terrakube.api.plugin.state.model.organization.capacity.OrgCapacityAttributes;
import io.terrakube.api.plugin.state.model.organization.capacity.OrgCapacityData;
import io.terrakube.api.plugin.state.model.organization.capacity.OrgCapacityModel;
import io.terrakube.api.plugin.state.model.outputs.OutputData;
import io.terrakube.api.plugin.state.model.outputs.StateOutput;
import io.terrakube.api.plugin.state.model.outputs.StateOutputs;
import io.terrakube.api.plugin.state.model.plan.PlanRunData;
import io.terrakube.api.plugin.state.model.plan.PlanRunModel;
import io.terrakube.api.plugin.state.model.project.ProjectData;
import io.terrakube.api.plugin.state.model.project.ProjectList;
import io.terrakube.api.plugin.state.model.project.ProjectModel;
import io.terrakube.api.plugin.state.model.runs.*;
import io.terrakube.api.plugin.state.model.runs.Relationships;
import io.terrakube.api.plugin.state.model.state.StateData;
import io.terrakube.api.plugin.state.model.state.StateModel;
import io.terrakube.api.plugin.state.model.terraform.TerraformState;
import io.terrakube.api.plugin.state.model.workspace.*;
import io.terrakube.api.plugin.state.model.workspace.WorkspaceModel;
import io.terrakube.api.plugin.state.model.workspace.state.consumers.LinksStateConsumer;
import io.terrakube.api.plugin.state.model.workspace.state.consumers.RemoteStateConsumer;
import io.terrakube.api.plugin.state.model.workspace.state.consumers.StateConsumerList;
import io.terrakube.api.plugin.state.model.workspace.tags.TagBindingList;
import io.terrakube.api.plugin.state.model.workspace.tags.TagBindingModel;
import io.terrakube.api.plugin.state.model.workspace.tags.TagDataList;
import io.terrakube.api.plugin.state.model.workspace.tags.TagModel;
import io.terrakube.api.plugin.state.model.workspace.vcs.VcsRepo;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.logs.StepLogService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.StepOutputStream;
import org.springframework.util.StreamUtils;
import java.util.stream.Collectors;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.*;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.job.address.Address;
import io.terrakube.api.rs.job.address.AddressType;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.hooks.workspace.ProjectWorkspaceDefaults;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.tag.Tag;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.validation.ResourceNameValidator;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.content.Content;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.history.archive.Archive;
import io.terrakube.api.rs.workspace.history.archive.ArchiveType;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import io.terrakube.api.rs.workspace.tag.WorkspaceTag;
import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.project.ProjectDefaultTagService;
import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.security.audit.JobApprovalService;
import io.terrakube.api.plugin.state.model.policy.PolicyCheckData;
import io.terrakube.api.plugin.state.model.policy.PolicyCheckList;
import io.terrakube.api.plugin.state.model.policy.PolicyCheckModel;
import io.terrakube.api.plugin.state.model.runs.PolicyChecksModel;
import io.terrakube.api.rs.policy.PolicyEvaluation;
import io.terrakube.api.rs.policy.PolicyEvaluationStatus;
import io.terrakube.api.rs.policy.PolicyOverride;
import io.terrakube.api.rs.policy.PolicySet;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.TextStringBuilder;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import java.net.URI;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import java.util.concurrent.TimeUnit;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.execution.CliRunVariables;
import io.terrakube.api.plugin.execution.JobRunRights;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.execution.JobVariablesAccess;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.plugin.execution.JobVariablesService;
import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import io.terrakube.api.plugin.execution.WorkspaceBranches;
import java.text.ParseException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Slf4j
@Service
public class RemoteTfeService {

    @Autowired
    private JobCreationWriter jobCreationWriter;

    // Whether runs queue per executor target (see getRunsQueue); legacy single queue when absent.
    private io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties reconciliationProperties;

    @Autowired(required = false)
    public void setReconciliationProperties(
            io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties reconciliationProperties) {
        this.reconciliationProperties = reconciliationProperties;
    }

    @Autowired
    private io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter workspaceProjectAssignmentWriter;

    private final ProjectRepository projectRepository;
    private AddressRepository addressRepository;
    private JobRepository jobRepository;
    private ContentRepository contentRepository;
    private OrganizationRepository organizationRepository;
    private WorkspaceRepository workspaceRepository;
    private HistoryRepository historyRepository;
    private TemplateRepository templateRepository;
    private ScheduleJobService scheduleJobService;
    private String apiBaseUrl;

    // Relative links are resolved by the CLI against the host it called: /api on a single-domain host.
    @Value("#{@publicUrls.apiPathPrefix()}")
    private String apiPathPrefix = "";

    // Terraform resolves state download URLs against its discovered API endpoint.
    @Value("${io.terrakube.tfe.relative-state-download-urls:false}")
    private boolean relativeStateDownloadUrls = false;

    // Name of a request header carrying the base URL of the client's local authenticating proxy
    // (set by the client's local authenticating proxy). Upload and log links must be absolute for go-tfe, so they use it.
    // Empty disables it.
    @Value("${io.terrakube.tfe.cli-base-url-header:}")
    private String cliBaseUrlHeader = "";

    // Uploads are spooled to disk (#3852), so cap their size to keep a client from filling it.
    @Value("${io.terrakube.configuration.max-size-bytes:1073741824}")
    private long maxConfigurationBytes = 1073741824L;
    private StorageTypeService storageTypeService;
    private StepRepository stepRepository;
    @SuppressWarnings("rawtypes")
    private RedisTemplate redisTemplate;
    private int executorCount;

    private TagRepository tagRepository;

    private WorkspaceTagRepository workspaceTagRepository;

    private TeamTokenService teamTokenService;

    private ArchiveRepository archiveRepository;

    private AccessRepository accessRepository;

    private EncryptionService encryptionService;

    private VariableRepository variableRepository;

    private GlobalVarRepository globalVarRepository;

    private RbacService rbacService;

    private static final String LATEST_TERRAFORM_VERSION = "latest";
    private static final int CLI_APPROVAL_STEP = 150;
    private static final String STATE_VERSION_OUTPUT_ID_PREFIX = "wsout-";
    // HCP Terraform limits for direct tag bindings; tag.name is varchar(128) and workspacetag.tag_value varchar(256)
    private static final int TAG_KEY_MAX_LENGTH = 128;
    private static final int TAG_VALUE_MAX_LENGTH = 256;
    private static final int MAX_TAGS_PER_WORKSPACE = 10;

    private static final Pattern EXACT_TERRAFORM_VERSION_PATTERN = Pattern.compile("^\\d+(\\.\\d+){0,2}(-[0-9A-Za-z.-]+)?$");
    private JobNotificationTrigger jobNotificationTrigger;
    private final ProjectDefaultTagService projectDefaultTagService;

    @Autowired
    private JobStatusChangeService jobStatusChangeService;

    private final JobOutcomeMetrics outcomes;

    @Autowired
    private JobApprovalService jobApprovalService;

    @Autowired(required = false)
    private PolicyEvaluationRepository policyEvaluationRepository;

    @Autowired
    private PolicyApprovalGuard policyApprovalGuard;

    @Autowired(required = false)
    private PolicyOverrideRepository policyOverrideRepository;

    @Autowired
    private JobVariablesService jobVariablesService;

    @Autowired
    private JobVariablesAccess jobVariablesAccess;

    @Autowired
    private MembershipService membershipService;

    @Autowired
    private ExecutorServiceScope executorServiceScope;

    @Autowired
    private JobRunRights jobRunRights;

    @Autowired
    private TclService tclService;

    private final WorkspaceBranchPolicy workspaceBranchPolicy;

    // Checks access to a configuration archive in a short transaction, so the storage read holds no connection.
    @Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @Autowired(required = false)
    private PolicySetRepository policySetRepository;

    @Autowired(required = false)
    private ConfigurationUploadTicketService uploadTicketService;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private StepLogService stepLogService;

    public void setStepLogService(StepLogService stepLogService) {
        this.stepLogService = stepLogService;
    }

    @Value("${io.terrakube.tfe.log-read-url-expiry-minutes:60}")
    private int logReadUrlExpiryMinutes = 60;

    public void setLogReadUrlExpiryMinutes(int logReadUrlExpiryMinutes) {
        this.logReadUrlExpiryMinutes = logReadUrlExpiryMinutes;
    }

    public void setUploadTicketService(ConfigurationUploadTicketService uploadTicketService) {
        this.uploadTicketService = uploadTicketService;
    }

    public void setPolicyEvaluationRepository(PolicyEvaluationRepository policyEvaluationRepository) {
        this.policyEvaluationRepository = policyEvaluationRepository;
    }

    public void setPolicyApprovalGuard(PolicyApprovalGuard policyApprovalGuard) {
        this.policyApprovalGuard = policyApprovalGuard;
    }

    public void setPolicyOverrideRepository(PolicyOverrideRepository policyOverrideRepository) {
        this.policyOverrideRepository = policyOverrideRepository;
    }

    public void setPolicySetRepository(PolicySetRepository policySetRepository) {
        this.policySetRepository = policySetRepository;
    }

    public RemoteTfeService(JobRepository jobRepository,
                            ContentRepository contentRepository,
                            OrganizationRepository organizationRepository,
                            WorkspaceRepository workspaceRepository,
                            HistoryRepository historyRepository,
                            TemplateRepository templateRepository,
                            ScheduleJobService scheduleJobService,
                            @Value("#{@publicUrls.apiBaseUrl()}") String apiBaseUrl,
                            StorageTypeService storageTypeService,
                            StepRepository stepRepository,
                            @SuppressWarnings("rawtypes") RedisTemplate redisTemplate,
                            @Value("${io.terrakube.executor.replicas}") int executorCount,
                            TagRepository tagRepository,
                            WorkspaceTagRepository workspaceTagRepository,
                            TeamTokenService teamTokenService,
                            ArchiveRepository archiveRepository,
                            AccessRepository accessRepository,
                            EncryptionService encryptionService, AddressRepository addressRepository, ProjectRepository projectRepository, VariableRepository variableRepository, GlobalVarRepository globalVarRepository, RbacService rbacService, JobNotificationTrigger jobNotificationTrigger, ProjectDefaultTagService projectDefaultTagService, ObjectMapper objectMapper,
                            WorkspaceBranchPolicy workspaceBranchPolicy, JobOutcomeMetrics outcomes) {
        this.workspaceBranchPolicy = workspaceBranchPolicy;
        this.outcomes = outcomes;
        this.jobRepository = jobRepository;
        this.contentRepository = contentRepository;
        this.organizationRepository = organizationRepository;
        this.workspaceRepository = workspaceRepository;
        this.historyRepository = historyRepository;
        this.templateRepository = templateRepository;
        this.scheduleJobService = scheduleJobService;
        this.apiBaseUrl = apiBaseUrl;
        this.storageTypeService = storageTypeService;
        this.stepRepository = stepRepository;
        this.redisTemplate = redisTemplate;
        this.executorCount = executorCount;
        this.tagRepository = tagRepository;
        this.workspaceTagRepository = workspaceTagRepository;
        this.teamTokenService = teamTokenService;
        this.archiveRepository = archiveRepository;
        this.accessRepository = accessRepository;
        this.encryptionService = encryptionService;
        this.addressRepository = addressRepository;
        this.projectRepository = projectRepository;
        this.variableRepository = variableRepository;
        this.globalVarRepository = globalVarRepository;
        this.rbacService = rbacService;
        this.jobNotificationTrigger = jobNotificationTrigger;
        this.projectDefaultTagService = projectDefaultTagService;
        this.objectMapper = objectMapper;
    }

    private String cliApiBaseUrl() {
        if (cliBaseUrlHeader == null || cliBaseUrlHeader.isBlank()) {
            return apiBaseUrl;
        }
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return apiBaseUrl;
        }
        String value = servletAttributes.getRequest().getHeader(cliBaseUrlHeader);
        return loopbackBaseUrl(value).orElse(apiBaseUrl);
    }

    // Only a loopback http(s) base is accepted, so a forged header can't send tickets or log capabilities elsewhere.
    static Optional<String> loopbackBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String host = uri.getHost();
        boolean httpScheme = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equals(host) || "[::1]".equals(host) || "::1".equals(host);
        if (!httpScheme || !loopback || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return Optional.empty();
        }
        String base = value.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return Optional.of(base);
    }

    // The executor daemon is not an identity of its own here. Its token names one job and reaches the
    // workspace and the organization of that job; it never queues, approves or manages anything through
    // the Terraform CLI API.
    private boolean isExecutorServiceFor(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (currentUser == null || workspace == null || executorServiceScope == null) return false;
        return executorServiceScope.coversWorkspace(currentUser.getTokenAttributes(), workspace);
    }

    private boolean isExecutorServiceForOrg(Organization organization, JwtAuthenticationToken currentUser) {
        if (currentUser == null || organization == null || executorServiceScope == null) return false;
        return executorServiceScope.coversOrganization(currentUser.getTokenAttributes(), organization.getId());
    }

    private boolean isWorkspaceExecutorFor(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (currentUser == null || workspace == null || workspace.getId() == null) return false;
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.WORKSPACE_EXECUTOR) {
            return false;
        }
        Object tokenWsId = currentUser.getTokenAttributes().get("workspaceId");
        return tokenWsId != null && tokenWsId.toString().equalsIgnoreCase(workspace.getId().toString());
    }

    private boolean isWorkspaceExecutorForOrg(Organization organization, JwtAuthenticationToken currentUser) {
        if (currentUser == null || organization == null || organization.getId() == null) return false;
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.WORKSPACE_EXECUTOR) {
            return false;
        }
        Object tokenOrgId = currentUser.getTokenAttributes().get("organizationId");
        return tokenOrgId != null && tokenOrgId.toString().equalsIgnoreCase(organization.getId().toString());
    }

    private boolean validateUserIsMemberOrg(Organization organization, JwtAuthenticationToken currentUser) {
        if (organization == null || currentUser == null) {
            return false;
        }
        if (isExecutorServiceForOrg(organization, currentUser) || isWorkspaceExecutorForOrg(organization, currentUser)) {
            return true;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userIsMemberOrg = new AtomicBoolean(false);
        if (organization.getTeam() != null) {
            organization.getTeam().forEach(orgTeam -> {
                userGroups.forEach(userTeam -> {
                    if (orgTeam.getName().equals(userTeam)) {
                        userIsMemberOrg.set(true);
                    }
                });
            });
        }
        return userIsMemberOrg.get();
    }

    private boolean validateUserLimitedWorkspaceAccess(Organization organization, JwtAuthenticationToken currentUser) {
        if (organization == null || currentUser == null) {
            return false;
        }
        List<String> groups = teamTokenService.getCurrentGroups(currentUser);
        Optional<List<Access>> accessList = accessRepository.findAllByWorkspaceOrganizationIdAndNameIn(organization.getId(), groups);
        if (accessList.isPresent()) {
            log.debug("Groups Size: {},  Group Access {}", groups.size(), accessList.get().isEmpty());
            return !accessList.get().isEmpty();
        } else return false;

    }

    private boolean validateUserManageWorkspace(Organization organization, JwtAuthenticationToken currentUser) {
        if (organization == null || currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userWithManageWorkspace = new AtomicBoolean(false);
        organization.getTeam().forEach(orgTeam -> {
            userGroups.forEach(userTeam -> {
                if (orgTeam.getName().equals(userTeam) && rbacService.canManageWorkspace(orgTeam)) {
                    userWithManageWorkspace.set(true);
                }
            });
        });
        return userWithManageWorkspace.get();
    }

    private boolean validateLimitedManageWorkspace(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        List<Access> teamsWithLimitedAccess = workspace.getAccess();
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userWithManageWorkspace = new AtomicBoolean(false);
        if (teamsWithLimitedAccess != null && !teamsWithLimitedAccess.isEmpty())
            teamsWithLimitedAccess.forEach(access -> {
                if (rbacService.canManageWorkspace(access) && userGroups.contains(access.getName())) {
                    userWithManageWorkspace.set(true);
                }
            });
        return userWithManageWorkspace.get();
    }

    private boolean validateUserManageJob(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userWithManageWorkspace = new AtomicBoolean(false);
        workspace.getOrganization().getTeam().forEach(orgTeam -> {
            userGroups.forEach(userTeam -> {
                if (orgTeam.getName().equals(userTeam) && rbacService.canManageJob(orgTeam)) {
                    userWithManageWorkspace.set(true);
                }
            });
        });

        if (workspace.getAccess() != null && !workspace.getAccess().isEmpty())
            workspace.getAccess().forEach(access -> {
                if (rbacService.canManageJob(access) && userGroups.contains(access.getName())) {
                    userWithManageWorkspace.set(true);
                }
            });

        return userWithManageWorkspace.get();
    }

    /**
     * Validates that the current user has state management permission for the workspace.
     *
     * <p>No internal token has it. A run keeps its state through the storage backend of the executor or the
     * HTTP backend (/tfstate/v1), where a plan step is refused the write, and it reads the state of a
     * workspace through {@link #authorizeStateRead}. Here a runner token, which the code of a plan holds,
     * could otherwise upload a state version for its workspace past that guard and past the approval.
     */
    private boolean validateUserManageState(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userCanManageState = new AtomicBoolean(false);

        // Check org-level team permissions
        workspace.getOrganization().getTeam().forEach(orgTeam -> {
            userGroups.forEach(userTeam -> {
                if (orgTeam.getName().equals(userTeam) && rbacService.canManageState(orgTeam)) {
                    userCanManageState.set(true);
                }
            });
        });

        // Check workspace-level access permissions
        if (workspace.getAccess() != null && !workspace.getAccess().isEmpty())
            workspace.getAccess().forEach(access -> {
                if (rbacService.canManageState(access) && userGroups.contains(access.getName())) {
                    userCanManageState.set(true);
                }
            });

        return userCanManageState.get() || hasProjectAccess(workspace, currentUser, rbacService::canManageState);
    }

    /**
     * The third place a right can come from, next to the organization team and the workspace access: the access
     * list of the project the workspace belongs to. Elide checks it for the same rights ("team project limited ..."),
     * so the Terraform CLI has to as well, or a right granted through the project would work in the UI and not here.
     */
    private boolean hasProjectAccess(Workspace workspace, JwtAuthenticationToken currentUser,
                                     java.util.function.Function<ProjectAccess, Boolean> allows) {
        Project project = workspace.getProject();
        if (project == null || project.getProjectAccess() == null || project.getProjectAccess().isEmpty()) {
            return false;
        }
        return membershipService.checkProjectMembership(new User(currentUser), project.getProjectAccess(), allows);
    }

    public boolean validateUserViewWorkspace(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        if (isExecutorServiceFor(workspace, currentUser) || isWorkspaceExecutorFor(workspace, currentUser)) {
            return true;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        // As in WorkspaceReadFilter: an organization team sees the workspaces outside projects, and one in a project
        // only when it may manage workspaces. Project and workspace grants below cover everyone else.
        Organization organization = workspace.getOrganization();
        if (organization != null && organization.getTeam() != null
                && organization.getTeam().stream().anyMatch(team -> userGroups.contains(team.getName())
                        && (workspace.getProject() == null || rbacService.canManageWorkspace(team)))) {
            return true;
        }
        if (workspace.getAccess() != null && !workspace.getAccess().isEmpty()) {
            for (Access access : workspace.getAccess()) {
                if (userGroups.contains(access.getName())) {
                    return true;
                }
            }
        }
        return hasProjectAccess(workspace, currentUser, access -> true);
    }

    /**
     * Validates that the current user has permission to plan (queue) jobs
     * in the workspace.
     */
    private boolean validateUserPlanJob(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userCanPlan = new AtomicBoolean(false);

        // Check org-level team permissions
        workspace.getOrganization().getTeam().forEach(orgTeam -> {
            userGroups.forEach(userTeam -> {
                if (orgTeam.getName().equals(userTeam) && rbacService.canPlanJob(orgTeam)) {
                    userCanPlan.set(true);
                }
            });
        });

        // Check workspace-level access permissions
        if (workspace.getAccess() != null && !workspace.getAccess().isEmpty())
            workspace.getAccess().forEach(access -> {
                if (rbacService.canPlanJob(access) && userGroups.contains(access.getName())) {
                    userCanPlan.set(true);
                }
            });

        return userCanPlan.get() || hasProjectAccess(workspace, currentUser, rbacService::canPlanJob);
    }

    /**
     * Validates that the current user has permission to approve/apply jobs
     * in the workspace. In RBAC V2, this is distinct from plan-only permission.
     */
    private boolean validateUserApproveJob(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (workspace == null || currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);
        AtomicBoolean userCanApprove = new AtomicBoolean(false);

        // Check org-level team permissions
        workspace.getOrganization().getTeam().forEach(orgTeam -> {
            userGroups.forEach(userTeam -> {
                if (orgTeam.getName().equals(userTeam) && rbacService.canApproveJob(orgTeam)) {
                    userCanApprove.set(true);
                }
            });
        });

        // Check workspace-level access permissions
        if (workspace.getAccess() != null && !workspace.getAccess().isEmpty())
            workspace.getAccess().forEach(access -> {
                if (rbacService.canApproveJob(access) && userGroups.contains(access.getName())) {
                    userCanApprove.set(true);
                }
            });

        return userCanApprove.get() || hasProjectAccess(workspace, currentUser, rbacService::canApproveJob);
    }

    private static boolean isRemoteStateReader(JwtAuthenticationToken user) {
        return user != null && "remote-state-read".equals(user.getTokenAttributes().get("executorPurpose"));
    }

    private static boolean matchesReaderOrganization(Organization organization, JwtAuthenticationToken user) {
        return organization != null && organization.getId() != null
                && InternalTokenClassifier.classify(user.getTokenAttributes()) == InternalTokenType.WORKSPACE_EXECUTOR
                && organization.getId().toString().equals(user.getTokenAttributes().get("organizationId"));
    }

    EntitlementData getOrgEntitlementSet(String organizationName, JwtAuthenticationToken currentUser) {
        Organization organization = organizationRepository.getOrganizationByName(organizationName);

        if (organization != null && (isRemoteStateReader(currentUser)
                ? matchesReaderOrganization(organization, currentUser)
                : validateUserIsMemberOrg(organization, currentUser) || validateUserLimitedWorkspaceAccess(organization, currentUser))) {
            EntitlementModel entitlementModel = new EntitlementModel();
            entitlementModel.setId("org-" + organizationName);
            Map<String, Object> entitlementAttributes = new HashMap<>();
            entitlementAttributes.put("operations", true);
            entitlementAttributes.put("private-module-registry", true);
            entitlementAttributes.put("sentinel", false);
            entitlementAttributes.put("run-tasks", false);
            entitlementAttributes.put("state-storage", true);
            entitlementAttributes.put("teams", false);
            entitlementAttributes.put("vcs-integrations", true);
            entitlementAttributes.put("usage-reporting", false);
            entitlementAttributes.put("user-limit", 5);
            entitlementAttributes.put("self-serve-billing", true);
            entitlementAttributes.put("audit-logging", false);
            entitlementAttributes.put("agents", false);
            entitlementAttributes.put("sso", false);
            entitlementModel.setAttributes(entitlementAttributes);
            entitlementModel.setType("entitlement-sets");
            EntitlementData entitlementData = new EntitlementData();
            entitlementData.setData(entitlementModel);

            log.info(entitlementData.toString());
            return entitlementData;
        } else {
            return null;
        }

    }

    OrgCapacityData getOrgCapacity(String organizationName, JwtAuthenticationToken currentUser) {
        Organization organization = organizationRepository.getOrganizationByName(organizationName);

        if (organization != null && (validateUserIsMemberOrg(organization, currentUser) || validateUserLimitedWorkspaceAccess(organization, currentUser))) {
            OrgCapacityData orgCapacityData = new OrgCapacityData();
            orgCapacityData.setData(new OrgCapacityModel());
            orgCapacityData.getData().setAttributes(new OrgCapacityAttributes());
            orgCapacityData.getData().getAttributes().setPending(0);

            orgCapacityData.getData().setType("organization-capacity");
            orgCapacityData.getData().getAttributes().setRunning(executorCount);
            log.info("orgCapacityData: {}", orgCapacityData);
            return orgCapacityData;
        } else {
            return null;
        }

    }

    OrganizationData getOrgInformation(String organizationName, JwtAuthenticationToken currentUser) {
        Organization organization = organizationRepository.getOrganizationByName(organizationName);
        if (organization != null && validateUserIsMemberOrg(organization, currentUser)) {
            OrganizationModel organizationModel = new OrganizationModel();
            organizationModel.setId(organizationName);
            organizationModel.setType("organizations");

            boolean isManageWorkspace = validateUserManageWorkspace(organization, currentUser);

            Map<String, Object> permissionMap = new HashMap<>();
            permissionMap.put("can-update", isManageWorkspace);
            permissionMap.put("can-destroy", isManageWorkspace);
            permissionMap.put("can-access-via-teams", false);
            permissionMap.put("can-create-module", false);
            permissionMap.put("can-create-team", false);
            permissionMap.put("can-create-workspace", isManageWorkspace);
            permissionMap.put("can-manage-users", false);
            permissionMap.put("can-manage-subscription", false);
            permissionMap.put("can-manage-sso", false);
            permissionMap.put("can-update-oauth", false);
            permissionMap.put("can-update-sentinel", false);
            permissionMap.put("can-update-ssh-keys", false);
            permissionMap.put("can-update-api-token", false);
            permissionMap.put("can-traverse", false);
            permissionMap.put("can-start-trial", false);
            permissionMap.put("can-update-agent-pools", false);
            permissionMap.put("can-manage-tags", isManageWorkspace);
            permissionMap.put("can-manage-public-modules", false);
            permissionMap.put("can-manage-public-providers", false);
            permissionMap.put("can-manage-run-tasks", isManageWorkspace);
            permissionMap.put("can-read-run-tasks", isManageWorkspace);
            permissionMap.put("can-create-provider", false);

            Map<String, Object> attributes = new HashMap<>();
            attributes.put("permissions", permissionMap);
            attributes.put("name", organizationName);
            organizationModel.setAttributes(attributes);

            OrganizationData organizationData = new OrganizationData();
            organizationData.setData(organizationModel);
            return organizationData;
        } else {
            return null;
        }
    }

    WorkspaceData getWorkspace(String organizationName, String workspaceName, Map<String, Object> otherAttributes,
                               JwtAuthenticationToken currentUser) {
        Workspace workspace = workspaceRepository.getByOrganizationNameAndName(organizationName, workspaceName);
        if (workspace != null && isRemoteStateReader(currentUser)) {
            authorizeStateRead(workspace, currentUser);
            // Omit VCS, sharing and run metadata from remote state lookups.
            WorkspaceModel model = new WorkspaceModel();
            model.setId(workspace.getId().toString());
            model.setType("workspaces");
            model.setAttributes(Map.of("name", workspace.getName(),
                    "terraform-version", toExposedTerraformVersion(workspace.getTerraformVersion()),
                    "permissions", Map.of("can-read-state-versions", true)));
            WorkspaceData data = new WorkspaceData();
            data.setData(model);
            return data;
        }
        return getWorkspace(workspace, otherAttributes, currentUser);
    }

    // The Terraform/OpenTofu CLI remote backend parses this attribute as a strict version for any state operation
    // and errors on constraints like ">= 1.12.5"; "latest" is the only non-exact value it tolerates.
    private String toExposedTerraformVersion(String terraformVersion) {
        if (terraformVersion == null || terraformVersion.isBlank() || LATEST_TERRAFORM_VERSION.equalsIgnoreCase(terraformVersion)) {
            return terraformVersion;
        }
        String trimmed = terraformVersion.trim();
        return EXACT_TERRAFORM_VERSION_PATTERN.matcher(trimmed).matches() ? trimmed : LATEST_TERRAFORM_VERSION;
    }

    WorkspaceData getWorkspace(Workspace workspace, Map<String, Object> otherAttributes,
                               JwtAuthenticationToken currentUser) {
        if (workspace == null) {
            return null;
        }
        // Queried rather than read from the entity so tags added earlier in the same request are included
        List<WorkspaceTag> workspaceTags = workspaceTagRepository.findByWorkspace(workspace);
        return getWorkspace(workspace, otherAttributes, currentUser, workspaceTags, loadTagNames(workspaceTags));
    }

    /**
     * @param tagNames tag id to tag name; callers rendering many workspaces load the organization tags once
     */
    WorkspaceData getWorkspace(Workspace workspace, Map<String, Object> otherAttributes,
                               JwtAuthenticationToken currentUser, List<WorkspaceTag> workspaceTags,
                               Map<String, String> tagNames) {
        if (workspace != null) {
            log.info("Found Workspace Id: {} Terraform: {} Global Remote State: {}", workspace.getId().toString(),
                    workspace.getTerraformVersion(), workspace.isGlobalRemoteState());
            WorkspaceData workspaceData = new WorkspaceData();

            WorkspaceModel workspaceModel = new WorkspaceModel();
            workspaceModel.setId(workspace.getId().toString());
            workspaceModel.setType("workspaces");
            Map<String, Object> attributes = new HashMap<>();
            attributes.put("name", workspace.getName());
            attributes.put("terraform-version", toExposedTerraformVersion(workspace.getTerraformVersion()));
            attributes.put("locked", workspace.isLocked());
            attributes.put("auto-apply", false);
            attributes.put("execution-mode", io.terrakube.api.plugin.execution.ExecutionSettings.mode(workspace));

            attributes.put("global-remote-state", workspace.isGlobalRemoteState());
            attributes.put("project-remote-state", workspace.isProjectRemoteState());
            // The CLI checks every configured tag key against this list, key/value tags included
            attributes.put("tag-names", workspaceTagNames(workspaceTags, tagNames));

            if (workspace.getFolder() != null
                    && !workspace.getFolder().trim().isEmpty()
                    && !workspace.getFolder().split(",")[0].equals("/")) {
                attributes.put("working-directory", workspace.getFolder().split(",")[0]);
            }

            boolean isManageWorkspace = validateUserManageWorkspace(workspace.getOrganization(), currentUser) || validateLimitedManageWorkspace(workspace, currentUser);
            boolean isManageJob = validateUserManageJob(workspace, currentUser);
            boolean isApproveJob = validateUserApproveJob(workspace, currentUser);

            Map<String, Boolean> defaultAttributes = new HashMap<>();
            defaultAttributes.put("can-create-state-versions", isManageWorkspace);
            defaultAttributes.put("can-destroy", isManageWorkspace);
            defaultAttributes.put("can-force-unlock", isManageWorkspace);
            defaultAttributes.put("can-lock", isManageJob);
            defaultAttributes.put("can-manage-run-tasks", isManageWorkspace);
            defaultAttributes.put("can-manage-tags", isManageWorkspace);
            defaultAttributes.put("can-queue-apply", isApproveJob);
            // Same rule as createRun: the right to plan and the destroy right (see JobRunRights), from the organization
            // team, the workspace access or the project access. It does not need the right to manage the workspace.
            defaultAttributes.put("can-queue-destroy", validateUserPlanJob(workspace, currentUser)
                    && jobRunRights.canDestroy(new User(currentUser), workspace));
            defaultAttributes.put("can-queue-run", isManageJob);
            defaultAttributes.put("can-read-settings", true);
            defaultAttributes.put("can-read-state-versions", isManageWorkspace);
            defaultAttributes.put("can-read-variable", true);
            defaultAttributes.put("can-unlock", isManageJob);
            defaultAttributes.put("can-update", isManageWorkspace);
            defaultAttributes.put("can-update-variable", isManageWorkspace);
            defaultAttributes.put("can-read-assessment-result", isManageWorkspace);
            defaultAttributes.put("can-force-delete", isManageWorkspace);
            // defaultAttributes.put("structured-run-output-enabled", true);

            attributes.put("permissions", defaultAttributes);

            if (workspace.getVcs() != null && !workspace.isAllowRemoteApply()) {
                VcsRepo vcsRepo = new VcsRepo();
                vcsRepo.setBranch(workspace.getBranch());
                vcsRepo.setRepositoryHttpUrl(workspace.getSource());
                attributes.put("vcs-repo", vcsRepo);
            }

            otherAttributes.forEach((key, value) -> attributes.putIfAbsent(key, value));

            workspaceModel.setAttributes(attributes);
            workspaceData.setData(workspaceModel);

            Optional<Job> currentJob = jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(workspace,
                    Arrays.asList(JobStatus.pending, JobStatus.running, JobStatus.queue, JobStatus.waitingApproval));
            if (currentJob.isPresent()) {
                log.info("Adding current job id: {}", currentJob.get().getId());
                workspaceModel.setRelationships(new io.terrakube.api.plugin.state.model.workspace.Relationships());
                CurrentRunRelationship currentRunRelationship = new CurrentRunRelationship();
                currentRunRelationship.setData(new Resource());
                currentRunRelationship.getData().setId(String.valueOf(currentJob.get().getId()));
                currentRunRelationship.getData().setType("runs");
                workspaceModel.getRelationships().setCurrentRun(currentRunRelationship);
            }

            if (workspace.getProject() != null) {
                Project project = workspace.getProject();
                log.info("Adding project information: {}", project.getId());
                if (workspaceModel.getRelationships() == null) {
                    workspaceModel.setRelationships(new io.terrakube.api.plugin.state.model.workspace.Relationships());
                }
                workspaceModel.getRelationships().setProject(new ProjectRelationship());
                workspaceModel.getRelationships().getProject().setData(new Resource());
                workspaceModel.getRelationships().getProject().getData().setId(project.getId().toString());
                workspaceModel.getRelationships().getProject().getData().setType("projects");
            }

            if (!workspace.isGlobalRemoteState()) {
                log.info("Adding workspace remote state consumer relationship information");
                if (workspaceModel.getRelationships() == null) {
                    workspaceModel.setRelationships(new io.terrakube.api.plugin.state.model.workspace.Relationships());
                }
                workspaceModel.getRelationships().setRemoteStateConsumer(new RemoteStateConsumer());
                workspaceModel.getRelationships().getRemoteStateConsumer().setLinks(new LinksStateConsumer());
                workspaceModel.getRelationships().getRemoteStateConsumer().getLinks().setRelated(
                        apiPathPrefix + String.format("/remote/tfe/v2/workspaces/%s/relationships/remote-state-consumers", workspace.getId()));
                log.info("Workspace remote state consumer relationship URL: {}", workspaceModel.getRelationships().getRemoteStateConsumer().getLinks().getRelated());
            }

            return workspaceData;
        } else {
            return null;
        }

    }

    StateConsumerList getWorkspaceStateConsumers(String workspaceId, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException("Unauthenticated access denied");
        }
        log.info("Getting workspace state consumers for workspace ID: {}", workspaceId);
        Optional<Workspace> workspaceFound = Optional
                .ofNullable(findWorkspace(workspaceId));

        StateConsumerList stateConsumerList = new StateConsumerList();
        stateConsumerList.setData(new ArrayList<>());

        workspaceFound.ifPresent(workspaceData -> {
            if (!validateUserViewWorkspace(workspaceData, currentUser)) {
                throw new org.springframework.security.access.AccessDeniedException(
                        "User does not have permission to view workspace " + workspaceData.getName());
            }
            log.info("Workspace found {}, globalRemoteState: {}, generating workspace list", workspaceData.getName(), workspaceData.isGlobalRemoteState());
            if (workspaceData.isGlobalRemoteState()) {
                log.info("Generating workspace list from organization (globalRemoteState is true)");
                workspaceData.getOrganization().getWorkspace().forEach(workspace -> {
                    if (!workspace.getId().toString().equals(workspaceId)) {
                        log.info("Adding workspace {} as state consumers", workspace.getName());
                        stateConsumerList.getData().add(getWorkspace(workspace.getOrganization().getName(),
                                workspace.getName(), new HashMap<>(), currentUser).getData());
                    }
                });
            } else {
                Set<UUID> addedConsumerIds = new HashSet<>();
                if (workspaceData.isProjectRemoteState() && workspaceData.getProject() != null
                        && workspaceData.getProject().getId() != null) {
                    log.info("Generating workspace list from project state sharing");
                    List<Workspace> projectWorkspaces =
                            workspaceRepository.findAllByProject_Id(workspaceData.getProject().getId());
                    for (Workspace projectWorkspace : projectWorkspaces) {
                        if (!projectWorkspace.getId().toString().equals(workspaceId)
                                && addedConsumerIds.add(projectWorkspace.getId())) {
                            log.info("Adding project workspace {} as state consumer", projectWorkspace.getName());
                            stateConsumerList.getData().add(getWorkspace(projectWorkspace.getOrganization().getName(),
                                    projectWorkspace.getName(), new HashMap<>(), currentUser).getData());
                        }
                    }
                }
                log.info("Generating workspace list from sharedIds (globalRemoteState is false)");
                if (workspaceData.getSharedIds() != null && !workspaceData.getSharedIds().isEmpty()) {
                    String[] sharedIds = workspaceData.getSharedIds().split(",");
                    for (String sharedId : sharedIds) {
                        if (!sharedId.trim().isEmpty()) {
                            try {
                                Workspace sharedWorkspace = workspaceRepository.getReferenceById(UUID.fromString(sharedId.trim()));
                                if (addedConsumerIds.add(sharedWorkspace.getId())) {
                                    log.info("Adding shared workspace {} as state consumers", sharedWorkspace.getName());
                                    stateConsumerList.getData().add(getWorkspace(sharedWorkspace.getOrganization().getName(),
                                            sharedWorkspace.getName(), new HashMap<>(), currentUser).getData());
                                }
                            } catch (Exception e) {
                                log.error("Error adding shared workspace ID {}: {}", sharedId, e.getMessage());
                            }
                        }
                    }
                }
            }
        });
        return stateConsumerList;
    }

    WorkspaceList listWorkspace(String organizationName, WorkspaceListQuery query, JwtAuthenticationToken currentUser) {
        WorkspaceList workspaceList = new WorkspaceList();
        workspaceList.setData(new ArrayList<>());

        if (!query.hasAnyCondition()) {
            log.info("No workspace filter received for organization {}, returning an empty list", organizationName);
            workspaceList.setMeta(paginationMeta(query, 0));
            return workspaceList;
        }

        List<Workspace> candidates;
        if (query.searchName() != null) {
            log.info("Searching workspaces with name prefix: {}", query.searchName());
            candidates = workspaceRepository
                    .findWorkspacesByOrganizationNameAndNameStartingWith(organizationName, query.searchName())
                    .orElse(List.of());
        } else {
            Organization organization = organizationRepository.getOrganizationByName(organizationName);
            candidates = organization == null || organization.getWorkspace() == null
                    ? List.of() : organization.getWorkspace();
        }

        Map<String, String> organizationTagNames = loadOrganizationTagNames(organizationName);
        Set<UUID> seen = new HashSet<>();
        List<Workspace> matches = candidates.stream()
                .filter(workspace -> matchesProject(workspace, query.projectId()))
                .filter(workspace -> matchesTags(workspace, query, organizationTagNames))
                .filter(workspace -> seen.add(workspace.getId()))
                .sorted(Comparator.comparing(Workspace::getName))
                .toList();
        log.info("Workspaces matching tags {} tag bindings {} project {}: {}", query.searchTags(), query.tagged(),
                query.projectId(), matches.size());

        // Only the requested page is rendered; the CLI follows next-page until current-page reaches total-pages
        matches.stream()
                .skip(query.offset())
                .limit(query.pageSize())
                .forEach(workspace -> workspaceList.getData().add(
                        getWorkspace(workspace, new HashMap<>(), currentUser, workspaceTags(workspace),
                                organizationTagNames).getData()));
        workspaceList.setMeta(paginationMeta(query, matches.size()));
        return workspaceList;
    }

    private static Map<String, Object> paginationMeta(WorkspaceListQuery query, int totalCount) {
        int pageNumber = query.pageNumber();
        // An empty result still has one (empty) page, as in HCP Terraform
        int totalPages = Math.max(1, (totalCount + query.pageSize() - 1) / query.pageSize());
        Map<String, Object> pagination = new LinkedHashMap<>();
        pagination.put("current-page", pageNumber);
        pagination.put("page-size", query.pageSize());
        pagination.put("prev-page", pageNumber > 1 ? pageNumber - 1 : null);
        pagination.put("next-page", pageNumber < totalPages ? pageNumber + 1 : null);
        pagination.put("total-pages", totalPages);
        pagination.put("total-count", totalCount);
        Map<String, Object> meta = new HashMap<>();
        meta.put("pagination", pagination);
        return meta;
    }

    private static boolean matchesProject(Workspace workspace, String projectId) {
        return projectId == null
                || (workspace.getProject() != null && projectId.equals(workspace.getProject().getId().toString()));
    }

    private boolean matchesTags(Workspace workspace, WorkspaceListQuery query,
                                Map<String, String> organizationTagNames) {
        if (query.searchTags().isEmpty() && query.tagged().isEmpty()) {
            return true;
        }
        Map<String, String> valueByKey = new HashMap<>();
        for (WorkspaceTag workspaceTag : workspaceTags(workspace)) {
            String key = organizationTagNames.get(workspaceTag.getTagId());
            if (key != null) {
                valueByKey.put(key, bindingValue(workspaceTag));
            }
        }
        for (String key : query.searchTags()) {
            if (!valueByKey.containsKey(key)) {
                return false;
            }
        }
        for (WorkspaceListQuery.TagFilter tagFilter : query.tagged()) {
            if (!valueByKey.containsKey(tagFilter.key())) {
                return false;
            }
            if (tagFilter.hasValue() && !tagFilter.value().equals(valueByKey.get(tagFilter.key()))) {
                return false;
            }
        }
        return true;
    }

    Map<String, String> loadOrganizationTagNames(String organizationName) {
        Map<String, String> organizationTagNames = new HashMap<>();
        for (Tag tag : tagRepository.findByOrganizationName(organizationName)) {
            if (tag.getId() != null) {
                organizationTagNames.put(tag.getId().toString(), tag.getName());
            }
        }
        return organizationTagNames;
    }

    // Resolves only the tags bound to one workspace, instead of every tag of its organization
    private Map<String, String> loadTagNames(List<WorkspaceTag> workspaceTags) {
        List<UUID> tagIds = workspaceTags.stream()
                .map(WorkspaceTag::getTagId)
                .filter(Objects::nonNull)
                .distinct()
                .map(UUID::fromString)
                .toList();
        Map<String, String> tagNames = new HashMap<>();
        if (!tagIds.isEmpty()) {
            for (Tag tag : tagRepository.findAllById(tagIds)) {
                tagNames.put(tag.getId().toString(), tag.getName());
            }
        }
        return tagNames;
    }

    private static List<WorkspaceTag> workspaceTags(Workspace workspace) {
        return workspace.getWorkspaceTag() == null ? List.of() : workspace.getWorkspaceTag();
    }

    private static List<String> workspaceTagNames(List<WorkspaceTag> workspaceTags, Map<String, String> tagNames) {
        return workspaceTags.stream()
                .map(workspaceTag -> tagNames.get(workspaceTag.getTagId()))
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
    }

    // Key-only tags are stored as NULL and exposed with an empty value, as HCP Terraform does
    private static String bindingValue(WorkspaceTag workspaceTag) {
        return workspaceTag.getValue() == null ? "" : workspaceTag.getValue();
    }

    TagBindingList listTagBindings(String workspaceId, JwtAuthenticationToken currentUser) {
        Optional<Workspace> workspace = workspaceRepository.findById(UUID.fromString(workspaceId));
        if (workspace.isEmpty()) {
            return null;
        }
        // The tags of a workspace are for those who may see that workspace. A member of the organization
        // sees all of them; an internal token sees the workspace of its job and not the others of the
        // organization. Answer 403, never 404: the CLI reads a 404 here as "server has no key/value tag support"
        if (!validateUserViewWorkspace(workspace.get(), currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to read tags for this workspace");
        }
        return toTagBindingList(workspaceTagRepository.findByWorkspace(workspace.get()));
    }

    /**
     * Adds or updates the given bindings key by key. Bindings missing from the request are kept, as in
     * HCP Terraform: the CLI only sends the tags of its own configuration.
     */
    TagBindingList updateTagBindings(String workspaceId, TagBindingList tagBindingList,
                                     JwtAuthenticationToken currentUser) {
        Optional<Workspace> workspace = workspaceRepository.findById(UUID.fromString(workspaceId));
        if (workspace.isEmpty()) {
            return null;
        }
        if (!validateUserManageWorkspace(workspace.get().getOrganization(), currentUser)
                && !validateLimitedManageWorkspace(workspace.get(), currentUser)) {
            log.warn("User does not have permission to update tags for workspace {}", workspace.get().getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to manage tags for this workspace");
        }

        upsertTagBindings(workspace.get(), tagBindingList);
        return toTagBindingList(workspaceTagRepository.findByWorkspace(workspace.get()));
    }

    private void upsertTagBindings(Workspace workspace, TagBindingList tagBindingList) {
        List<TagBindingModel> bindings = bindings(tagBindingList);
        bindings.forEach(binding -> validateTagBinding(bindingAttribute(binding, "key"), bindingAttribute(binding, "value")));
        List<WorkspaceTag> current = new ArrayList<>(workspaceTagRepository.findByWorkspace(workspace));
        validateTagCount(current, bindings.stream().map(binding -> bindingAttribute(binding, "key")).toList());
        bindings.forEach(binding -> upsertWorkspaceTag(workspace, current, bindingAttribute(binding, "key"),
                bindingAttribute(binding, "value"), true));
    }

    private static List<TagBindingModel> bindings(TagBindingList tagBindingList) {
        return tagBindingList == null || tagBindingList.getData() == null ? List.of() : tagBindingList.getData();
    }

    /**
     * HCP Terraform allows at most 10 tags on a workspace. Counts the keys the workspace would end up with, so
     * updating the value of an existing key never counts twice. A workspace already above the limit (tags added
     * from the UI) may still update its keys; only requests adding keys beyond the limit are rejected.
     */
    private void validateTagCount(List<WorkspaceTag> current, Collection<String> requestedKeys) {
        Set<String> existingKeys = new HashSet<>(loadTagNames(current).values());
        Set<String> resultingKeys = new HashSet<>(existingKeys);
        resultingKeys.addAll(requestedKeys);
        if (resultingKeys.size() > MAX_TAGS_PER_WORKSPACE && resultingKeys.size() > existingKeys.size()) {
            throw new IllegalArgumentException(String.format(
                    "A workspace can have at most %d tags; this request would leave it with %d",
                    MAX_TAGS_PER_WORKSPACE, resultingKeys.size()));
        }
    }

    private static String bindingAttribute(TagBindingModel binding, String name) {
        if (binding == null || binding.getAttributes() == null || binding.getAttributes().get(name) == null) {
            return null;
        }
        return binding.getAttributes().get(name).toString();
    }

    private TagBindingList toTagBindingList(List<WorkspaceTag> workspaceTags) {
        Map<String, String> tagNames = loadTagNames(workspaceTags);
        List<TagBindingModel> bindings = new ArrayList<>();
        for (WorkspaceTag workspaceTag : workspaceTags) {
            String key = tagNames.get(workspaceTag.getTagId());
            if (key == null) {
                continue;
            }
            TagBindingModel binding = new TagBindingModel();
            binding.setType("tag-bindings");
            binding.setId(workspaceTag.getId() == null ? null : workspaceTag.getId().toString());
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("key", key);
            attributes.put("value", bindingValue(workspaceTag));
            binding.setAttributes(attributes);
            bindings.add(binding);
        }
        bindings.sort(Comparator.comparing(binding -> binding.getAttributes().get("key").toString()));
        TagBindingList tagBindingList = new TagBindingList();
        tagBindingList.setData(bindings);
        return tagBindingList;
    }

    static void validateTagBinding(String key, String value) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Tag key must not be empty");
        }
        if (key.length() > TAG_KEY_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    String.format("Tag key '%s' exceeds %d characters", key, TAG_KEY_MAX_LENGTH));
        }
        if (value != null && value.length() > TAG_VALUE_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    String.format("Value of tag '%s' exceeds %d characters", key, TAG_VALUE_MAX_LENGTH));
        }
    }

    /**
     * One binding per key and workspace (unique constraint const_workspace_tag).
     *
     * @param current        bindings of the workspace, loaded once per request; new bindings are appended so a
     *                       key repeated in the same request updates instead of inserting twice
     * @param overwriteValue false for the key-only tags API, which must not wipe the value of a key/value tag
     */
    private void upsertWorkspaceTag(Workspace workspace, List<WorkspaceTag> current, String key, String value,
                                    boolean overwriteValue) {
        Tag tag = searchOrCreateTagOrganization(workspace, key);
        String normalizedValue = value == null || value.isEmpty() ? null : value;
        String tagId = tag.getId().toString();
        Optional<WorkspaceTag> existing = current.stream()
                .filter(workspaceTag -> tagId.equals(workspaceTag.getTagId()))
                .findFirst();

        if (existing.isPresent()) {
            if (overwriteValue && !Objects.equals(existing.get().getValue(), normalizedValue)) {
                log.info("Updating value of tag {} in workspace {}", key, workspace.getName());
                existing.get().setValue(normalizedValue);
                workspaceTagRepository.save(existing.get());
            }
            return;
        }

        log.info("Adding tag {} to workspace {}", key, workspace.getName());
        WorkspaceTag workspaceTag = new WorkspaceTag();
        workspaceTag.setTagId(tagId);
        workspaceTag.setValue(normalizedValue);
        workspaceTag.setWorkspace(workspace);
        current.add(workspaceTagRepository.save(workspaceTag));
    }

    boolean updateWorkspaceTags(String workspaceId, TagDataList tagDataList, JwtAuthenticationToken currentUser) {
        Workspace workspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));

        // Authorize: user must have workspace management permission
        if (!validateUserManageWorkspace(workspace.getOrganization(), currentUser)
                && !validateLimitedManageWorkspace(workspace, currentUser)) {
            log.warn("User does not have permission to update tags for workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to manage tags for this workspace");
        }

        addKeyOnlyTags(workspace, tagDataList);
        return true;
    }

    /**
     * Key-only tags (legacy tags API and list-style tags on create) keep the value a key may already have.
     * Entries without a name are skipped: go-tfe marshals {@code name} with omitempty, so a client attaching
     * an existing tag sends its id alone, and such a request used to be accepted.
     */
    private void addKeyOnlyTags(Workspace workspace, TagDataList tagDataList) {
        List<String> names = keyOnlyTagNames(tagDataList);
        int sent = tagDataList == null || tagDataList.getData() == null ? 0 : tagDataList.getData().size();
        if (names.size() < sent) {
            log.warn("Ignoring {} tag(s) sent without a name for workspace {}", sent - names.size(), workspace.getName());
        }
        names.forEach(name -> validateTagBinding(name, null));
        List<WorkspaceTag> current = new ArrayList<>(workspaceTagRepository.findByWorkspace(workspace));
        names.forEach(name -> upsertWorkspaceTag(workspace, current, name, null, false));
    }

    private static List<String> keyOnlyTagNames(TagDataList tagDataList) {
        List<TagModel> tags = tagDataList == null || tagDataList.getData() == null ? List.of() : tagDataList.getData();
        return tags.stream().map(RemoteTfeService::tagName).filter(name -> name != null && !name.isBlank()).toList();
    }

    private static String tagName(TagModel tagModel) {
        return tagModel == null || tagModel.getAttributes() == null ? null : tagModel.getAttributes().get("name");
    }

    synchronized Tag searchOrCreateTagOrganization(Workspace workspace, String tagName) {
        log.info("Checking if Tag {} exists inside Organization {}", tagName, workspace.getOrganization().getName());
        Tag tag = tagRepository.getByOrganizationNameAndName(workspace.getOrganization().getName(), tagName);

        if (tag == null) {
            log.info("Creating new tag {} in Org {}", tagName, workspace.getOrganization().getName());
            tag = new Tag();
            try {
                //tag.setId(UUID.randomUUID());
                tag.setName(tagName);
                tag.setOrganization(workspace.getOrganization());
                tag = tagRepository.save(tag);
            } catch (Exception exception) {
                log.error(exception.getMessage());
                tag = tagRepository.getByOrganizationNameAndName(workspace.getOrganization().getName(), tagName);
            }

        }
        return tag;
    }

    WorkspaceData updateWorkspace(String workspaceId, WorkspaceData workspaceData, JwtAuthenticationToken currentUser) {
        Optional<Workspace> workspace = workspaceRepository.findById(UUID.fromString(workspaceId));

        if (workspace.isEmpty()) {
            log.warn("Workspace {} not found for update", workspaceId);
            return null;
        }

        log.info("Updating existing workspace {} in {}", workspace.get().getName(),
                workspace.get().getOrganization().getName());

        // Authorize: user must have workspace management permission
        if (!validateUserManageWorkspace(workspace.get().getOrganization(), currentUser)
                && !validateLimitedManageWorkspace(workspace.get(), currentUser)) {
            log.warn("User does not have permission to update workspace {}", workspace.get().getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to update this workspace");
        }

        Workspace updatedWorkspace = workspace.get();
        updatedWorkspace
                .setTerraformVersion(workspaceData.getData().getAttributes().get("terraform-version").toString());

        workspaceRepository.updateTerraformVersion(updatedWorkspace.getId(),
                updatedWorkspace.getTerraformVersion());

        return getWorkspace(updatedWorkspace.getOrganization().getName(), updatedWorkspace.getName(), new HashMap<>(),
                currentUser);
    }

    private static String extractNameAttribute(Map<String, Object> attributes) {
        if (attributes == null || attributes.get("name") == null) {
            return null;
        }
        return attributes.get("name").toString();
    }

    WorkspaceData createWorkspace(String organizationName, WorkspaceData workspaceData,
                                  JwtAuthenticationToken currentUser) {
        Organization organization = organizationRepository.getOrganizationByName(organizationName);
        if (!validateUserManageWorkspace(organization, currentUser))
            return null;

        String workspaceName = (workspaceData != null && workspaceData.getData() != null)
                ? extractNameAttribute(workspaceData.getData().getAttributes())
                : null;

        Optional<Workspace> workspace = workspaceName != null
                ? Optional.ofNullable(workspaceRepository.getByOrganizationNameAndName(organizationName, workspaceName))
                : Optional.empty();

        if (workspace.isEmpty()) {
            ResourceNameValidator.validateWorkspaceName(workspaceName).ifPresent(error -> {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(), error);
            });
            log.info("Creating new workspace {} in {}", workspaceName, organizationName);

            // This path saves through the repository, so the Elide workspace hook never runs. Apply the same
            // case-insensitive rule here: with "Payments" in the organization, asking for "payments" is a
            // conflict instead of a second workspace.
            if (workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(organization.getId(), workspaceName)) {
                throw new WorkspaceManagementException(HttpStatus.CONFLICT.value(),
                        "A workspace named " + workspaceName + " already exists in this organization.");
            }
            Workspace newWorkspace = new Workspace();
            //newWorkspace.setId(UUID.randomUUID());
            newWorkspace.setName(workspaceName);
            String terraformVersion = "";
            boolean versionRequested = workspaceData.getData().getAttributes().get("terraform-version") != null;
            if (workspaceData.getData().getAttributes().get("terraform-version") != null) {
                terraformVersion = workspaceData.getData().getAttributes().get("terraform-version").toString();
            } else {
                terraformVersion = "1.4.6";
                log.warn("Using default terraform version: {}", terraformVersion);
            }
            newWorkspace.setTerraformVersion(terraformVersion);
            newWorkspace.setSource("empty");
            newWorkspace.setBranch(WorkspaceBranches.REMOTE_CONTENT);
            newWorkspace.setOrganization(organization);

            ExecutionMode fallbackMode = organization.getExecutionMode() != null
                    ? organization.getExecutionMode()
                    : ExecutionMode.remote;
            ExecutionMode executionMode = fallbackMode;
            boolean modeRequested = false;
            Object execModeAttr = workspaceData.getData().getAttributes().get("execution-mode");
            if (execModeAttr != null) {
                try {
                    executionMode = ExecutionMode.valueOf(execModeAttr.toString().toLowerCase(Locale.ROOT));
                    modeRequested = true;
                } catch (IllegalArgumentException e) {
                    log.warn("Unknown execution-mode '{}' requested for workspace {}, falling back to organization default: {}",
                            execModeAttr, newWorkspace.getName(), fallbackMode);
                    executionMode = fallbackMode;
                }
            }
            newWorkspace.setExecutionMode(executionMode);

            io.terrakube.api.plugin.state.model.workspace.Relationships relationships =
                    workspaceData.getData().getRelationships();
            Project project = null;
            if (relationships != null && relationships.getProject() != null) {
                Resource projectData = relationships.getProject().getData();
                if (projectData != null && projectData.getId() != null) {
                    log.info("Setting project for workspace {}", newWorkspace.getName());
                    String projectId = projectData.getId();
                    log.info("Project Id: {}", projectId);
                    project = projectRepository.getReferenceById(UUID.fromString(projectId));
                    newWorkspace.setProject(project);
                }
            } else {
                workspaceProjectAssignmentWriter.applyOrganizationDefaultProject(newWorkspace);
                project = newWorkspace.getProject();
            }
            if (project != null) {
                newWorkspace.setProject(project);
                // Request, then project, then organization: the same rule the Elide create applies.
                ExecutionMode projectMode = ProjectWorkspaceDefaults.executionMode(project);
                if (!modeRequested && projectMode != null) {
                    newWorkspace.setExecutionMode(projectMode);
                }
                String projectVersion = ProjectWorkspaceDefaults.terraformVersion(project);
                if (!versionRequested && projectVersion != null) {
                    newWorkspace.setTerraformVersion(projectVersion);
                }
                String projectTemplate = ProjectWorkspaceDefaults.template(project);
                if (projectTemplate != null && (newWorkspace.getDefaultTemplate() == null
                        || newWorkspace.getDefaultTemplate().isBlank())) {
                    newWorkspace.setDefaultTemplate(projectTemplate);
                }
            }
            // go-tfe sends list-style tags as "tags" and key/value tags as "tag-bindings"
            if (relationships != null) {
                // Both lists count toward the workspace limit; checked before anything is saved
                Set<String> requestedKeys = new HashSet<>(keyOnlyTagNames(relationships.getTags()));
                bindings(relationships.getTagBindings()).forEach(binding -> requestedKeys.add(bindingAttribute(binding, "key")));
                validateTagCount(List.of(), requestedKeys);
            }

            newWorkspace = workspaceProjectAssignmentWriter.create(newWorkspace);

            if (relationships != null) {
                addKeyOnlyTags(newWorkspace, relationships.getTags());
                upsertTagBindings(newWorkspace, relationships.getTagBindings());
            }
            // After the tags of the request, so a value the request chose for a tag wins over the project's.
            copyProjectDefaultTags(newWorkspace);
        }
        Map<String, Object> otherAttributes = new HashMap<>();
        otherAttributes.put("locked", false);
        return getWorkspace(organizationName, workspaceData.getData().getAttributes().get("name").toString(),
                otherAttributes, currentUser);
    }

    private void copyProjectDefaultTags(Workspace workspace) {
        if (workspace.getProject() == null) {
            return;
        }
        // Not caught: the copy joins the create's transaction, so a failure rolls the create back whatever is done
        // here. Letting it propagate reports the real cause instead of an unexpected rollback at commit.
        projectDefaultTagService.copyDefaults(workspace);
    }

    WorkspaceData updateWorkspaceLock(String workspaceId, boolean locked, JwtAuthenticationToken currentUser) {
        log.info("Update Lock Workspace: {} to {}", workspaceId, locked);
        Workspace workspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));
        log.info("Workspace {} Organization {} ", workspace.getId().toString(),
                workspace.getOrganization().getId().toString());

        // Authorize: user must have job management permission to lock/unlock
        if (!validateUserManageJob(workspace, currentUser)) {
            log.warn("User does not have permission to lock/unlock workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to lock/unlock this workspace");
        }

        boolean wasLocked = workspace.isLocked();
        workspace.setLocked(locked);
        if (!locked) {
            // A PR apply lock's description must not outlive the lock (see JobRepository.JOB_NOT_LOCKED_OUT).
            workspace.setLockDescription(null);
        }
        workspaceRepository.updateLockState(workspace.getId(), locked, workspace.getLockDescription());
        if (wasLocked && !locked) {
            // This path does not go through Elide, so WorkspaceUnlockHook never sees it (#3728).
            log.info("Workspace {} unlocked, waking the job queue", workspace.getName());
            scheduleJobService.wakeQueueHead();
        }
        String organizationName = workspace.getOrganization().getName();
        Map<String, Object> otherAttributes = new HashMap<>();

        otherAttributes.put("locked", false);
        return getWorkspace(organizationName, workspace.getName(), otherAttributes, currentUser);
    }

    public boolean isWorkspaceLocked(String workspaceId) {
        Optional<Workspace> workspace = workspaceRepository.findById(UUID.fromString(workspaceId));
        log.info("Checking Lock for Workspace: {} is locked {}", workspaceId, workspace.get().isLocked());
        return workspace.get().isLocked();
    }

    StateData createWorkspaceState(String workspaceId, StateData stateData, JwtAuthenticationToken currentUser) {
        log.info("Creating new workspace state for {}", workspaceId);
        Workspace workspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));

        // Authorize: user must have state management permission
        if (!validateUserManageState(workspace, currentUser)) {
            log.warn("User does not have permission to create state versions in workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to manage state in this workspace");
        }

        String terraformState = null;

        if (stateData.getData().getAttributes().get("state") != null) {
            byte[] decodedBytes = stateData.getData().getAttributes().get("state").toString().getBytes();
            terraformState = new String(Base64.getMimeDecoder().decode(decodedBytes));
        }

        // According to API docs json-state is optional so if the value is not available
        // we will upload a default "{}"
        byte[] decodedBytesJson = (stateData.getData().getAttributes().get("json-state") != null)
                ? stateData.getData().getAttributes().get("json-state").toString().getBytes()
                : "{}".getBytes(StandardCharsets.UTF_8);
        String terraformStateJson = new String(Base64.getMimeDecoder().decode(decodedBytesJson));

        // create dummy job
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.completed);
        job.setRefresh(true);
        job.setPlanChanges(true);
        job.setRefreshOnly(false);
        job = jobCreationWriter.create(job);

        // dummy step
        Step step = new Step();
        step.setJob(job);
        step.setName("Dummy State Uploaded");
        step.setStatus(JobStatus.completed);
        step.setStepNumber(100);
        stepRepository.save(step);

        // create dummy history
        History history = new History();
        history.setOutput("");
        history.setSerial(stateData.getData().getAttributes().get("serial") != null
                ? Integer.parseInt(stateData.getData().getAttributes().get("serial").toString())
                : 1);
        history.setLineage(stateData.getData().getAttributes().get("lineage") != null
                ? stateData.getData().getAttributes().get("lineage").toString()
                : null);
        history.setJobReference(String.valueOf(job.getId()));
        history.setWorkspace(workspace);

        history = historyRepository.save(history);

        history.setOutput(String
                .format("%s/tfstate/v1/organization/%s/workspace/%s/state/%s.json",
                        apiBaseUrl,
                        workspace.getOrganization().getId().toString(),
                        workspace.getId().toString(),
                        history.getId().toString()));

        history = historyRepository.save(history);

        if (terraformState != null) {
            // upload state to backend storage
            storageTypeService.uploadState(workspace.getOrganization().getId().toString(), workspace.getId().toString(),
                    terraformState, history.getId().toString());
        } else {
            log.warn("State field is empty, workspace state should be uploaded, creating new archive ...");
            Archive archiveState = new Archive();
            archiveState.setHistory(history);
            archiveState.setType(ArchiveType.RAW);
            archiveRepository.save(archiveState).getId();

            Archive archiveJsonState = new Archive();
            archiveJsonState.setHistory(history);
            archiveJsonState.setType(ArchiveType.JSON);
            archiveRepository.save(archiveJsonState).getId();
        }

        // upload json state to backend storage
        storageTypeService.uploadTerraformStateJson(workspace.getOrganization().getId().toString(),
                workspace.getId().toString(), terraformStateJson, history.getId().toString());

        // State uploads bypass Elide job hooks, so update the workspace and live status explicitly.
        jobStatusChangeService.afterStatusChanged(job);

        // validate KEEP_JOB_HISTORY for local runs
        deleteOldJobs(job);

        return getWorkspaceState(history.getId().toString(), currentUser);
    }

    private Optional<Integer> getHistoryLimit(Job job) {
        // First check global variables
        Optional<List<Globalvar>> globalsList = Optional.ofNullable(globalVarRepository.findByOrganization(job.getOrganization()));
        Optional<Integer> globalLimit = globalsList.stream()
                .flatMap(List::stream)
                .filter(v -> v.getCategory() == Category.ENV && v.getKey().equals("KEEP_JOB_HISTORY"))
                .findFirst()
                .map(v -> {
                    try {
                        log.info("Found global KEEP_JOB_HISTORY variable with value {}", v.getValue());
                        return Integer.parseInt(v.getValue());
                    } catch (NumberFormatException exception) {
                        log.error("Failed to parse global KEEP_JOB_HISTORY variable value: {}", v.getValue());
                        return 0;
                    }
                });

        // Then check workspace variables (overrides global)
        Optional<List<Variable>> variables = variableRepository.findByWorkspace(job.getWorkspace());
        Optional<Integer> workspaceLimit = variables.stream()
                .flatMap(List::stream)
                .filter(v -> v.getCategory() == Category.ENV && v.getKey().equals("KEEP_JOB_HISTORY"))
                .findFirst()
                .map(v -> {
                    try {
                        log.info("Found workspace KEEP_JOB_HISTORY variable with value {}", v.getValue());
                        return Integer.parseInt(v.getValue());
                    } catch (NumberFormatException exception) {
                        log.error("Failed to parse workspace KEEP_JOB_HISTORY variable value: {}", v.getValue());
                        return 0;
                    }
                });

        // Workspace variable overrides global variable
        return workspaceLimit.isPresent() ? workspaceLimit : globalLimit;
    }

    private void deleteOldJobs(Job job) {
        int workspaceHistory = getHistoryLimit(job).orElse(0);

        if (workspaceHistory > 0) {
            log.info("Keeping workspace history of {} jobs", workspaceHistory);
            Optional<List<Job>> previousList = jobRepository.findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(
                    job.getWorkspace(),
                    Arrays.asList(JobStatus.failed, JobStatus.completed, JobStatus.rejected, JobStatus.cancelled, JobStatus.noChanges),
                    job.getId()
            );

            log.info("Previous List Size: {}", previousList.get().size());

            previousList.ifPresent(jobList -> {
                jobList.stream().skip(workspaceHistory).forEach(oldJob -> {
                    log.info("Deleting olds Job {} with Status {}", oldJob.getId(), oldJob.getStatus());
                    stepRepository.deleteAll(stepRepository.findByJobId(oldJob.getId()));
                    jobRepository.delete(oldJob);
                });
            });

        } else {
            log.info("Keeping history for local runs {}", job.getWorkspace().getName());
        }
    }

    public String getWorkspaceName(String id) {
        if (id == null) {
            return "unknown";
        }
        try {
            Workspace ws = workspaceRepository.findById(UUID.fromString(id)).orElse(null);
            if (ws != null && ws.getName() != null) {
                return ws.getName();
            }
        } catch (Exception e) {
            log.debug("Unable to resolve workspace name for id {}: {}", id, e.getMessage());
        }
        return id;
    }

    public boolean validateWorkspaceIdTokenCanAccessState(String workspaceIdToken, String workspaceId) {
        if (workspaceIdToken == null || workspaceId == null) {
            return false;
        }
        if (workspaceIdToken.equalsIgnoreCase(workspaceId)) {
            return true;
        }

        UUID wsUuid;
        try {
            wsUuid = UUID.fromString(workspaceId);
        } catch (IllegalArgumentException e) {
            return false;
        }

        Optional<Workspace> workspaceOptional = workspaceRepository.findById(wsUuid);
        if (workspaceOptional.isEmpty()) {
            return false;
        }
        Workspace workspace = workspaceOptional.get();

        Workspace consumerWorkspace = null;
        if (workspace.isGlobalRemoteState() || workspace.isProjectRemoteState()) {
            try {
                UUID consumerWsUuid = UUID.fromString(workspaceIdToken);
                consumerWorkspace = workspaceRepository.findById(consumerWsUuid).orElse(null);
            } catch (IllegalArgumentException e) {
                log.debug("Workspace token has invalid workspace ID for remote state sharing: {}", workspaceIdToken);
            }
        }

        if (workspace.isGlobalRemoteState()) {
            return consumerWorkspace != null && workspace.getOrganization() != null
                    && consumerWorkspace.getOrganization() != null
                    && workspace.getOrganization().getId() != null
                    && workspace.getOrganization().getId().equals(consumerWorkspace.getOrganization().getId());
        }

        if (workspace.isProjectRemoteState() && consumerWorkspace != null
                && workspace.getProject() != null && workspace.getProject().getId() != null
                && consumerWorkspace.getProject() != null && consumerWorkspace.getProject().getId() != null
                && workspace.getOrganization() != null && workspace.getOrganization().getId() != null
                && consumerWorkspace.getOrganization() != null && consumerWorkspace.getOrganization().getId() != null
                && workspace.getOrganization().getId().equals(consumerWorkspace.getOrganization().getId())
                && workspace.getProject().getId().equals(consumerWorkspace.getProject().getId())) {
            return true;
        }

        String sharedIds = workspace.getSharedIds();
        if (sharedIds != null && !sharedIds.isBlank()) {
            for (String sharedId : sharedIds.split(",")) {
                log.debug("Checking if workspace {} is shared with {} result {}", workspace.getName(), workspaceIdToken, sharedId.trim().equalsIgnoreCase(workspaceIdToken));
                if (sharedId.trim().equalsIgnoreCase(workspaceIdToken)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Job findJob(int jobId) {
        return jobRepository.findById(jobId).orElse(null);
    }

    private Workspace findWorkspace(String workspaceId) {
        try {
            return workspaceRepository.findById(UUID.fromString(workspaceId)).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    public void authorizeStateRead(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException("Unauthenticated access denied");
        }
        if (workspace == null) {
            return;
        }
        if (isRemoteStateReader(currentUser) && !matchesReaderOrganization(workspace.getOrganization(), currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException("Remote state organization mismatch");
        }
        InternalTokenType tokenType = InternalTokenClassifier.classify(currentUser.getTokenAttributes());
        if (tokenType == InternalTokenType.WORKSPACE_EXECUTOR) {
            String workspaceIdToken = (String) currentUser.getTokenAttributes().get("workspaceId");
            if (!validateWorkspaceIdTokenCanAccessState(workspaceIdToken, workspace.getId().toString())) {
                log.warn("WorkspaceIdToken {} not authorized for workspace {}", workspaceIdToken, workspace.getId());
                String messageFormat = """
                         This Terrakube job is not authorized to read the state of the workspace '%s'.
                         Most commonly, this is required when using the terraform_remote_state data source.
                         To allow this access, '%s' must configure this workspace ('%s')"
                         as an authorized remote state consumer""";
                String errorMessage = String.format(messageFormat, getWorkspaceName(workspace.getId().toString()), getWorkspaceName(workspace.getId().toString()), getWorkspaceName(workspaceIdToken));
                throw new org.springframework.security.access.AccessDeniedException(errorMessage);
            }
        } else if (tokenType == InternalTokenType.EXECUTOR_SERVICE) {
            // The executor daemon reads the state of the workspace its job runs in, and of no other
            if (!isExecutorServiceFor(workspace, currentUser)) {
                log.warn("Executor service token for job {} cannot read the state of workspace {}",
                        currentUser.getTokenAttributes().get("jobId"), workspace.getId());
                throw new org.springframework.security.access.AccessDeniedException(
                        "Executor service token not authorized to read the state of this workspace");
            }
        } else if (tokenType != InternalTokenType.NOT_INTERNAL) {
            log.warn("Internal token cannot read state: {}", currentUser.getTokenAttributes().get("sub"));
            throw new org.springframework.security.access.AccessDeniedException("Internal token not authorized to read state");
        } else {
            if (!validateUserManageState(workspace, currentUser)) {
                log.warn("User does not have permission to view state in workspace {}", workspace.getName());
                throw new org.springframework.security.access.AccessDeniedException(
                        "User does not have permission to view state in workspace " + workspace.getName());
            }
        }
    }

    StateData getWorkspaceState(String historyId, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException("Unauthenticated access denied");
        }
        Optional<History> historyTmp = historyRepository.findById(UUID.fromString(historyId));

        if (historyTmp.isPresent()) {
            History history = historyTmp.get();
            Workspace workspace = history.getWorkspace();
            if (workspace == null) {
                return null;
            }

            authorizeStateRead(workspace, currentUser);
            StateData response = new StateData();
            response.setData(new StateModel());
            response.getData().setId(historyId.toString());
            response.getData().setType("state-versions");

            Map<String, Object> responseAttributes = new HashMap<>();
            responseAttributes.put("vcs-commit-sha", null);
            responseAttributes.put("vcs-commit-url", null);

            responseAttributes.put("hosted-state-download-url", String
                    .format("%s/tfstate/v1/organization/%s/workspace/%s/state/terraform.tfstate",
                            (relativeStateDownloadUrls ? apiPathPrefix : apiBaseUrl),
                            history.getWorkspace().getOrganization().getId().toString(),
                            history.getWorkspace().getId()));
            responseAttributes.put("hosted-json-state-download-url", String
                    .format("%s/tfstate/v1/organization/%s/workspace/%s/state/%s.json",
                            (relativeStateDownloadUrls ? apiPathPrefix : apiBaseUrl),
                            history.getWorkspace().getOrganization().getId().toString(),
                            history.getWorkspace().getId(),
                            history.getId().toString()));

            Optional<Archive> archiveRawState = archiveRepository.findByHistoryAndType(history, ArchiveType.RAW);
            Optional<Archive> archiveJsonState = archiveRepository.findByHistoryAndType(history, ArchiveType.JSON);

            // if archive exist return pending otherwise return finilized
            if (archiveRawState.isEmpty() && archiveJsonState.isEmpty()) {
                responseAttributes.put("status", "pending");
            } else {
                responseAttributes.put("status", "finalized");
            }

            if (archiveRawState.isPresent())
                responseAttributes.put("hosted-state-upload-url", String
                        .format("%s/tfstate/v1/archive/%s/terraform.tfstate",
                                cliApiBaseUrl(),
                                archiveRawState.get().getId()));

            if (archiveJsonState.isPresent())
                responseAttributes.put("hosted-json-state-upload-url", String
                        .format("%s/tfstate/v1/archive/%s/terraform.json.tfstate",
                                cliApiBaseUrl(),
                                archiveJsonState.get().getId()));

            response.getData().setAttributes(responseAttributes);

            log.info("Prepared state version {} for workspace {}", historyId, history.getWorkspace().getId());
            return response;
        } else
            return null;
    }

    StateData getCurrentWorkspaceState(String workspaceId, JwtAuthenticationToken currentUser) throws JsonProcessingException {
        Workspace workspace = findWorkspace(workspaceId);
        if (workspace == null) {
            return null;
        }
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Unauthenticated access denied");
        }
        authorizeStateRead(workspace, currentUser);

        log.info("Searching for existing terraform state for {} in the storage service", workspace.getId());
        byte[] currentState;
        try {
            currentState = storageTypeService.getCurrentTerraformState(workspace.getOrganization().getId().toString(),
                    workspaceId);
        } catch (StorageUnavailableException ex) {
            // A genuine storage failure must not look like "no state exists yet" to a real
            // Terraform CLI remote backend talking this TFE API - that would offer to recreate
            // everything instead of surfacing a retryable error (#3671).
            throw ex;
        } catch (Exception ex) {
            log.error("Exception searching state in storage");
            log.error(ex.getMessage());
            currentState = new byte[0];
        }
        if (currentState.length > 0) {
            String historyId = UUID.randomUUID().toString();
            StateData currentStateData = new StateData();
            currentStateData.setData(new StateModel());
            currentStateData.getData().setId(historyId);
            currentStateData.getData().setType("state-versions");

            Map<String, Object> responseAttributes = new HashMap<>();
            responseAttributes.put("vcs-commit-url", null);
            responseAttributes.put("vcs-commit-sha", null);
            responseAttributes.put("hosted-state-download-url", String
                    .format("%s/tfstate/v1/organization/%s/workspace/%s/state/terraform.tfstate",
                            (relativeStateDownloadUrls ? apiPathPrefix : apiBaseUrl),
                            workspace.getOrganization().getId().toString(),
                            workspace.getId().toString()));

            String stateString = new String(currentState, StandardCharsets.UTF_8);
            Map<String, Object> result = objectMapper.readValue(stateString, HashMap.class);
            responseAttributes.put("serial", Integer.valueOf(result.get("serial").toString()));
            // OpenTofu client-side encrypted state only exposes serial/lineage/meta/encrypted_data
            // at the top level, so fall back to the workspace version when terraform_version is absent.
            Object terraformVersion = result.get("terraform_version");
            responseAttributes.put("terraform-version",
                    terraformVersion != null ? terraformVersion.toString() : workspace.getTerraformVersion());
            responseAttributes.put("status", "finalized");
            currentStateData.getData().setAttributes(responseAttributes);

            log.info("Prepared current state metadata for workspace {}", workspace.getId());
            return currentStateData;
        } else
            return null;
    }

    ConfigurationData createConfigurationVersion(String workspaceId, ConfigurationData configurationData, JwtAuthenticationToken currentUser) {
        log.info("Create Configuration Version {}", configurationData.toString());
        log.info("Speculative {}", configurationData.getData().getAttributes().get("speculative"));
        log.info("Auto Queue Runs {}", configurationData.getData().getAttributes().get("auto-queue-runs"));

        // Authorize: user must have plan permission to upload configuration
        Workspace authWorkspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));
        // Viewing is checked too: the CLI reads the version and the run back, so a caller who may plan but not view
        // the workspace (an organization team without workspace management, on a workspace in a project) is refused
        // here, before anything is created, rather than after.
        if (!validateUserPlanJob(authWorkspace, currentUser) || !validateUserViewWorkspace(authWorkspace, currentUser)) {
            log.warn("User does not have permission to create configuration versions in workspace {}", authWorkspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to create configuration versions in this workspace");
        }

        Content content = new Content();
        content.setStatus("pending");
        content.setSource("tfe-api");
        content.setSpeculative((boolean) configurationData.getData().getAttributes().get("speculative"));
        content.setWorkspace(workspaceRepository.getReferenceById(UUID.fromString(workspaceId)));

        content = contentRepository.save(content);
        log.info("New content with id {} saved", content.getId().toString());
        configurationData.getData().setId(content.getId().toString());
        configurationData.getData().setType("configuration-versions");
        configurationData.getData().getAttributes().put("error", null);
        configurationData.getData().getAttributes().put("error-message", null);
        configurationData.getData().getAttributes().put("status", "pending");
        if (this.uploadTicketService == null) {
            this.uploadTicketService = new ConfigurationUploadTicketService(null, 3600);
        }
        String ticket = uploadTicketService.generateTicket(content.getId().toString());
        String uploadUrl = String.format("%s/remote/tfe/v2/configuration-versions/%s?ticket=%s",
                cliApiBaseUrl(), content.getId().toString(), ticket);
        configurationData.getData().getAttributes().put("upload-url", uploadUrl);
        log.debug("upload-url generated for content {}", content.getId());
        return configurationData;
    }

    ConfigurationData uploadFile(String contentId, InputStream inputStream) {
        return uploadFile(contentId, null, inputStream);
    }

    ConfigurationData uploadFile(String contentId, String ticket, InputStream inputStream) {
        return uploadFile(contentId, ticket, inputStream, -1);
    }

    /**
     * @param contentLength the request's Content-Length, or -1 when the client did not send one
     */
    ConfigurationData uploadFile(String contentId, String ticket, InputStream inputStream, long contentLength) {
        if (ticket == null || ticket.isBlank()) {
            log.warn("Missing upload ticket for content {}", contentId);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Configuration version upload ticket is required");
        }

        if (this.uploadTicketService == null) {
            this.uploadTicketService = new ConfigurationUploadTicketService(null, 3600);
        }
        ConfigurationUploadTicketService.TicketValidationResult result = uploadTicketService.validateTicket(ticket, contentId);
        if (result == ConfigurationUploadTicketService.TicketValidationResult.EXPIRED) {
            log.warn("Upload ticket for content {} has expired", contentId);
            throw new ResponseStatusException(HttpStatus.GONE, "Configuration version upload ticket has expired");
        } else if (result == ConfigurationUploadTicketService.TicketValidationResult.INVALID) {
            log.warn("Invalid upload ticket for content {}", contentId);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid configuration version upload ticket");
        }

        UUID contentUuid;
        try {
            contentUuid = UUID.fromString(contentId);
        } catch (IllegalArgumentException e) {
            log.warn("Invalid contentId format: {}", contentId);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Configuration version not found");
        }

        Optional<Content> contentOptional = contentRepository.findById(contentUuid);
        if (contentOptional.isEmpty()) {
            log.warn("Content with id {} not found", contentId);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Configuration version not found");
        }

        Content content = contentOptional.get();

        if (!"pending".equals(content.getStatus())) {
            log.warn("Content {} has status '{}', rejecting duplicate or invalid upload", contentId, content.getStatus());
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Configuration version has already been uploaded or is not pending");
        }

        // Reject a declared oversize body before anything is spooled to disk; the stream limit
        // still applies when Content-Length is missing or wrong.
        if (contentLength > maxConfigurationBytes) {
            log.warn("Configuration upload for content {} declares {} bytes, over the {} byte limit", contentId, contentLength, maxConfigurationBytes);
            throw SizeLimitedInputStream.tooLarge(maxConfigurationBytes);
        }

        storageTypeService.createContentFile(contentId, new SizeLimitedInputStream(inputStream, maxConfigurationBytes));
        log.info("Content file created in storage for contentId {}", contentId);

        content.setStatus("uploaded");
        contentRepository.save(content);
        return searchConfiguration(contentId);
    }

    /**
     * The uploaded Terraform source of a configuration version, or null when there is none or the caller may not
     * read the workspace it belongs to (GHSA-mg2v-xwpr-6wc2). The executor downloads it with the runner token of
     * the job's workspace, so a run cannot fetch the source of another workspace either.
     */
    byte[] getContentFile(String contentId, JwtAuthenticationToken currentUser) {
        boolean readable = transactionTemplate != null
                ? Boolean.TRUE.equals(transactionTemplate.execute(status -> readableContent(contentId, currentUser) != null))
                : readableContent(contentId, currentUser) != null;
        return readable ? storageTypeService.getContentFile(contentId) : null;
    }

    /** A configuration version, or null when there is none or the caller may not read its workspace. */
    ConfigurationData getConfigurationVersion(String contentId, JwtAuthenticationToken currentUser) {
        Content content = readableContent(contentId, currentUser);
        return content == null ? null : toConfigurationData(content);
    }

    // Unknown and unreadable configuration versions look the same to the caller, so ids cannot be probed.
    private Content readableContent(String contentId, JwtAuthenticationToken currentUser) {
        UUID id = parseUuid(contentId);
        Content content = id == null ? null : contentRepository.findById(id).orElse(null);
        if (content == null || content.getWorkspace() == null) {
            return null;
        }
        if (!mayReadConfiguration(content.getWorkspace(), currentUser)) {
            log.warn("Refused configuration version {} of workspace {}: caller may not read the workspace",
                    contentId, content.getWorkspace().getId());
            return null;
        }
        return content;
    }

    // Users who may view the workspace. Of the internal tokens only the runner token of a job in this workspace
    // (WORKSPACE_EXECUTOR), which is what the executor downloads the archive with. The executor service token names
    // no workspace and is never used for it, and registry and unknown internal tokens have no business here.
    private boolean mayReadConfiguration(Workspace workspace, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            return false;
        }
        InternalTokenType tokenType = InternalTokenClassifier.classify(currentUser.getTokenAttributes());
        if (tokenType == InternalTokenType.NOT_INTERNAL) {
            return validateUserViewWorkspace(workspace, currentUser);
        }
        if (tokenType != InternalTokenType.WORKSPACE_EXECUTOR || !isWorkspaceExecutorFor(workspace, currentUser)) {
            return false;
        }
        Object tokenOrganizationId = currentUser.getTokenAttributes().get("organizationId");
        return tokenOrganizationId == null || (workspace.getOrganization() != null
                && tokenOrganizationId.toString().equalsIgnoreCase(workspace.getOrganization().getId().toString()));
    }

    private static UUID parseUuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    ConfigurationData searchConfiguration(String contentId) {
        return toConfigurationData(contentRepository.getReferenceById(UUID.fromString(contentId)));
    }

    private ConfigurationData toConfigurationData(Content content) {
        ConfigurationData configurationData = new ConfigurationData();
        ConfigurationModel configurationModel = new ConfigurationModel();
        configurationModel.setType("configuration-versions");
        configurationModel.setId(content.getId().toString());
        configurationModel.setAttributes(new HashMap<>());
        configurationData.setData(configurationModel);

        configurationData.getData().getAttributes().put("error", null);
        configurationData.getData().getAttributes().put("error-message", null);
        configurationData.getData().getAttributes().put("error-message", null);
        configurationData.getData().getAttributes().put("source", content.getSource());
        configurationData.getData().getAttributes().put("status", content.getStatus());
        configurationData.getData().getAttributes().put("speculative", content.isSpeculative());
        configurationData.getData().getAttributes().put("auto-queue-runs", content.isAutoQueueRuns());

        return configurationData;
    }

    RunsData createRun(RunsData runsData, JwtAuthenticationToken currentUser) throws SchedulerException, ParseException {
        String workspaceId = runsData.getData().getRelationships().getWorkspace().getData().getId();
        String configurationId = runsData.getData().getRelationships().getConfigurationVersion().getData().getId();
        boolean isDestroy = runsData.getData().getAttributes().get("is-destroy") != null
                ? (boolean) runsData.getData().getAttributes().get("is-destroy")
                : false;

        boolean autoApply = runsData.getData().getAttributes().get("auto-apply") != null
                ? (boolean) runsData.getData().getAttributes().get("auto-apply")
                : false;

        log.info("Creating new Terrakube Job");
        log.info("Workspace {} Configuration {}", workspaceId, configurationId);
        log.info("isDestroy {} autoApply {}", isDestroy, autoApply);

        // Authorize: user must have plan permission to create a run
        Workspace authWorkspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));
        // Viewing too, as in createConfigurationVersion: the run is returned to the caller, so a caller who could not
        // read it is refused before the job is created.
        if (!validateUserPlanJob(authWorkspace, currentUser) || !validateUserViewWorkspace(authWorkspace, currentUser)) {
            log.warn("User does not have permission to create runs in workspace {}", authWorkspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to create runs in this workspace");
        }

        Workspace workspace = workspaceRepository.getReferenceById(UUID.fromString(workspaceId));

        // The run executes this configuration in this workspace, so it must have been uploaded to this workspace.
        // Otherwise a run could execute, and show the plan of, another workspace's source (GHSA-mg2v-xwpr-6wc2).
        UUID configurationUuid = parseUuid(configurationId);
        Content configuration = configurationUuid == null ? null
                : contentRepository.findById(configurationUuid).orElse(null);
        if (configuration == null || configuration.getWorkspace() == null
                || !configuration.getWorkspace().getId().equals(workspace.getId())) {
            log.warn("Refused run in workspace {}: configuration version {} does not belong to it", workspaceId, configurationId);
            throw new org.springframework.security.access.AccessDeniedException(
                    "The configuration version does not belong to this workspace");
        }

        // Auto-approving skips the approval step, so it is the same act as approving the run: it needs the right to
        // approve, not just the right to plan.
        // A speculative plan never applies, so auto approving it asks for nothing.
        boolean runsApply = isDestroy || !configuration.isSpeculative();
        if (autoApply && runsApply && !validateUserApproveJob(workspace, currentUser)) {
            log.warn("User does not have permission to auto approve runs in workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "Auto approving a run requires permission to approve runs in workspace " + workspace.getName()
                            + ". Run it without auto approve and ask someone who can approve to confirm it.");
        }

        // -var, -var-file and TF_VAR_ inputs of the CLI arrive as run variables. They override the workspace
        // variables for this run only, so they need the same right as setting variables on a job.
        Map<String, String> runVariables = CliRunVariables.parse(runsData.getData().getAttributes().get("variables"));
        jobVariablesService.validate(runVariables);
        if (!runVariables.isEmpty() && !jobVariablesAccess.canSet(new User(currentUser), workspace)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Supplying variables with -var, -var-file or TF_VAR_ environment variables requires permission to "
                            + "manage the workspace. Variables: " + String.join(", ", runVariables.keySet()));
        }

        String sourceTarGz = String.format("%s/remote/tfe/v2/configuration-versions/%s/terraformContent.tar.gz",
                apiBaseUrl, configurationId);
        // We intentionally do NOT persist this configuration version onto workspace.source
        // here. Doing so on every run (including speculative plan-only runs and runs that are
        // later discarded before approval) made workspace.source track the last configuration
        // *created* rather than the last configuration *applied*, so a subsequent UI "Run now"
        // could re-queue the wrong configuration. The workspace source pointer is now updated
        // when an apply is actually dispatched (see ExecutorService.persistAppliedConfigurationSource).
        // The current run still uses this tarball via job.overrideSource, set below.
        Template template = templateRepository.getByOrganizationNameAndName(
                workspace.getOrganization().getName(),
                getTemplateName(configurationId, isDestroy));

        // Destroying with no approval in front of it is a separate right from planning. Auto-approving takes the
        // approval away, so it counts as no approval.
        TclService.Destroys destroys = tclService.templateDestroys(template.getId().toString());
        if ((destroys == TclService.Destroys.WITHOUT_APPROVAL || (destroys == TclService.Destroys.AFTER_APPROVAL && autoApply))
                && !jobRunRights.canDestroy(new User(currentUser), workspace)) {
            log.warn("User does not have permission to destroy in workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(JobRunRights.destroyRefusal(workspace));
        }

        // The CLI templates belong to the organization and can be edited, so one without an approval step is possible.
        // On a workspace that asks for approval, starting an apply with no approval step needs the approve right.
        if (workspace.isRequireApproveToApply() && tclService.appliesWithoutApproval(template.getId().toString())
                && !jobRunRights.canApprove(new User(currentUser), workspace)) {
            log.warn("User does not have permission to apply without approval in workspace {}", workspace.getName());
            throw new org.springframework.security.access.AccessDeniedException(JobRunRights.applyRefusal(workspace));
        }

        // On a workspace that restricts apply to its configured branch, a run of the local configuration may only
        // plan. A VCS or SSH workspace runs the uploaded content under the branch "remote-content", which is not
        // the workspace branch, so apply and destroy are refused and a speculative plan is allowed.
        boolean runsUploadedContent = workspace.getVcs() != null || workspace.getSsh() != null;
        workspaceBranchPolicy.violation(workspace, runsUploadedContent ? WorkspaceBranches.REMOTE_CONTENT : null, null,
                        template.getId().toString())
                .ifPresent(message -> {
                    log.info("Run refused by the branch policy of workspace {}: {}", workspace.getName(), message);
                    throw new org.springframework.security.access.AccessDeniedException(
                            runsUploadedContent ? workspaceBranchPolicy.cliMessage(workspace) : message);
                });

        log.info("Creating Job");
        Job job = new Job();
        job.setPlanChanges(true);
        job.setRefresh(runsData.getData().getAttributes().get("refresh") != null
                ? (boolean) runsData.getData().getAttributes().get("refresh")
                : true);
        job.setRefreshOnly(runsData.getData().getAttributes().get("refresh-only") != null
                ? (boolean) runsData.getData().getAttributes().get("refresh-only")
                : false);
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.pending);
        job.setAutoApply(autoApply);
        job.setComments("terraform-cli");
        job.setVia(JobVia.CLI.getValue());
        if (!runVariables.isEmpty()) {
            job.setEncryptedVariables(jobVariablesService.encrypt(runVariables));
            job.setVariableNames(runVariables.keySet().stream().sorted().toList());
            job.setVariablesAsArguments(true);
        }
        job.setTemplateReference(template.getId().toString());
        // if the vcs connection is not null, we need to override the value inside the
        // job
        if (workspace.getVcs() != null || workspace.getSsh() != null) {
            log.warn(
                    "Workspace is using VCS connection, overriding vcs source and branch to run job using a remote plan");
            job.setOverrideBranch(WorkspaceBranches.REMOTE_CONTENT);
            job.setOverrideSource(sourceTarGz);
        }

        if (workspace.getVcs() == null && WorkspaceBranches.REMOTE_CONTENT.equals(workspace.getBranch())) {
            log.warn("Overriding source to run job using a remote configuration id: {}", configurationId);
            job.setOverrideSource(sourceTarGz);
        }

        job = jobCreationWriter.create(job);
        jobNotificationTrigger.notifyStatusChanged(job);
        log.info("Job Created");

        if(runsData.getData().getAttributes().get("target-addrs") != null) {
            log.info("Target Addresses {}", runsData.getData().getAttributes().get("target-addrs"));
            List<String> targetAddrs = (List<String>) runsData.getData().getAttributes().get("target-addrs");
            for(String target: targetAddrs){
                Address address = new Address();
                address.setName(target);
                address.setType(AddressType.TARGET);
                address.setJob(job);
                addressRepository.save(address);
            }
            log.info("Target Addresses Java List {}", targetAddrs);
        }

        if(runsData.getData().getAttributes().get("replace-addrs") != null) {
            log.info("Replace Addresses {}", runsData.getData().getAttributes().get("replace-addrs"));
            List<String> replaceAddres = (List<String>) runsData.getData().getAttributes().get("replace-addrs");
            for(String replace: replaceAddres){
                Address address = new Address();
                address.setName(replace);
                address.setType(AddressType.REPLACE);
                address.setJob(job);
                addressRepository.save(address);
            }
            log.info("Replace Addresses Java List {}", replaceAddres);
        }

        scheduleJobService.createJobContext(job);
        log.info("Job Context Created");
        return getRun(job.getId(), null, currentUser);
    }

    private String getTemplateName(String configurationId, boolean isDestroy) {
        // get run speculative if false get Terraform Plan/Apply else just Plan or
        // destroy
        Content content = contentRepository.getReferenceById(UUID.fromString(configurationId));
        if (isDestroy) {
            return "Terraform-Plan/Destroy-Cli";
        } else if (content.isSpeculative()) {
            return "Plan";
        } else {
            return "Terraform-Plan/Apply-Cli";
        }
    }

    RunsData getRun(int runId, String include, JwtAuthenticationToken currentUser) {
        log.info("Searching Run {}", runId);
        Job job = findJob(runId);
        if (job == null) {
            return null;
        }

        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Unauthenticated access denied");
        }
        if (job.getWorkspace() == null) {
            return null;
        }
        if (!validateUserViewWorkspace(job.getWorkspace(), currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view this run");
        }
            RunsData runsData = new RunsData();
            RunsModel runsModel = new RunsModel();
            runsModel.setId("run-" + runId);
            runsModel.setType("runs");
            runsModel.setAttributes(new HashMap<>());

            String planStatus = "running";

            switch (job.getStatus()) {
                case completed:
                    planStatus = "finished";
                    break;
                case pending:
                    // check if any step is in status pending else we need to return running
                    // check if workspace is not lock return running too
                    Optional<Step> optionalStep = stepRepository.findFirstByJobIdOrderByStepNumber(job.getId());
                    if (optionalStep.isPresent()) {
                        Step step = optionalStep.get();
                        if (step.getStatus().equals(JobStatus.pending)) {
                            planStatus = "pending";
                        } else {
                            planStatus = "running";
                        }
                    } else {
                        planStatus = "pending";
                    }
                    break;
                case running:
                case queue:
                    planStatus = "running";
                    break;
                case failed:
                    planStatus = "errored";
                    break;
                default:
                    planStatus = "unknown";
                    break;
            }

            runsModel.getAttributes().put("status", planStatus);
            runsModel.getAttributes().put("has-changes", job.isPlanChanges());
            runsModel.getAttributes().put("resource-additions", 1);
            runsModel.getAttributes().put("resource-changes", 1);
            runsModel.getAttributes().put("resource-destructions", 0);

            HashMap<String, Object> actions = new HashMap<>();
            actions.put("is-confirmable", true);
            actions.put("is-discardable", true);
            runsModel.getAttributes().put("actions", actions);

            HashMap<String, Object> permissions = new HashMap<>();
            boolean canApply = validateUserApproveJob(job.getWorkspace(), currentUser);
            permissions.put("can-apply", canApply);
            runsModel.getAttributes().put("permissions", permissions);

            runsData.setData(runsModel);
            Relationships relationships = new Relationships();
            PlanModel planModel = new PlanModel();
            planModel.setData(new Resource());
            planModel.getData().setType("plans");
            planModel.getData().setId(String.valueOf(runId));
            relationships.setPlan(planModel);

            ApplyModel applyModel = new ApplyModel();
            applyModel.setData(new Resource());
            applyModel.getData().setType("applies");
            applyModel.getData().setId(String.valueOf(runId));
            relationships.setApply(applyModel);

            io.terrakube.api.plugin.state.model.runs.WorkspaceModel workspaceModel = new io.terrakube.api.plugin.state.model.runs.WorkspaceModel();
            workspaceModel.setData(new Resource());
            workspaceModel.getData().setId(job.getWorkspace().getId().toString());
            workspaceModel.getData().setType("workspaces");
            relationships.setWorkspace(workspaceModel);

            RunEventsModel runEventsModel = new RunEventsModel();
            runEventsModel.setData(new ArrayList<Resource>());
            relationships.setRunEventsModel(runEventsModel);

            Set<String> includes = include != null
                    ? Arrays.stream(include.split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .collect(Collectors.toSet())
                    : Collections.emptySet();

            if (policyEvaluationRepository != null) {
                List<PolicyEvaluation> evaluations = policyEvaluationRepository.findByJob(job);
                if (evaluations != null && !evaluations.isEmpty()) {
                    PolicyChecksModel policyChecksModel = new PolicyChecksModel();
                    List<Resource> checkResources = new ArrayList<>();
                    for (PolicyEvaluation eval : evaluations) {
                        Resource checkResource = new Resource();
                        checkResource.setId(eval.getId().toString());
                        checkResource.setType("policy-checks");
                        checkResources.add(checkResource);
                    }
                    policyChecksModel.setData(checkResources);
                    relationships.setPolicyChecks(policyChecksModel);

                    if (includes.contains("policy-checks")) {
                        if (runsData.getIncluded() == null) {
                            runsData.setIncluded(new ArrayList<>());
                        }
                        for (PolicyEvaluation eval : evaluations) {
                            runsData.getIncluded().add(buildPolicyCheckModel(eval, currentUser));
                        }
                    }
                }
            }

            if (includes.contains("apply")) {
                if (runsData.getIncluded() == null) {
                    runsData.setIncluded(new ArrayList<>());
                }
                runsData.getIncluded().add(getApply(runId, currentUser).getData());
            }
            if (includes.contains("plan")) {
                if (runsData.getIncluded() == null) {
                    runsData.setIncluded(new ArrayList<>());
                }
                runsData.getIncluded().add(getPlan(runId, currentUser).getData());
            }

            log.info("Included: {}", include);
            // if(include != null && include.equals("workspace")){
            // runsData.setIncluded(new ArrayList());
            // runsData.getIncluded().add(getWorkspace(job.getOrganization().getName(),
            // job.getWorkspace().getName(), new HashMap<>()));
            // }

            runsData.getData().setRelationships(relationships);

            log.info("{}", runsData.toString());
            return runsData;
    }

    RunsDataList getRunsQueue(String organizationName, JwtAuthenticationToken currentUser) {
        Organization organization = organizationRepository.getOrganizationByName(organizationName);
        if (organization == null) {
            return null;
        }
        if (currentUser == null || (!validateUserIsMemberOrg(organization, currentUser)
                && !validateUserLimitedWorkspaceAccess(organization, currentUser))) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view runs queue for organization " + organizationName);
        }
        RunsDataList runsDataList = new RunsDataList();
        runsDataList.setData(new ArrayList<RunsModel>());
        List<Job> jobList = jobRepository.findAllByOrganizationNameAndStatusInOrderByIdAsc(
                organizationName,
                Arrays.asList(
                        JobStatus.pending,
                        JobStatus.running,
                        JobStatus.queue,
                        JobStatus.waitingApproval));

        Map<Integer, String> targets = runsQueueTargets(organizationName, jobList);
        Map<String, Integer> runsAhead = new HashMap<>();
        for (Job job : jobList) {
            if (!validateUserViewWorkspace(job.getWorkspace(), currentUser)) {
                continue;
            }
            Optional<RunsData> runsData = Optional.ofNullable(getRun(job.getId(), null, currentUser));
            if (runsData.isPresent()) {
                String queue = targets.getOrDefault(job.getId(), "");
                int ahead = runsAhead.merge(queue, 1, Integer::sum) - 1;
                log.info("Run Queue {} job {} ({} ahead)", queue, job.getId(), ahead);
                RunsModel runsModel = runsData.get().getData();
                runsModel.getAttributes().put("position-in-queue", cliQueuePosition(ahead));
                runsDataList.getData().add(runsModel);
            }
        }
        runsDataList.setCurrentPage(1);
        runsDataList.setTotalPages(1);
        return runsDataList;
    }

    // With per-target FIFO each executor has its own queue, so a run only waits for the runs ahead
    // of it that go to the same executor: the queue of each job, by id. Empty (one queue for every
    // run) with the flag off, or when the targets cannot be read, since the positions only feed the
    // CLI's progress output and must not fail the run.
    private Map<Integer, String> runsQueueTargets(String organizationName, List<Job> jobList) {
        if (reconciliationProperties == null || !reconciliationProperties.isPerTargetFifoEnabled()) {
            return Map.of();
        }
        try {
            return jobRepository.findExecutorTargets(jobList.stream().map(Job::getId).toList());
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn("Could not read the executor targets of the runs queue of {}, counting one queue: {}",
                    organizationName, e.getMessage());
            return Map.of();
        }
    }

    // The Terraform CLI (internal/cloud waitForRun) prints "Waiting for <position-in-queue minus the
    // organization capacity's running count> queued run(s)", as Terraform Cloud counts the running
    // runs in the queue position. getOrgCapacity reports the executor replicas as running, so the
    // position adds them back: the CLI then prints the number of runs ahead of this one in its
    // queue, and never a negative count. 0 means nothing is ahead ("Waiting for the plan to start").
    private int cliQueuePosition(int runsAhead) {
        return runsAhead == 0 ? 0 : runsAhead + executorCount;
    }

    RunsDataList getWorkspaceRuns(String workspaceId, JwtAuthenticationToken currentUser) {
        RunsDataList runsDataList = new RunsDataList();
        runsDataList.setData(new ArrayList<RunsModel>());
        Workspace workspace = findWorkspace(workspaceId);
        if (workspace == null) {
            return runsDataList;
        }
        if (currentUser == null || !validateUserViewWorkspace(workspace, currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view runs in workspace " + workspace.getName());
        }
        jobRepository.findAllByWorkspaceAndStatusInOrderByIdDesc(workspace, Arrays.asList(
                JobStatus.pending,
                JobStatus.running,
                JobStatus.queue,
                JobStatus.waitingApproval)).forEach(job -> {
            log.info("Run Workspace {} job {}", workspace.getName(), job.getId());
            Optional<RunsData> runsData = Optional.ofNullable(getRun(job.getId(), null, currentUser));
            runsData.ifPresent(data -> runsDataList.getData().add(data.getData()));
        });

        runsDataList.setCurrentPage(1);
        runsDataList.setTotalPages(1);
        return runsDataList;
    }

    /**
     * Same rule as approving the job through the API: policy results that still block it keep it waiting.
     */
    private void rejectIfPolicyBlocks(Job job) {
        if (policyApprovalGuard == null) {
            // A guard that is not there must not mean that nothing blocks the approval.
            log.error("PolicyApprovalGuard is not configured, refusing to approve job {}", job.getId());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Policy validation is not available, the run cannot be approved.");
        }
        Optional<String> blockingReason = policyApprovalGuard.blockingReason(job);
        if (blockingReason.isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, blockingReason.get());
        }
    }

    RunsData runApply(int runId, JwtAuthenticationToken currentUser) {

        Job job = jobRepository.getReferenceById(Integer.valueOf(runId));

        // The workspace of a deleted workspace reads as null: a clean refusal instead of a server error.
        if (job.getWorkspace() == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "The workspace of this run no longer exists");
        }

        // Authorize: user must have approve/apply permission for this workspace
        if (!validateUserApproveJob(job.getWorkspace(), currentUser)) {
            log.warn("User does not have permission to apply job {} in workspace {}", runId, job.getWorkspace().getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to apply runs in this workspace");
        }
        // Confirming a run that destroys is allowing the destroy.
        if (tclService.templateDestroys(job.getTemplateReference()) != TclService.Destroys.NO
                && !jobRunRights.canDestroy(new User(currentUser), job.getWorkspace())) {
            throw new org.springframework.security.access.AccessDeniedException(
                    JobRunRights.approveDestroyRefusal(job.getWorkspace()));
        }
        if (job.getStep() != null && !job.getStep().isEmpty()) {

            // We need to check if the run was only a plan
            // If the job status is completed and only a plan was executed
            // we need to add the apply so the job execution can continue
            List<Step> steps = job.getStep();
            if (job.getStatus().equals(JobStatus.completed) && steps.size() == 1
                    && steps.get(0).getStepNumber() == 100) {
                rejectIfPolicyBlocks(job);
                log.warn("Only a plan was executed, adding apply steps to job execution");
                Step approvalStep = new Step();
                approvalStep.setStatus(JobStatus.pending);
                approvalStep.setStepNumber(CLI_APPROVAL_STEP);
                approvalStep.setName("Approve Plan from Terraform CLI");
                approvalStep.setJob(job);
                approvalStep = stepRepository.save(approvalStep);
                log.warn("Approval Step {} added for job {}", approvalStep.getId(), job.getId());

                Step applyStep = new Step();
                applyStep.setStatus(JobStatus.pending);
                applyStep.setStepNumber(200);
                applyStep.setName("Terraform Apply from Terraform CLI");
                applyStep.setJob(job);
                applyStep = stepRepository.save(applyStep);
                log.warn("Apply Step {} added for job {}", applyStep.getId(), job.getId());

                Template cliTemplate = templateRepository.getByOrganizationNameAndName(job.getOrganization().getName(),
                        "Terraform-Plan/Apply-Cli");
                job.setTcl(cliTemplate.getTcl());
                jobApprovalService.recordApproval(job, currentUser);
                job.setStatus(JobStatus.pending);
                job = jobCreationWriter.activate(job);
                jobNotificationTrigger.notifyStatusChanged(job);
                log.warn("Update job {} to status PENDING to continue execution", job.getId());
            }

            for (Step step : job.getStep()) {
                if (step.getStepNumber() == CLI_APPROVAL_STEP) {
                    if (step.getStatus() == JobStatus.completed) {
                        break;
                    }
                    // The approval step exists from the start of the job, so without this a run that is
                    // still planning could be approved before any policy result is there to block it.
                    // A run that was already approved is left alone, so repeating the request stays harmless.
                    if (job.getApprovedAt() == null && job.getStatus() != JobStatus.waitingApproval) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, String.format(
                                "Job %d is %s and cannot be approved yet, wait for the plan and the policy checks to finish.",
                                job.getId(), job.getStatus()));
                    }
                    rejectIfPolicyBlocks(job);
                    if (job.getApprovedAt() == null) {
                        jobApprovalService.recordApproval(job, currentUser);
                    }
                    step.setStatus(JobStatus.completed);
                    step.setOutput(String.format("%s/tfoutput/v1/organization/%s/job/%s/step/%s", this.apiBaseUrl,
                            job.getOrganization().getId().toString(), job.getId(), step.getId()));
                    stepRepository.save(step);
                    job.setStatus(JobStatus.pending);
                    job = jobRepository.save(job);
                    jobNotificationTrigger.notifyStatusChanged(job);
                    try {
                        scheduleJobService.createJobContextNow(job);
                    } catch (SchedulerException e) {
                        throw new RuntimeException(e);
                    }
                    break;
                }
            }
        }
        return getRun(runId, null, currentUser);
    }

    RunsData runDiscard(int runId, JwtAuthenticationToken currentUser) {
        log.warn("Updating job status for discard: {}", runId);
        Job job = jobRepository.getReferenceById(Integer.valueOf(runId));

        // The workspace of a deleted workspace reads as null: a clean refusal instead of a server error.
        if (job.getWorkspace() == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "The workspace of this run no longer exists");
        }

        // Authorize: user must have approve/apply permission to discard/cancel a run
        if (currentUser == null || !validateUserApproveJob(job.getWorkspace(), currentUser)) {
            log.warn("User does not have permission to discard job {} in workspace {}", runId, job.getWorkspace().getName());
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to discard runs in this workspace");
        }

        // Only active jobs that still hold the queue can be discarded
        if (job.getStatus() == null || !job.getStatus().holdsTheQueue()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, String.format(
                    "Job %d is %s and cannot be discarded.",
                    job.getId(), job.getStatus()));
        }

        try {
            JobStatus before = job.getStatus();
            job.setStatus(JobStatus.cancelled);
            job = jobRepository.save(job);
            outcomes.afterWrite(job, before);
            jobNotificationTrigger.notifyStatusChanged(job);
            scheduleJobService.deleteJobContext(job.getId());
        } catch (ParseException | SchedulerException e) {
            log.error(e.getMessage());
        }
        return getRun(runId, null, currentUser);
    }

    PlanRunData getPlan(int planId, JwtAuthenticationToken currentUser) {
        Job job = findJob(planId);
        if (job == null) {
            return null;
        }
        if (currentUser == null || !validateUserViewWorkspace(job.getWorkspace(), currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view this plan");
        }
        PlanRunData plansData = new PlanRunData();
        PlanRunModel planRunModel = new PlanRunModel();
        planRunModel.setId(String.valueOf(planId));
        planRunModel.setType("plans");
        planRunModel.setAttributes(new HashMap<>());
        String planStatus = "pending";
        if (job.getStep() != null && !job.getStep().isEmpty()) {
            for (Step step : job.getStep()) {
                if (step.getStepNumber() == 100) {
                    switch (step.getStatus()) {
                        case pending:
                            planStatus = "pending";
                            break;
                        case queue:
                        case running:
                            planStatus = "running";
                            break;
                        case completed:
                            planStatus = "finished";
                            break;
                        case failed:
                            planStatus = "errored";
                            break;
                    }
                }
            }
        }

        // Terraform CLI approves as soon as its plan finishes. Keep it polling until
        // the scheduler has reached the approval gate that runApply requires.
        if ("finished".equals(planStatus) && job.getStatus() != JobStatus.waitingApproval
                && job.getStatus() != JobStatus.completed && job.getStatus() != JobStatus.noChanges
                && hasOutstandingCliApproval(job)) {
            planStatus = List.of(JobStatus.failed, JobStatus.cancelled, JobStatus.rejected).contains(job.getStatus())
                    ? "errored" : "running";
        }

        HashMap<String, Object> actions = new HashMap<>();
        actions.put("is-confirmable", true);
        actions.put("is-discardable", false);
        planRunModel.getAttributes().put("actions", actions);

        planRunModel.getAttributes().put("status", planStatus);
        String encryptedPlanId = buildLogCapabilityToken(planId);
        planRunModel.getAttributes().put("log-read-url",
                String.format("%s/remote/tfe/v2/plans/logs/%s", cliApiBaseUrl(), encryptedPlanId));
        plansData.setData(planRunModel);
        return plansData;
    }

    private boolean hasOutstandingCliApproval(Job job) {
        return job.isPlanChanges() && job.getStep().stream().anyMatch(step -> step.getStepNumber() == CLI_APPROVAL_STEP
                && step.getStatus() != JobStatus.completed);
    }

    private String buildLogCapabilityToken(int jobId) {
        if (logReadUrlExpiryMinutes > 0) {
            long issuedAt = System.currentTimeMillis();
            return encryptionService.encrypt(jobId + "|" + issuedAt);
        } else {
            return encryptionService.encrypt(String.valueOf(jobId));
        }
    }

    ApplyRunData getApply(int planId, JwtAuthenticationToken currentUser) {
        Job job = findJob(planId);
        if (job == null) {
            return null;
        }
        if (currentUser == null || !validateUserViewWorkspace(job.getWorkspace(), currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view this apply");
        }
        ApplyRunData applyRunData = new ApplyRunData();
        ApplyRunModel applyModel = new ApplyRunModel();
        applyModel.setId(String.valueOf(planId));
        applyModel.setType("applies");
        applyModel.setAttributes(new HashMap<>());
        String applyStatus = "pending";
        if (job.getStep() != null && !job.getStep().isEmpty()) {
            for (Step step : job.getStep()) {
                if (step.getStepNumber() == 200) {
                    switch (step.getStatus()) {
                        case pending:
                            applyStatus = "pending";
                            break;
                        case queue:
                        case running:
                            applyStatus = "running";
                            break;
                        case completed:
                            applyStatus = "finished";
                            break;
                        case failed:
                            applyStatus = "errored";
                            break;
                        case notExecuted:
                            if (job.getStatus() == JobStatus.rejected) {
                                applyStatus = "canceled";
                            }
                            break;
                    }
                }
            }
        }
        applyModel.getAttributes().put("status", applyStatus);
        String encryptedPlanId = buildLogCapabilityToken(planId);
        applyModel.getAttributes().put("log-read-url",
                String.format("%s/remote/tfe/v2/applies/logs/%s", cliApiBaseUrl(), encryptedPlanId));

        applyRunData.setData(applyModel);
        return applyRunData;
    }

    byte[] getPlanLogs(String planId, int offset, int limit) {
        return getStepLogs(planId, 100, offset, limit);
    }

    byte[] getApplyLogs(String applyId, int offset, int limit) {
        return getStepLogs(applyId, 200, offset, limit);
    }

    private byte[] getStepLogs(String encryptedJobId, int stepNumber, int offset, int limit) {
        if (offset < 0 || limit <= 0) {
            return new byte[0];
        }
        String decrypted;
        try {
            decrypted = encryptionService.decrypt(encryptedJobId);
        } catch (Exception e) {
            log.warn("Failed to decrypt log token: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid log token");
        }
        String[] parts = decrypted.split("\\|");
        int parsedJobId;
        Long issuedAt = null;
        try {
            parsedJobId = Integer.parseInt(parts[0]);
            if (parts.length >= 2) {
                issuedAt = Long.parseLong(parts[1]);
            }
        } catch (NumberFormatException e) {
            log.warn("Invalid log token payload");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid log token");
        }
        log.info("Searching logs for job {} stepNumber {}", parsedJobId, stepNumber);
        Optional<Job> job = jobRepository.findById(parsedJobId);
        if (job.isEmpty()) {
            log.warn("No logs found for job {}", parsedJobId);
            return new byte[0];
        }
        if (issuedAt != null && logReadUrlExpiryMinutes > 0) {
            Job jobEntity = job.get();
            JobStatus jobStatus = jobEntity.getStatus();
            boolean jobStillActive = jobStatus != null && jobStatus.holdsTheQueue();
            if (!jobStillActive) {
                long lastUpdatedAt = jobEntity.getUpdatedDate() != null ? jobEntity.getUpdatedDate().getTime() : issuedAt;
                long windowAnchor = Math.max(lastUpdatedAt, issuedAt);
                long windowMillis = TimeUnit.MINUTES.toMillis(logReadUrlExpiryMinutes);
                if (System.currentTimeMillis() > windowAnchor + windowMillis) {
                    log.warn("Log read URL has expired for job {}", parsedJobId);
                    throw new ResponseStatusException(HttpStatus.GONE, "Log read URL has expired");
                }
            }
        }

        if (job.get().getStep() == null || job.get().getStep().isEmpty()) {
            return new byte[0];
        }

        for (Step step : job.get().getStep()) {
            if (step.getStepNumber() == stepNumber) {
                log.debug("Checking logs for step: {}", step.getId());
                if (step.getStatus() == JobStatus.failed && step.getDispatchError() != null) {
                    return dispatchLogPage(stepNumber, step.getDispatchError(), offset, limit);
                }
                byte[] suffix = preApprovalDispatchDiagnostic(job.get(), step);
                try {
                    TextStringBuilder logsOutput = new TextStringBuilder();
                    @SuppressWarnings("unchecked")
                    List<MapRecord<String, String, String>> messages = redisTemplate.opsForStream()
                            .read(StreamOffset.fromStart(String.valueOf(job.get().getId())));

                    if (messages != null) {
                        for (MapRecord<String, String, String> mapRecord : messages) {
                            Map<String, String> streamData = (Map<String, String>) mapRecord.getValue();
                            if (streamData.get("stepId") == null || step.getId().toString().equals(streamData.get("stepId"))) {
                                logsOutput.appendln(streamData.get("output"));
                            }
                        }
                    }

                    if (logsOutput.length() > 0) {
                        byte[] liveBytes = logsOutput.toString().getBytes(StandardCharsets.UTF_8);
                        return logPageWithSuffix(liveBytes, suffix, offset, limit);
                    }
                } catch (Exception ex) {
                    log.warn("Could not read live logs for job {} step {}: {}", parsedJobId, step.getId(), ex.getMessage());
                }
                if (step.getStatus() == null || !step.getStatus().isTerminal()) {
                    return new byte[0];
                }

                byte[] fallback = suffix.length == 0 ? earlierDispatchDiagnostic(job.get(), step, offset, limit)
                        : sliceBytes(suffix, offset, limit);
                if (job.get().getOrganization() == null) {
                    return fallback;
                }
                return readPersistedStepLogs(job.get().getOrganization().getId().toString(),
                        String.valueOf(parsedJobId), step.getId().toString(), offset, limit, fallback, suffix);
            }
        }
        return new byte[0];
    }

    // Terraform reads only the plan log if dispatch fails before approval.
    private byte[] preApprovalDispatchDiagnostic(Job job, Step step) {
        if (step.getStepNumber() != 100 || step.getStatus() != JobStatus.completed
                || job.getStatus() != JobStatus.failed || !hasOutstandingCliApproval(job)) {
            return new byte[0];
        }
        return job.getStep().stream()
                .filter(s -> s.getStepNumber() > step.getStepNumber() && s.getStepNumber() < CLI_APPROVAL_STEP
                        && s.getDispatchError() != null)
                .min(Comparator.comparingInt(Step::getStepNumber))
                .map(s -> ("\nStep " + s.getStepNumber() + ": " + s.getDispatchError() + "\n").getBytes(StandardCharsets.UTF_8))
                .orElseGet(() -> new byte[0]);
    }

    // The CLI requests plan/apply logs even when an earlier template step prevented that phase from starting.
    private byte[] earlierDispatchDiagnostic(Job job, Step requestedStep, int offset, int limit) {
        if (requestedStep.getStatus() != JobStatus.failed) {
            return new byte[0];
        }
        return job.getStep().stream()
                .filter(step -> step.getStatus() == JobStatus.failed && step.getDispatchError() != null
                        && step.getStepNumber() < requestedStep.getStepNumber())
                .max(Comparator.comparingInt(Step::getStepNumber))
                .map(step -> "Step " + step.getStepNumber() + ": " + step.getDispatchError())
                .map(message -> dispatchLogPage(requestedStep.getStepNumber(), message, offset, limit))
                .orElseGet(() -> new byte[0]);
    }

    private byte[] dispatchLogPage(int stepNumber, String message, int offset, int limit) {
        // Terraform skips three header lines when rendering apply logs, even if dispatch failed before startup.
        String header = stepNumber == 200 ? "\n\n\n" : "";
        return sliceBytes((header + message + "\n").getBytes(StandardCharsets.UTF_8), offset, limit);
    }

    private byte[] readPersistedStepLogs(String organizationId, String jobId, String stepId, int offset, int limit, byte[] fallback, byte[] suffix) {
        if (stepLogService != null) {
            StepLogService.StepLog stepLog;
            try {
                stepLog = stepLogService.resolve(organizationId, jobId, stepId);
            } catch (Exception e) {
                log.warn("Could not locate archived logs for job {} step {}: {}", jobId, stepId, e.getMessage());
                return fallback;
            }
            try {
                if (!stepLog.isExists() || stepLog.getContentLength() == 0) {
                    return fallback;
                }
                if (stepLog.getBody() != null) {
                    return logPageWithSuffix(stepLog.getBody(), suffix, offset, limit);
                }
                long contentLength = stepLog.getContentLength();
                if (contentLength >= 0 && offset >= contentLength) {
                    return sliceBytes(suffix, (int) (offset - contentLength), limit);
                }
                if (contentLength < 0 && suffix.length > 0) {
                    try (StepOutputStream out = stepLogService.openStream(organizationId, jobId, stepId, null, stepLog.isIncomplete())) {
                        return streamPageWithSuffix(out.getContent(), suffix, offset, limit);
                    }
                }
                long rangeEnd = (long) offset + limit - 1;
                if (contentLength >= 0) {
                    rangeEnd = Math.min(rangeEnd, contentLength - 1);
                }
                ByteRange range = ByteRange.parse("bytes=" + offset + "-" + rangeEnd).orElse(null);
                try (StepOutputStream out = stepLogService.openStream(organizationId, jobId, stepId, range, stepLog.isIncomplete())) {
                    if (out != null && out.isExists() && out.getContent() != null) {
                        byte[] page = StreamUtils.copyToByteArray(out.getContent());
                        return appendSuffix(page, contentLength, suffix, offset, limit);
                    }
                }
                return new byte[0];
            } catch (Exception e) {
                log.warn("Could not read persisted logs via stepLogService for job {} step {}: {}", jobId, stepId, e.getMessage());
                return new byte[0];
            }
        }

        if (storageTypeService != null) {
            try {
                long rangeEnd = (long) offset + limit - 1;
                ByteRange range = suffix.length == 0 ? ByteRange.parse("bytes=" + offset + "-" + rangeEnd).orElse(null) : null;
                try (StepOutputStream out = storageTypeService.getStepOutputStream(organizationId, jobId, stepId, range)) {
                    if (out != null && out.isExists() && out.getContent() != null) {
                        return suffix.length == 0 ? StreamUtils.copyToByteArray(out.getContent())
                                : streamPageWithSuffix(out.getContent(), suffix, offset, limit);
                    }
                }
                byte[] fullOutput = storageTypeService.getStepOutput(organizationId, jobId, stepId);
                if (fullOutput != null && fullOutput.length > 0) {
                    return logPageWithSuffix(fullOutput, suffix, offset, limit);
                }
            } catch (Exception e) {
                log.warn("Could not read persisted logs via storageTypeService for job {} step {}: {}", jobId, stepId, e.getMessage());
            }
        }

        return fallback;
    }

    private byte[] logPageWithSuffix(byte[] body, byte[] suffix, int offset, int limit) {
        return appendSuffix(sliceBytes(body, offset, limit), body.length, suffix, offset, limit);
    }

    private byte[] appendSuffix(byte[] page, long bodyLength, byte[] suffix, int offset, int limit) {
        if (suffix.length == 0 || page.length >= limit || (long) offset + page.length < bodyLength) {
            return page;
        }
        int start = (int) Math.max(0L, offset - bodyLength);
        byte[] tail = sliceBytes(suffix, start, limit - page.length);
        byte[] result = Arrays.copyOf(page, page.length + tail.length);
        System.arraycopy(tail, 0, result, page.length, tail.length);
        return result;
    }

    // With no object length, read a page of the combined streams without buffering the whole archive.
    private byte[] streamPageWithSuffix(InputStream body, byte[] suffix, int offset, int limit) throws IOException {
        try (InputStream combined = new SequenceInputStream(body, new ByteArrayInputStream(suffix))) {
            combined.skipNBytes(offset);
            return combined.readNBytes(limit);
        } catch (EOFException e) {
            return new byte[0];
        }
    }

    private byte[] sliceBytes(byte[] bytes, int offset, int limit) {
        if (bytes == null || offset < 0 || limit <= 0 || offset >= bytes.length) {
            return new byte[0];
        }
        int endIndex = offset + Math.min(bytes.length - offset, limit);
        return Arrays.copyOfRange(bytes, offset, endIndex);
    }

    StateOutputs getCurrentOutputs(String workspaceId, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Unauthenticated access denied");
        }
        StateOutputs stateOutputs = new StateOutputs();
        stateOutputs.setData(new ArrayList());
        try {
            Optional<Workspace> searchWorkspace = workspaceRepository.findById(UUID.fromString(workspaceId));
            if (searchWorkspace.isPresent()) {
                Workspace workspace = searchWorkspace.get();
                authorizeStateRead(workspace, currentUser);
                readCurrentStateOutputs(workspace).forEach((mapKey, mapValue) -> {
                    log.info("Processing Key output: {}", mapKey);
                    stateOutputs.getData().add(toStateVersionOutput(workspace, mapKey, mapValue));
                });
            }
        } catch (StorageUnavailableException ex) {
            // Same reasoning as getCurrentWorkspaceState: a transient storage failure must not
            // look like "this workspace has no outputs" to a real Terraform CLI client (#3671).
            throw ex;
        } catch (org.springframework.security.access.AccessDeniedException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error(ex.getMessage());
        }

        return stateOutputs;
    }

    /**
     * Reads a single output of the workspace's current state, which is how the Terraform and
     * OpenTofu cloud backends fetch the value of every sensitive output listed by
     * {@link #getCurrentOutputs(String, JwtAuthenticationToken)} (#3925).
     *
     * @return the output, or {@code null} when the id, the workspace or the output is unknown
     */
    StateOutput getStateVersionOutput(String outputId, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Unauthenticated access denied");
        }
        String[] workspaceIdAndName = parseStateVersionOutputId(outputId);
        if (workspaceIdAndName == null) {
            return null;
        }
        Workspace workspace = findWorkspace(workspaceIdAndName[0]);
        if (workspace == null) {
            return null;
        }
        authorizeStateRead(workspace, currentUser);

        Map<String, Map<String, Object>> outputs;
        try {
            outputs = readCurrentStateOutputs(workspace);
        } catch (StorageUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("Could not read the outputs of workspace {}: {}", workspace.getId(), ex.getMessage());
            return null;
        }

        String outputName = workspaceIdAndName[1];
        Map<String, Object> output = outputs.get(outputName);
        if (output == null) {
            return null;
        }
        StateOutput stateOutput = new StateOutput();
        stateOutput.setData(toStateVersionOutput(workspace, outputName, output));
        return stateOutput;
    }

    private Map<String, Map<String, Object>> readCurrentStateOutputs(Workspace workspace) throws JsonProcessingException {
        byte[] currentState = storageTypeService
                .getCurrentTerraformState(workspace.getOrganization().getId().toString(), workspace.getId().toString());
        String state = new String(currentState, StandardCharsets.UTF_8);
        TerraformState terraformState = objectMapper.readValue(state, TerraformState.class);
        return terraformState.getOutputs() != null ? terraformState.getOutputs() : Map.of();
    }

    private OutputData toStateVersionOutput(Workspace workspace, String name, Map<String, Object> output) {
        OutputData outputData = new OutputData();
        outputData.setId(stateVersionOutputId(workspace.getId().toString(), name));
        outputData.setType("state-version-outputs");
        outputData.setAttributes(new HashMap());
        outputData.getAttributes().put("name", name);

        outputData.getAttributes().put("value", output.get("value"));

        if (output.get("sensitive") != null)
            outputData.getAttributes().put("sensitive", output.get("sensitive"));
        else
            outputData.getAttributes().put("sensitive", false);

        // The state keeps the output type in cty's JSON form: a primitive type name such as
        // "string", "number" or "bool", or a list such as ["list","string"] for complex types.
        // The CLI decodes the value with detailed-type, so it must carry that type unchanged.
        Object outputType = output.get("type");
        outputData.getAttributes().put("type", outputType instanceof String ? "string" : "object");
        outputData.getAttributes().put("detailed-type", outputType);
        return outputData;
    }

    /**
     * Output ids identify an output by its workspace and name, so they stay valid for as long as
     * the output exists and can be resolved without storing them. They only use the characters
     * go-tfe accepts in an id ({@code [a-zA-Z0-9._-]}), whatever the output name contains.
     */
    static String stateVersionOutputId(String workspaceId, String outputName) {
        String key = workspaceId + ":" + outputName;
        return STATE_VERSION_OUTPUT_ID_PREFIX
                + Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @return the workspace id and the output name encoded in the id, or {@code null} when the id
     * was not built by {@link #stateVersionOutputId(String, String)}
     */
    static String[] parseStateVersionOutputId(String outputId) {
        if (outputId == null || !outputId.startsWith(STATE_VERSION_OUTPUT_ID_PREFIX)) {
            return null;
        }
        String key;
        try {
            key = new String(Base64.getUrlDecoder().decode(outputId.substring(STATE_VERSION_OUTPUT_ID_PREFIX.length())),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
        int separator = key.indexOf(':');
        if (separator <= 0 || separator == key.length() - 1) {
            return null;
        }
        return new String[] { key.substring(0, separator), key.substring(separator + 1) };
    }

    public ProjectList searchOrganizationProjects(String organizationName, JwtAuthenticationToken currentUser){
        Organization organization = organizationRepository.getOrganizationByName(organizationName);

        // An internal token counts as a member of the organization of its job so that it can read that
        // organization and its own workspace. It does not list the projects of the organization.
        if (currentUser == null
                || InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return null;
        }

        if (organization != null && (validateUserIsMemberOrg(organization, currentUser) || validateUserLimitedWorkspaceAccess(organization, currentUser))) {
            log.info("Searching projects for organization {}", organizationName);
            ProjectList projectList = new ProjectList();
            projectList.setData(new ArrayList());
            organization.getProject().forEach(project -> {
                ProjectModel projectData = new ProjectModel();
                projectData.setId(project.getId().toString());
                projectData.setType("projects");
                projectData.setAttributes(new HashMap<>());
                projectData.getAttributes().put("name", project.getName());
                projectData.setRelationships(new io.terrakube.api.plugin.state.model.project.Relationships());
                projectData.getRelationships().setOrganization(new io.terrakube.api.plugin.state.model.project.OrganizationModel());
                Resource organizationResource = new Resource();
                organizationResource.setId(organization.getId().toString());
                organizationResource.setType("organizations");
                projectData.getRelationships().getOrganization().setData(organizationResource);
                projectList.getData().add(projectData);
            });
            return projectList;
        } else {
            return null;
        }
    }

    public ProjectData createOrganizationProject(String organizationName, ProjectData projectData, JwtAuthenticationToken currentUser){
        Organization organization = organizationRepository.getOrganizationByName(organizationName);

        // An internal token counts as a member of the organization of its job so that it can read it. It
        // creates nothing there.
        if (currentUser == null
                || InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return null;
        }

        if (organization != null && (validateUserIsMemberOrg(organization, currentUser) || validateUserLimitedWorkspaceAccess(organization, currentUser))) {
            String projectName = (projectData != null && projectData.getData() != null)
                    ? extractNameAttribute(projectData.getData().getAttributes())
                    : null;
            ResourceNameValidator.validateProjectName(projectName).ifPresent(error -> {
                throw new IllegalArgumentException(error);
            });

            Project project = new Project();
            project.setName(projectName);
            project.setOrganization(organization);
            project = projectRepository.save(project);
            projectData.getData().setId(project.getId().toString());

            return projectData;
        } else {
            return null;
        }
    }

    public PolicyCheckModel buildPolicyCheckModel(PolicyEvaluation evaluation, JwtAuthenticationToken currentUser) {
        PolicyCheckModel model = new PolicyCheckModel();
        model.setId(evaluation.getId().toString());
        model.setType("policy-checks");

        Map<String, Object> attributes = new HashMap<>();
        attributes.put("scope", "workspace");

        String status;
        if (evaluation.getHardMandatoryViolations() > 0) {
            status = "hard_failed";
        } else if (evaluation.getSoftMandatoryViolations() > 0) {
            if (evaluation.getOverride() != null) {
                status = "overridden";
            } else {
                status = "soft_failed";
            }
        } else if (evaluation.getStatus() == PolicyEvaluationStatus.FAILED) {
            status = "errored";
        } else {
            status = "passed";
        }
        attributes.put("status", status);

        boolean isOverridable = evaluation.getHardMandatoryViolations() == 0 && evaluation.getSoftMandatoryViolations() > 0;
        attributes.put("actions", Map.of("is-overridable", isOverridable));

        boolean canOverride = isOverridable && validateUserCanOverridePolicy(evaluation, currentUser);
        attributes.put("permissions", Map.of("can-override", canOverride));

        Map<String, Object> result = new HashMap<>();
        result.put("passed", evaluation.getPassedRules());
        result.put("hard-failed", evaluation.getHardMandatoryViolations());
        result.put("soft-failed", evaluation.getSoftMandatoryViolations());
        result.put("advisory-failed", evaluation.getWarningRules());
        result.put("total-failed", evaluation.getHardMandatoryViolations() + evaluation.getSoftMandatoryViolations());
        result.put("duration", 100);
        result.put("result", evaluation.getHardMandatoryViolations() == 0 && (evaluation.getSoftMandatoryViolations() == 0 || evaluation.getOverride() != null));
        attributes.put("result", result);

        Map<String, Object> timestamps = new HashMap<>();
        Date created = evaluation.getCreatedDate() != null ? evaluation.getCreatedDate() : new Date();
        if ("passed".equals(status)) {
            timestamps.put("passed-at", created);
        } else if ("hard_failed".equals(status)) {
            timestamps.put("hard-failed-at", created);
        } else if ("soft_failed".equals(status)) {
            timestamps.put("soft-failed-at", created);
        } else if ("overridden".equals(status) && evaluation.getOverride() != null) {
            timestamps.put("soft-failed-at", created);
            timestamps.put("overridden-at", evaluation.getOverride().getOverriddenAt());
        }
        attributes.put("status-timestamps", timestamps);

        model.setAttributes(attributes);

        Map<String, Object> relationships = new HashMap<>();
        if (evaluation.getJob() != null) {
            Map<String, Object> runRelation = new HashMap<>();
            Resource runResource = new Resource();
            runResource.setId(String.valueOf(evaluation.getJob().getId()));
            runResource.setType("runs");
            runRelation.put("data", runResource);
            relationships.put("run", runRelation);
        }
        model.setRelationships(relationships);

        return model;
    }

    public boolean validateUserCanOverridePolicy(PolicyEvaluation evaluation, JwtAuthenticationToken currentUser) {
        if (currentUser == null) {
            return false;
        }
        if (InternalTokenClassifier.classify(currentUser.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        Job job = evaluation.getJob();
        if (job == null || job.getOrganization() == null) {
            return false;
        }

        Organization org = job.getOrganization();
        List<String> userGroups = teamTokenService.getCurrentGroups(currentUser);

        // Check if there is an overrideTeam configured on any violated PolicySet
        if (policySetRepository != null) {
            List<PolicySet> policySets = policySetRepository.findByOrganization(org);
            for (PolicySet ps : policySets) {
                if (ps.getOverrideTeam() != null && !ps.getOverrideTeam().isBlank()) {
                    if (userGroups != null && userGroups.contains(ps.getOverrideTeam())) {
                        return true;
                    }
                }
            }
        }

        // If user is Org Admin, they can override
        if (org.getTeam() != null && validateUserManageWorkspace(org, currentUser)) {
            return true;
        }

        return false;
    }

    public boolean canViewPolicyCheck(PolicyEvaluation eval, JwtAuthenticationToken currentUser) {
        if (currentUser == null || eval == null) {
            return false;
        }
        if (eval.getJob() != null && eval.getJob().getWorkspace() != null
                && validateUserViewWorkspace(eval.getJob().getWorkspace(), currentUser)) {
            return true;
        }
        return validateUserCanOverridePolicy(eval, currentUser);
    }

    public PolicyCheckList getRunPolicyChecks(int runId, JwtAuthenticationToken currentUser) {
        Job job = findJob(runId);
        if (job == null) {
            return null;
        }
        if (currentUser == null || (job.getWorkspace() != null && !validateUserViewWorkspace(job.getWorkspace(), currentUser))) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view policy checks for this run");
        }
        PolicyCheckList list = new PolicyCheckList();
        list.setData(new ArrayList<>());

        if (policyEvaluationRepository != null) {
            List<PolicyEvaluation> evaluations = policyEvaluationRepository.findByJob(job);
            if (evaluations != null) {
                for (PolicyEvaluation eval : evaluations) {
                    list.getData().add(buildPolicyCheckModel(eval, currentUser));
                }
            }
        }
        return list;
    }

    public PolicyCheckData getPolicyCheck(UUID policyCheckId, JwtAuthenticationToken currentUser) {
        if (policyEvaluationRepository == null) {
            return null;
        }
        Optional<PolicyEvaluation> evalOpt = policyEvaluationRepository.findById(policyCheckId);
        if (evalOpt.isEmpty()) {
            return null;
        }
        PolicyEvaluation eval = evalOpt.get();
        if (!canViewPolicyCheck(eval, currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view this policy check");
        }
        PolicyCheckData data = new PolicyCheckData();
        data.setData(buildPolicyCheckModel(eval, currentUser));
        return data;
    }

    public String getPolicyCheckOutput(UUID policyCheckId, JwtAuthenticationToken currentUser) {
        if (policyEvaluationRepository == null) {
            return "Policy evaluation engine not available.\n";
        }
        Optional<PolicyEvaluation> evalOpt = policyEvaluationRepository.findById(policyCheckId);
        if (evalOpt.isEmpty()) {
            return "Policy evaluation not found.\n";
        }
        PolicyEvaluation eval = evalOpt.get();
        if (!canViewPolicyCheck(eval, currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "User does not have permission to view output for this policy check");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("\n------------------------------------------------------------------------\n");
        sb.append("\uD83D\uDEE1\uFE0F  TERRAKUBE POLICY GUARDRAILS (OPA)\n");
        sb.append("------------------------------------------------------------------------\n");

        if (eval.getPassedRules() > 0) {
            sb.append(String.format("[PASSED]   %d policy rule(s) passed\n", eval.getPassedRules()));
        }
        if (eval.getWarningRules() > 0) {
            sb.append(String.format("[ADVISORY] %d advisory warning(s) detected\n", eval.getWarningRules()));
        }
        if (eval.getSoftMandatoryViolations() > 0) {
            if (eval.getOverride() != null) {
                sb.append(String.format("[OVERRIDDEN] %d soft mandatory violation(s) overridden by %s\n",
                        eval.getSoftMandatoryViolations(), eval.getOverride().getOverriddenBy()));
                sb.append(String.format("             Justification: %s\n", eval.getOverride().getJustification()));
            } else {
                sb.append(String.format("[WARNING]  %d soft mandatory violation(s) requiring override approval\n",
                        eval.getSoftMandatoryViolations()));
            }
        }
        if (eval.getHardMandatoryViolations() > 0) {
            sb.append(String.format("[FAILED]   %d hard mandatory violation(s) blocking execution\n",
                    eval.getHardMandatoryViolations()));
        }

        sb.append("------------------------------------------------------------------------\n");
        sb.append(String.format("Policy Check Summary: %d Passed, %d Advisory, %d Soft-Mandatory, %d Hard-Mandatory\n",
                eval.getPassedRules(), eval.getWarningRules(), eval.getSoftMandatoryViolations(), eval.getHardMandatoryViolations()));

        if (eval.getHardMandatoryViolations() > 0) {
            sb.append("Overall Status: FAILED (Execution Halted)\n");
        } else if (eval.getSoftMandatoryViolations() > 0 && eval.getOverride() == null) {
            sb.append("Overall Status: REQUIRES OVERRIDE APPROVAL\n");
        } else if (eval.getOverride() != null) {
            sb.append("Overall Status: OVERRIDDEN (Approved)\n");
        } else {
            sb.append("Overall Status: PASSED\n");
        }
        sb.append("------------------------------------------------------------------------\n\n");

        return sb.toString();
    }

    public PolicyCheckData overridePolicyCheck(UUID policyCheckId, String justification, JwtAuthenticationToken currentUser) {
        if (policyEvaluationRepository == null) {
            throw new IllegalStateException("Policy evaluation engine not available.");
        }
        PolicyEvaluation evaluation = policyEvaluationRepository.findById(policyCheckId)
                .orElseThrow(() -> new IllegalArgumentException("Policy evaluation not found: " + policyCheckId));

        if (evaluation.getHardMandatoryViolations() > 0) {
            throw new IllegalArgumentException("Cannot override policy check with hard-mandatory violations.");
        }
        if (evaluation.getSoftMandatoryViolations() == 0) {
            throw new IllegalArgumentException("Policy check has no soft-mandatory violations to override.");
        }

        if (!validateUserCanOverridePolicy(evaluation, currentUser)) {
            throw new org.springframework.security.access.AccessDeniedException("User is not authorized to override this policy check.");
        }

        String username = "cli-user";
        if (currentUser != null) {
            if (currentUser.getTokenAttributes().containsKey("email")) {
                username = (String) currentUser.getTokenAttributes().get("email");
            } else if (currentUser.getTokenAttributes().containsKey("preferred_username")) {
                username = (String) currentUser.getTokenAttributes().get("preferred_username");
            } else {
                username = currentUser.getName();
            }
        }

        PolicyOverride override = new PolicyOverride();
        override.setEvaluation(evaluation);
        override.setOverriddenBy(username);
        override.setOverriddenAt(new Date());
        override.setJustification(justification != null && !justification.isBlank() ? justification : "Overridden via CLI");

        if (policyOverrideRepository != null) {
            policyOverrideRepository.save(override);
        }
        evaluation.setOverride(override);
        evaluation.setStatus(PolicyEvaluationStatus.PASSED);
        policyEvaluationRepository.save(evaluation);

        log.info("Policy check {} successfully overridden by {}", policyCheckId, username);

        PolicyCheckData data = new PolicyCheckData();
        data.setData(buildPolicyCheckModel(evaluation, currentUser));
        return data;
    }
}
