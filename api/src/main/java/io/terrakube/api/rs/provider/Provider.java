package io.terrakube.api.rs.provider;

import com.yahoo.elide.annotation.*;
import io.terrakube.api.rs.hooks.registry.RegistryChangeHook;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.provider.ProviderManageHook;
import io.terrakube.api.rs.provider.implementation.Version;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

@ReadPermission(expression = "team view provider OR user is a registry service")
@CreatePermission(expression = "team manage provider")
@UpdatePermission(expression = "team manage provider")
@DeletePermission(expression = "team manage provider")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ProviderManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, hook = ProviderManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderManageHook.class)
@Include(rootLevel = false)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@Getter
@Setter
@Entity(name = "provider")
public class Provider extends GenericAuditFields {
    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @UpdatePermission(expression = "team manage provider AND NOT provider is hosted")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = RegistryChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
    @Column(name = "name")
    private String name;

    @Column(name = "description")
    private String description;

    @UpdatePermission(expression = "team manage provider AND NOT provider is hosted")
    @Column(name = "imported")
    private boolean imported = false;

    @UpdatePermission(expression = "team manage provider AND NOT provider is hosted")
    @Column(name = "registry_namespace")
    private String registryNamespace;

    // Terrakube stores and serves this provider's release files (uploaded through /provider/v1). Set at creation only.
    @UpdatePermission(expression = "NONE")
    @Column(name = "hosted")
    private boolean hosted = false;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = RegistryChangeHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
    @ManyToOne
    private Organization organization;

    @OneToMany(mappedBy = "provider", cascade = CascadeType.REMOVE)
    private List<Version> version;
}
