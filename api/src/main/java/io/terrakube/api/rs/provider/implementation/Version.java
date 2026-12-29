package io.terrakube.api.rs.provider.implementation;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.hooks.registry.RegistryChangeHook;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.BatchSize;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.rs.DeprecationMessageConverter;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import com.yahoo.elide.annotation.Exclude;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import io.terrakube.api.rs.hooks.provider.ProviderParentGuardHook;
import io.terrakube.api.rs.hooks.provider.ProviderVersionManageHook;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

@Include(rootLevel = false)
@ReadPermission(expression = "team view provider version OR user is a registry service")
@CreatePermission(expression = "team manage provider version AND NOT version provider is hosted")
@UpdatePermission(expression = "team manage provider version")
@DeletePermission(expression = "team manage provider version")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderVersionManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@Getter
@Setter
@Entity(name = "version")
public class Version extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @UpdatePermission(expression = "team manage provider version AND NOT version provider is hosted")
    @Column(name = "version_number")
    private String versionNumber;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = ProviderVersionManageHook.class)
    @Column(name = "protocols")
    private String protocols;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private VersionStatus status = VersionStatus.active;

    // Shown for deprecated and removed versions, e.g. a removal date or upgrade instructions.
    @Size(max = 1024)
    @Convert(converter = DeprecationMessageConverter.class)
    @Column(name = "deprecation_message")
    private String deprecationMessage;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = ProviderParentGuardHook.class)
    @ManyToOne
    private Provider provider;

    // Hosted providers only: set by the publish service once the checksums file and its signature are verified.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "verified")
    private boolean verified = false;

    // Hosted providers only: the organization key the checksums file was signed with.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @ManyToOne
    @JoinColumn(name = "signing_key_id")
    private ProviderSigningKey signingKey;

    // Hosted providers only: the documentation set. Version owns the link so that loading a version does not load it.
    @CreatePermission(expression = "NONE")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = ProviderParentGuardHook.class)
    @OneToOne(fetch = FetchType.LAZY, cascade = CascadeType.REMOVE)
    @JoinColumn(name = "documentation_id")
    private ProviderDocumentation documentation;

    // Hosted providers only: the uploaded checksums file, as text.
    @Exclude
    @Column(name = "shasums")
    private String shasums;

    // Hosted providers only: the verified binary signature of the checksums file, Base64.
    @Exclude
    @Column(name = "shasums_signature")
    private String shasumsSignature;

    // The registry lists every version with its platforms; load sibling collections together, not one per version.
    @BatchSize(size = 100)
    @OneToMany(mappedBy = "version", cascade = CascadeType.REMOVE)
    List<Implementation> implementation;

}
