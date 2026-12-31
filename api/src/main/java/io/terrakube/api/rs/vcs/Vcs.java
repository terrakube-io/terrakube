package io.terrakube.api.rs.vcs;

import java.sql.Types;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.yahoo.elide.annotation.*;
import io.terrakube.api.rs.hooks.vcs.VcsCallbackHook;
import io.terrakube.api.rs.hooks.vcs.VcsOAuthSettingsHook;
import io.terrakube.api.rs.hooks.vcs.VcsUrlValidationHook;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.vcs.VcsCredentialBindingHook;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Temporal;
import jakarta.persistence.TemporalType;
import jakarta.persistence.Transient;
import lombok.Getter;
import lombok.Setter;
import io.terrakube.api.rs.workspace.Workspace;

@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsCredentialBindingHook.class)
@ReadPermission(expression = "team view vcs OR user is a registry service")
@CreatePermission(expression = "team manage vcs")
@UpdatePermission(expression = "team manage vcs")
@DeletePermission(expression = "team manage vcs")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsCallbackHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsUrlValidationHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsUrlValidationHook.class)
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "vcs")
// Writes only the changed columns, so saving a loaded Vcs cannot put back an OAuth state or token that a concurrent
// callback consumed or stored.
@DynamicUpdate
public class Vcs extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "name")
    private String name;

    @Enumerated(EnumType.STRING)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "vcs_type")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    private VcsType vcsType;

    @Column(name = "description")
    private String description;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "client_id")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    private String clientId;

    // Checked only when it is set, so rows that shared a callback id before the check stay editable.
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsCallbackHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "callback")
    private String callback;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "endpoint")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    private String endpoint;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "api_url")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    private String apiUrl;

    @ReadPermission(expression = "read vcs secret")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "client_secret")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    private String clientSecret;

    @ReadPermission(expression = "read vcs secret")
    @Column(name = "private_key")
    private String privateKey;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "connection_type")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = VcsCredentialBindingHook.class)
    @Enumerated(EnumType.STRING)
    private VcsConnectionType connectionType = VcsConnectionType.OAUTH;
   
    @UpdatePermission(expression = "user is a super service")
    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private VcsStatus status = VcsStatus.PENDING;

    @ReadPermission(expression = "read access token")
    @Column(name = "access_token")
    private String accessToken;

    @Exclude
    @Column(name = "refresh_token")
    private String refreshToken;

    @Exclude
    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "token_expiration")
    private Date tokenExpiration;

    @Exclude
    @Column(name = "refresh_claim")
    private String refreshClaim;

    @Exclude
    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "refresh_after")
    private Date refreshAfter;

    @Exclude
    @Column(name = "refresh_failures")
    private Integer refreshFailures;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = VcsOAuthSettingsHook.class)
    @Column(name = "redirect_url")
    private String redirectUrl;

    // SHA-256 of the one-time OAuth state issued to a user who may manage this connection (VcsOAuthStateService).
    @Exclude
    @Column(name = "oauth_state_hash")
    private String oauthStateHash;

    @Exclude
    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "oauth_state_expiration")
    private Date oauthStateExpiration;

    @UpdatePermission(expression = "user is a superuser")
    @ManyToOne
    private Organization organization;

    @UpdatePermission(expression = "team manage vcs OR team view vcs")
    @OneToMany(mappedBy = "vcs")
    private List<Workspace> workspace;

    // Collect field names only. The update hook evaluates all edits together, regardless of request order.
    @Exclude
    @Transient
    private final Set<String> credentialChanges = new HashSet<>();
}
