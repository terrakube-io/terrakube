package io.terrakube.api.rs.module;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Exclude;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.hooks.module.ModuleShareHook;
import io.terrakube.api.rs.hooks.registry.RegistryChangeHook;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Formula;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.UUID;

/** An explicit grant to install stable versions of one module. Consumers never read this resource. */
@Getter
@Setter
@Entity(name = "module_share")
@Include(rootLevel = false)
@ReadPermission(expression = "team read module share OR (user is a registry service AND module share enabled)")
@CreatePermission(expression = "team manage module share")
@UpdatePermission(expression = "NONE")
@DeletePermission(expression = "team manage module share")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE,
        phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ModuleShareHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE,
        phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE,
        phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
public class ModuleShare extends GenericAuditFields {
    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @UpdatePermission(expression = "NONE")
    @ManyToOne(optional = false)
    @JoinColumn(name = "module_id", nullable = false, updatable = false)
    private Module module;

    // Elide exposes non-id Java UUIDs as GraphQL objects. Keep a canonical UUID string in both
    // protocols, backed by a foreign key but without a relationship into the other organization.
    @Column(name = "consumer_id", length = 36, nullable = false, updatable = false)
    private String consumerId;

    // Read in the same SELECT as the grants, without a separate API or repository call per recipient.
    // Managers can still see and revoke a grant after its consumer has been disabled.
    @Exclude
    @Formula("(select o.disabled from organization o where o.id = consumer_id)")
    private Boolean consumerDisabled;
}
