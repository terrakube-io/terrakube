package io.terrakube.api.rs.module;

import com.yahoo.elide.annotation.*;
import com.yahoo.elide.core.RequestScope;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.module.ModuleManageHook;
import io.terrakube.api.rs.hooks.module.ModulePreviewOwnerHook;
import io.terrakube.api.rs.hooks.module.ModuleShareSourceHook;
import io.terrakube.api.rs.hooks.registry.RegistryChangeHook;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@ReadPermission(expression = "team view module OR user is a registry service")
@CreatePermission(expression = "team manage module")
@UpdatePermission(expression = "team manage module OR user is a super service OR user is a registry service")
@DeletePermission(expression = "team manage module")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, hook = ModuleManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ModuleManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ModuleManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = ModuleManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, hook = ModuleManageHook.class)
@Include(rootLevel = false)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@Getter
@Setter
@Entity(name = "module")
// Only changed columns are written, so a PATCH (including the registry download count) never writes
// back refresh columns that the poller changed after the entity was loaded.
@DynamicUpdate
@Slf4j
public class Module extends GenericAuditFields {
    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = RegistryChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
    @Column(name = "name")
    private String name;

    @Column(name = "description")
    private String description;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = RegistryChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
    @Column(name = "provider")
    private String provider;

    // A change to source, tagPrefix, vcs or ssh can change which tags the module has, so ModuleManageHook
    // makes the module due for a refresh. A change to source or vcs also syncs the repository webhook when module
    // webhooks are enabled.
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ModuleManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleShareSourceHook.class)
    @Column(name = "source")
    private String source;

    @Exclude
    @Setter(AccessLevel.NONE)
    @Column(name = "normalized_source", length = 64)
    private String normalizedSource;

    @PrePersist
    @PreUpdate
    private void indexSource() {
        normalizedSource = RepoUrlNormalizer.sourceLookupKey(source);
    }

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleShareSourceHook.class)
    @Column(name = "tag_prefix")
    private String tagPrefix;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleShareSourceHook.class)
    @Column(name = "folder")
    private String folder;

    @Column(name = "download_quantity")
    private int downloadQuantity = 0;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModulePreviewOwnerHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleShareSourceHook.class)
    @UpdatePermission(expression = "user is a superuser")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = RegistryChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
    @ManyToOne
    private Organization organization;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleManageHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ModuleManageHook.class)
    @OneToOne
    private Vcs vcs;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleManageHook.class)
    @OneToOne
    private Ssh ssh;

    @OneToMany(cascade = {CascadeType.REMOVE}, mappedBy = "module")
    private List<ModuleVersion> version;

    @ReadPermission(expression = "team manage module share OR user is a registry service")
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "team manage module share")
    @OneToMany(mappedBy = "module")
    private List<ModuleShare> share;

    @Transient
    @ComputedAttribute
    public String getRegistryPath(RequestScope requestScope) {
        return organization.getName() + "/" + name + "/" + provider;
    }

    @Column(name = "latest_version", length = 256)
    private String latestVersion;

    // Refresh state, written by the module refresh poller only. NULL next_refresh means due now; while a
    // refresh runs it holds the lease expiry.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "next_refresh")
    @Temporal(TemporalType.TIMESTAMP)
    private Date nextRefresh;

    // Only the poller writes this value. It is never part of the module API.
    @Exclude
    @Setter(AccessLevel.NONE)
    @JdbcTypeCode(Types.VARCHAR)
    @Column(name = "refresh_claim_id", length = 36, insertable = false, updatable = false)
    private UUID refreshClaimId;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "last_refresh")
    @Temporal(TemporalType.TIMESTAMP)
    private Date lastRefresh;

    // Only a committed result advances the revision. Refresh timestamps can repeat or move backwards.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "refresh_revision", insertable = false, updatable = false, nullable = false)
    private long refreshRevision;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "last_tag_detected_at")
    @Temporal(TemporalType.TIMESTAMP)
    private Date lastTagDetectedAt;

    // Why the last refresh failed, null when it worked.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "last_refresh_error", length = 1024)
    private String lastRefreshError;
}
