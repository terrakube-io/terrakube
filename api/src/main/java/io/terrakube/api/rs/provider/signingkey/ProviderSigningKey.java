package io.terrakube.api.rs.provider.signingkey;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.provider.ProviderSigningKeyManageHook;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Temporal;
import jakarta.persistence.TemporalType;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.Date;
import java.util.UUID;

/**
 * The public half of a key that publishers sign provider releases with. A hosted provider version is accepted only
 * when its checksums file is signed by one of its organization's keys; the registry hands that key to Terraform and
 * OpenTofu so they can check the release at install time. Terrakube never holds the private half.
 */
@ReadPermission(expression = "team view provider signing key OR user is a registry service")
@CreatePermission(expression = "team manage provider signing key")
@UpdatePermission(expression = "team manage provider signing key")
@DeletePermission(expression = "team manage provider signing key")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ProviderSigningKeyManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = ProviderSigningKeyManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderSigningKeyManageHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderSigningKeyManageHook.class)
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "provider_signing_key")
// java.util.Date like the audit fields of every entity: Elide serializes it and the UI resource model types it so.
@SuppressWarnings("java:S2143")
public class ProviderSigningKey extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // The ASCII-armored public key block, as the user submitted it. The other key fields are derived from it.
    @UpdatePermission(expression = "NONE")
    @Column(name = "ascii_armor")
    private String asciiArmor;

    // 16 uppercase hex characters: the primary key's long key id.
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "key_id")
    private String keyId;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "fingerprint")
    private String fingerprint;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "algorithm")
    private String algorithm;

    // The primary user id of the key, e.g. "Acme Releases <releases@acme.example>".
    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Column(name = "identity")
    private String identity;

    @CreatePermission(expression = "NONE")
    @UpdatePermission(expression = "NONE")
    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "expires_date")
    private Date expiresDate;

    @Column(name = "description")
    private String description;

    @UpdatePermission(expression = "NONE")
    @ManyToOne
    private Organization organization;
}
