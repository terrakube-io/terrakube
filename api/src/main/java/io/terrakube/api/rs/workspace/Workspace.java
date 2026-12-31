package io.terrakube.api.rs.workspace;

import com.yahoo.elide.annotation.*;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.collection.Reference;
import io.terrakube.api.rs.hooks.webhook.WebhookOwnershipGuard;
import io.terrakube.api.rs.hooks.workspace.WorkspaceDriftScheduleHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManageHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceAgentAssignmentHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceAgentInheritanceHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceExecutionModeHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceOrganizationChangeHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceProjectDefaultsHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceProjectTagHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceUnlockHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceDriftConfigValidationHook;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.content.Content;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.parameters.Variable;
import io.terrakube.api.rs.workspace.schedule.Schedule;
import io.terrakube.api.rs.workspace.tag.WorkspaceTag;
import io.terrakube.api.rs.workspace.trigger.WorkspaceRunTrigger;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.SQLRestriction;

import java.math.BigDecimal;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

// The executor daemon reads the workspace of its job through "workspace read filter" (WorkspaceReadFilter).
@ReadPermission(expression = "user is a superuser OR workspace read filter OR user is a registry service")
@CreatePermission(expression = "team manage workspace OR team project limited create workspace")
@UpdatePermission(expression = "team manage workspace OR team project limited manage workspace OR team limited manage workspace")
@DeletePermission(expression = "team manage workspace")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceProjectDefaultsHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceAgentAssignmentHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceProjectTagHook.class)
// Elide silently truncates un-paged collections to 500 rows, and clients cannot opt into page[...] because the
// read permission above is evaluated in memory (Elide rejects it with "Cannot paginate workspace"). Raise the
// implicit ceiling to Elide's maximum so organizations with more than 500 workspaces list completely.
@Paginate(defaultPageSize = 10000, maxPageSize = 10000)
@Include(description = "A Terraform or OpenTofu configuration and its execution settings and state.")
@Getter
@Setter
@Entity(name = "workspace")
@DynamicUpdate
@SQLRestriction(value = "deleted = false")
public class Workspace extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Size(max = 128, message = "Workspace name must be 128 characters or fewer")
    @Column(name = "name")
    private String name;

    @Column(name = "description")
    private String description;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Column(name = "source")
    private String source;

    @Column(name = "branch")
    private String branch;

    @Column(name = "folder")
    private String folder;

    @Enumerated(EnumType.STRING)
    @Column(name = "last_job_status")
    private JobStatus lastJobStatus = JobStatus.NeverExecuted;

    @Column(name = "last_job_date")
    private Date lastJobDate;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceUnlockHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceUnlockHook.class)
    @Column(name = "locked")
    private boolean locked;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
    @Column(name = "deleted")
    private boolean deleted;

    @Column(name = "allow_remote_apply")
    private boolean allowRemoteApply = false;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Column(name = "global_remote_state")
    private boolean globalRemoteState = true;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Column(name = "project_remote_state", nullable = false)
    private boolean projectRemoteState;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Column(name = "shared_ids")
    private String sharedIds;

    @Column(name = "default_template")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    private String defaultTemplate;

    /**
     * When on, a job created through the API or the Terraform CLI may only change infrastructure from the
     * workspace branch. Plan-only templates can still run on any branch. Organization-level workspace
     * managers control it, so a limited manager cannot switch the guard off.
     */
    @UpdatePermission(expression = "user is a superuser OR team manage workspace")
    @Column(name = "restrict_apply_to_configured_branch", nullable = false)
    private boolean restrictApplyToConfiguredBranch = false;

    // Opt-in: starting an apply that has no approval step in front of it needs the right to approve.
    @UpdatePermission(expression = "user is a superuser OR team manage workspace")
    @Column(name = "require_approve_to_apply", nullable = false)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    private boolean requireApproveToApply = false;

    @Column(name = "lock_description")
    private String lockDescription;

    @Column(name = "iac_type")
    private String iacType = "terraform";

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @Column(name = "module_ssh_key")
    private String moduleSshKey;

    @Column(name = "terraform_version")
    private String terraformVersion;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceExecutionModeHook.class)
    @Column(name = "execution_mode")
    @Enumerated(EnumType.STRING)
    private ExecutionMode executionMode;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceExecutionModeHook.class)
    @Column(name = "inherit_execution_mode", nullable = false)
    private boolean inheritExecutionMode;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceAgentInheritanceHook.class)
    @Column(name = "inherit_agent", nullable = false)
    private boolean inheritAgent;

    @Transient
    @ComputedAttribute
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    public ExecutionMode getEffectiveExecutionMode() {
        return ExecutionSettings.mode(this);
    }

    @Transient
    @ComputedAttribute
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    public String getEffectiveAgentId() {
        Agent effectiveAgent = ExecutionSettings.agent(this);
        return effectiveAgent == null || effectiveAgent.getId() == null ? null : effectiveAgent.getId().toString();
    }

    // The drift columns are written only by WorkspaceRepository.updateDrift. An entity save never writes them, so a
    // workspace loaded before a check was recorded cannot write the old values back when it is saved later.

    // "drifted" or "clean" from the last drift check (a scheduled plan-only run), null when never checked.
    // Written by DriftCheckService.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_status", insertable = false, updatable = false)
    private String driftStatus;

    // When the current drift was first seen. Null while clean or never checked.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_first_seen", insertable = false, updatable = false)
    private Date driftFirstSeen;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_last_checked", insertable = false, updatable = false)
    private Date driftLastChecked;

    // The run of the last check.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_job_id", insertable = false, updatable = false)
    private Integer driftJobId;

    // Opt-in drift detection configuration (writable by workspace managers; auto-remediate restricted to full org managers).
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
    @Column(name = "drift_detection_enabled", nullable = false)
    private boolean driftDetectionEnabled = false;

    @NotNull
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
    @Column(name = "drift_schedule_mode", nullable = false)
    @Enumerated(EnumType.STRING)
    private DriftScheduleMode driftScheduleMode = DriftScheduleMode.NIGHTLY_BATCH;

    @Size(max = 128)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
    @Column(name = "drift_cron")
    private String driftCron;

    @NotBlank
    @Size(max = 64)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceDriftScheduleHook.class)
    @Column(name = "drift_timezone", nullable = false)
    private String driftTimezone = "UTC";

    @CreatePermission(expression = "user is a superuser OR team manage workspace")
    @UpdatePermission(expression = "user is a superuser OR team manage workspace")
    @Column(name = "drift_auto_remediate", nullable = false)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceDriftConfigValidationHook.class)
    private boolean driftAutoRemediate = false;

    // Runtime drift counters and auto-pause state; managed only by DriftCheckService / WorkspaceRepository.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_consecutive_failures", insertable = false, updatable = false, nullable = false)
    private int driftConsecutiveFailures = 0;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_auto_paused", insertable = false, updatable = false, nullable = false)
    private boolean driftAutoPaused = false;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_add", insertable = false, updatable = false)
    private Integer driftAdd;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_change", insertable = false, updatable = false)
    private Integer driftChange;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "drift_destroy", insertable = false, updatable = false)
    private Integer driftDestroy;

    @Column(name = "policy_compliance_status")
    @Enumerated(EnumType.STRING)
    private io.terrakube.api.rs.policy.PolicyComplianceStatus policyComplianceStatus = io.terrakube.api.rs.policy.PolicyComplianceStatus.UNKNOWN;

    // Violations of the latest policy evaluation. Set by PolicyEvaluationService, never by clients.
    @CreatePermission(expression = "user is a super service OR user is a superuser")
    @UpdatePermission(expression = "user is a super service OR user is a superuser")
    @Column(name = "policy_hard_violations")
    private Integer policyHardViolations;

    @CreatePermission(expression = "user is a super service OR user is a superuser")
    @UpdatePermission(expression = "user is a super service OR user is a superuser")
    @Column(name = "policy_soft_violations")
    private Integer policySoftViolations;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "current_monthly_cost", precision = 19, scale = 4, insertable = false, updatable = false)
    private BigDecimal currentMonthlyCost;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "cost_currency", length = 10, insertable = false, updatable = false)
    private String costCurrency = "USD";

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "cost_updated_at", insertable = false, updatable = false)
    private Date costUpdatedAt;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceOrganizationChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @UpdatePermission(expression = "user is a superuser")
    @ManyToOne
    private Organization organization;

    @OneToMany(mappedBy = "workspace")
    private List<Variable> variable;

    @UpdatePermission(expression = "user is a super service OR user is an executor service")
    @OneToMany(mappedBy = "workspace")
    private List<History> history;

    @OneToMany(mappedBy = "workspace")
    private List<Schedule> schedule;

    @OneToMany(mappedBy = "workspace")
    @UpdatePermission(expression = "team view workspace OR team project limited view workspace OR team limited view workspace")
    private List<Job> job;

    @Exclude
    @OneToMany(mappedBy = "workspace")
    private List<Content> content;

    @OneToMany(mappedBy = "workspace")
    private List<WorkspaceTag> workspaceTag;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WorkspaceProjectTagHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceExecutionModeHook.class)
    @UpdatePermission(expression = "team manage workspace OR team project limited reassign workspace")
    @ManyToOne
    private Project project;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @ManyToOne
    private Vcs vcs;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @OneToOne
    private Ssh ssh;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WorkspaceAgentAssignmentHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WorkspaceManageHook.class)
    @OneToOne
    private Agent agent;
    
    // The database permits multiple legacy rows. Load them only when the webhook is requested.
    @Exclude
    @Getter(lombok.AccessLevel.NONE)
    @Setter(lombok.AccessLevel.NONE)
    @OneToMany(mappedBy = "workspace", fetch = FetchType.LAZY)
    @OrderBy("migratedV2 DESC, id ASC")
    private List<Webhook> webhookRows = new ArrayList<>();

    // Prefer migrated webhooks for repository dispatch and break ties by ID.
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = WebhookOwnershipGuard.class)
    @ComputedRelationship
    @ToOne
    public Webhook getWebhook() {
        return webhookRows.isEmpty() ? null : webhookRows.getFirst();
    }

    public void setWebhook(Webhook webhook) {
        // Replacing the inverse reference must also work on a detached workspace.
        webhookRows = new ArrayList<>();
        if (webhook != null) {
            // Atomic nested creation supplies the parent through the URL.
            if (webhook.getWorkspace() == null) {
                webhook.setWorkspace(this);
            }
            webhookRows.add(webhook);
        }
    }

    @OneToMany(mappedBy = "workspace", fetch = FetchType.LAZY)
    private List<NotificationConfiguration> notificationConfiguration;

    /**
     * References linking global or organization collections to this workspace.
     *
     * The permission mirrors the one on {@link #job} and {@link #destinationWorkspace}:
     * references are managed through the collection/reference resource, whose own checks
     * validate both ends. Elide maintains the bidirectional relationship, so an inverse
     * check must allow view workspace permission to prevent locking out collection managers.
     */
    @UpdatePermission(expression = "team view workspace OR team project limited view workspace OR team limited view workspace")
    @OneToMany(mappedBy = "workspace", fetch = FetchType.LAZY)
    private List<Reference> reference;

    /**
     * Triggers that fire runs on THIS workspace when their source applies.
     *
     * The permission mirrors the one on {@link #job}: edges are created and removed through
     * the runTrigger resource, whose own Create/Update/Delete checks validate both ends, so
     * the inverse side only has to be as guarded as seeing the workspace. Requiring more
     * here does not add protection - Elide maintains the bidirectional relationship when a
     * trigger is created, so a stricter rule on this field is evaluated on the ordinary
     * create path and would lock out every non-superuser regardless of manage rights.
     *
     * No cascade or orphanRemoval: workspaces are soft deleted (see the SQLRestriction on
     * this class), so a cascade would never fire for the case it appears to cover, while
     * orphanRemoval would turn dropping an element from this collection into a row delete
     * that never passes through the trigger's own DeletePermission.
     */
    @UpdatePermission(expression = "team view workspace OR team project limited view workspace OR team limited view workspace")
    @OneToMany(mappedBy = "destinationWorkspace", fetch = FetchType.LAZY)
    private List<WorkspaceRunTrigger> runTriggers;

    /** Triggers where THIS workspace is the source, i.e. the runs it sets off. */
    @UpdatePermission(expression = "team view workspace OR team project limited view workspace OR team limited view workspace")
    @OneToMany(mappedBy = "sourceWorkspace", fetch = FetchType.LAZY)
    private List<WorkspaceRunTrigger> sourceRunTriggers;

    @OneToMany(mappedBy = "workspace")
    @UpdatePermission(expression = "user is a superuser OR team manage workspace OR team workspace admin manages access field")
    private List<Access> access;
}
