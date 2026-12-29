package io.terrakube.api.rs.provider.implementation;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import io.terrakube.api.rs.hooks.provider.ProviderImplementationManageHook;
import io.terrakube.api.rs.hooks.provider.ProviderParentGuardHook;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.hooks.registry.RegistryChangeHook;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.UUID;

@Include
@ReadPermission(expression = "team view provider implementation OR user is a registry service")
@CreatePermission(expression = "(team manage provider implementation OR user is a registry service OR user is a super service) AND NOT implementation provider is hosted")
@UpdatePermission(expression = "(team manage provider implementation OR user is a registry service OR user is a super service) AND NOT implementation provider is hosted")
@DeletePermission(expression = "team manage provider implementation OR ((user is a registry service OR user is a super service) AND NOT implementation provider is hosted)")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderImplementationManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = RegistryChangeHook.class)
@Getter
@Setter
@Entity(name = "implementation")
public class Implementation extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name="os")
    private String os;

    @Column(name="arch")
    private String arch;

    @Column(name="filename")
    private String filename;

    @Column(name="download_url")
    private String downloadUrl;

    @Column(name="shasums_url")
    private String shasumsUrl;

    @Column(name="shasums_signature_url")
    private String shasumsSignatureUrl;

    @Column(name="shasum")
    private String shasum;

    @Column(name="key_id")
    private String keyId;

    @Column(name="ascii_armor")
    private String asciiArmor;

    @Column(name="trust_signature")
    private String trustSignature;

    @Column(name="source")
    private String source;

    @Column(name="source_url")
    private String sourceUrl;

    // Hosted providers only: the size of the stored package.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "size_bytes")
    private Long sizeBytes;
    // A hosted platform cannot be detached from or attached to a version through Elide (deleting it does not
    // update this side); moving a row to another version is refused by ProviderParentGuardHook.
    @UpdatePermission(expression = "(team manage provider implementation OR user is a registry service OR user is a super service) AND NOT implementation provider is hosted")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = ProviderParentGuardHook.class)
    @ManyToOne
    private Version version;
}
