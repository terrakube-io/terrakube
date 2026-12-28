package io.terrakube.api.rs.webhook;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.SQLRestriction;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.hooks.webhook.WebhookCreateGuard;
import io.terrakube.api.rs.hooks.webhook.WebhookManageHook;
import io.terrakube.api.rs.hooks.webhook.WebhookOwnershipGuard;
import io.terrakube.api.rs.hooks.webhook.WebhookV1RevertGuardHook;
import io.terrakube.api.rs.workspace.Workspace;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.ManyToOne;
import lombok.Getter;
import lombok.Setter;

@Include
@ReadPermission(expression = "team view webhook")
@CreatePermission(expression = "team manage webhook")
@UpdatePermission(expression = "team manage webhook")
@DeletePermission(expression = "team manage webhook")
@Getter
@Setter
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = WebhookCreateGuard.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WebhookCreateGuard.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WebhookManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WebhookManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = WebhookManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WebhookManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = WebhookManageHook.class)
@Entity(name = "webhook")
// A soft deleted workspace keeps its webhook row. Hide it like the workspace itself, otherwise
// loading it fails on the workspace that @SQLRestriction makes invisible.
@SQLRestriction("workspace_id in (select w.id from workspace w where w.deleted = false)")
public class Webhook extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    private UUID id;

    @Column(name = "remote_hook_id")
    private String remoteHookId;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = WebhookOwnershipGuard.class)
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    private Workspace workspace;
    
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = WebhookV1RevertGuardHook.class)
    @Column(name = "migrated_v2")
    private boolean migratedV2 = false;

    // Why the last sync of the shared repository webhook failed, null when it worked. Set by the sync job.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "sync_error", length = 1024)
    private String syncError;

    @OneToMany(mappedBy = "webhook", fetch = FetchType.LAZY, cascade = CascadeType.REMOVE)
    private List<WebhookEvent> events;
}