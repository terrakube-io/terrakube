package io.terrakube.api.rs;

import com.yahoo.elide.annotation.*;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.collection.Collection;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.hooks.organization.OrganizationManageHook;
import io.terrakube.api.rs.hooks.organization.OrganizationExecutionSettingsHook;
import io.terrakube.api.rs.hooks.organization.OrganizationExecutionModeHook;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.project.LandingTab;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.ProjectSummary;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.tag.Tag;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.PrApplyRequirement;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.*;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.SQLRestriction;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

@ReadPermission(expression = "user belongs organization OR executor read organization OR user is an executor service OR user is a registry service")
@CreatePermission(expression = "user is a superuser")
@UpdatePermission(expression = "user is a superuser")
@DeletePermission(expression = "user is a superuser")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = OrganizationManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = OrganizationManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationExecutionSettingsHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationExecutionSettingsHook.class)
@Include(description = "A group of Terrakube projects, workspaces, teams and registry resources.")
@Getter
@Setter
@Entity(name = "organization")
@DynamicUpdate
@SQLRestriction(value = "disabled = false")
// The organization is the root of every Elide relationship collection; splitting the entity would change the API.
@SuppressWarnings("java:S6539")
public class Organization {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // Update hooks are bound per field so the hook knows which field changed (a class-level binding gets no
    // ChangeSpec), and only a rename runs the name conflict check.
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = OrganizationManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationManageHook.class)
    @Size(max = 32, message = "Organization name must be 32 characters or fewer")
    @Column(name = "name")
    private String name;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationManageHook.class)
    @Column(name = "disabled")
    private boolean disabled;

    @Column(name = "description")
    private String description;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Collection> collection;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Workspace> workspace;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Project> project;

    /** Read-only catalogue rows: each project with a roll-up of its workspaces. */
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @OneToMany(mappedBy = "organization")
    private List<ProjectSummary> projectSummary;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Module> module;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Provider> provider;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<ProviderSigningKey> providerSigningKey;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @OneToMany(mappedBy = "organization")
    private List<ProviderPublishEvent> providerPublishEvent;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Job> job;

    @OneToMany(mappedBy = "organization")
    private List<Team> team;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Vcs> vcs;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Ssh> ssh;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Agent> agent;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<Template> template;

    @OneToMany(mappedBy = "organization")
    private List<Globalvar> globalvar;

    @OneToMany(mappedBy = "organization")
    private List<Tag> tag;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = OrganizationExecutionModeHook.class)
    @UpdatePermission(expression = "user is a superuser OR team manage organization execution settings")
    @Column(name = "execution_mode")
    @Enumerated(EnumType.STRING)
    private ExecutionMode executionMode = ExecutionMode.remote;

    @UpdatePermission(expression = "user is a superuser OR team manage organization execution settings")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = OrganizationExecutionSettingsHook.class)
    @ManyToOne
    @JoinColumn(name = "default_agent_id")
    private Agent defaultAgent;

    @Column(name = "icon")
    private String icon;

    // Where the organization is kept in code, so a settings screen can say an edit there is reverted by the next
    // apply. Null when it is not kept in code.
    @Size(max = 512, message = "Managed in code repository must be 512 characters or fewer")
    // The address is shown as a link, so only a web address is kept: javascript: and data: values must never be stored.
    @Pattern(regexp = "(?i)^(https?://\\S+)?$", message = "Managed in code repository must be an http or https address")
    @Column(name = "managed_in_code_repository")
    private String managedInCodeRepository;

    // "warn" shows the notice, "readonly" also makes the settings screens read-only. Null means "warn". Both only describe
    // how the screens should speak: the API does not refuse an edit because of either, so a client that calls it
    // directly (the Terraform provider, a script) is never blocked. The mode is cleared by sending null, not "".
    @Pattern(regexp = "warn|readonly", message = "Managed in code mode must be warn or readonly")
    @Column(name = "managed_in_code_mode")
    private String managedInCodeMode;

    // The tab projects open on unless a project or the person says otherwise. Null means the overview.
    @Pattern(regexp = LandingTab.PATTERN, message = LandingTab.MESSAGE)
    @Column(name = "project_landing_tab")
    private String projectLandingTab;

    /**
     * The least a workspace may require before applying from a "terrakube apply" pull request comment.
     * A workspace can raise it but not lower it.
     */
    @Column(name = "pr_apply_min_requirement")
    @Enumerated(EnumType.STRING)
    private PrApplyRequirement prApplyMinRequirement = PrApplyRequirement.WRITE;

    /** A null from the API means the default; the column is NOT NULL. */
    public void setPrApplyMinRequirement(PrApplyRequirement prApplyMinRequirement) {
        this.prApplyMinRequirement = prApplyMinRequirement == null ? PrApplyRequirement.WRITE : prApplyMinRequirement;
    }

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<NotificationConfiguration> notificationConfiguration;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<io.terrakube.api.rs.policy.PolicySet> policySet;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization")
    private List<io.terrakube.api.rs.policy.PolicyExemption> policyExemption;

    @UpdatePermission(expression = "user belongs organization")
    @OneToMany(mappedBy = "organization", cascade = CascadeType.REMOVE)
    private List<io.terrakube.api.rs.announcement.Announcement> announcement;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = OrganizationManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = OrganizationManageHook.class)
    @Column(name = "default_project_id")
    private String default_project_id;
}
