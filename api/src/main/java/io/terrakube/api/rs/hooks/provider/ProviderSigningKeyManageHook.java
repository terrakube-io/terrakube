package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.provider.publish.ProviderPublishEventRecorder;
import io.terrakube.api.plugin.provider.publish.SigningKeyException;
import io.terrakube.api.plugin.provider.publish.SigningKeyParser;
import io.terrakube.api.repository.ProviderSigningKeyRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * On create, derives the key id, fingerprint, algorithm, identity and expiry from the submitted armor and refuses
 * anything that is not exactly one RSA or DSA public key, or a key the organization already has. On delete, refuses
 * while a provider version was signed with the key, because that version would stop installing.
 */
@Slf4j
@AllArgsConstructor
public class ProviderSigningKeyManageHook implements LifeCycleHook<ProviderSigningKey> {

    private static final int MAX_LISTED_VERSIONS = 10;

    private final SigningKeyParser parser;
    private final ProviderSigningKeyRepository signingKeyRepository;
    private final ProviderVersionRepository versionRepository;
    private final ProviderPublishEventRecorder eventRecorder;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
                        ProviderSigningKey key, RequestScope requestScope, Optional<ChangeSpec> changes) {
        switch (operation) {
            case CREATE -> {
                if (phase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
                    derive(key);
                } else if (phase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
                    eventRecorder.recordEvent(key.getOrganization(), ProviderPublishAction.signing_key_added, null, null,
                            "key " + key.getKeyId());
                }
            }
            case DELETE -> {
                // Before the flush: the foreign key from version would otherwise refuse the delete without a reason.
                if (phase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
                    refuseWhileInUse(key);
                } else if (phase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
                    eventRecorder.recordEvent(key.getOrganization(), ProviderPublishAction.signing_key_deleted, null, null,
                            "key " + key.getKeyId());
                }
            }
            default -> {
                // Only create and delete are bound: an update can change the description alone.
            }
        }
    }

    @SuppressWarnings("java:S2143") // the entity's expiresDate column is a java.util.Date, like its audit fields
    private void derive(ProviderSigningKey key) {
        if (key.getOrganization() == null) {
            throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Create signing keys under an organization.");
        }
        SigningKeyParser.ParsedSigningKey parsed;
        try {
            parsed = parser.parse(key.getAsciiArmor());
        } catch (SigningKeyException e) {
            throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(), e.getMessage());
        }
        if (signingKeyRepository.existsByOrganizationIdAndKeyIdAndIdNot(key.getOrganization().getId(),
                parsed.keyId(), key.getId() == null ? UUID.randomUUID() : key.getId())) {
            throw new ProviderManagementException(HttpStatus.CONFLICT.value(),
                    "The organization already has signing key " + parsed.keyId() + ".");
        }
        key.setKeyId(parsed.keyId());
        key.setFingerprint(parsed.fingerprint());
        key.setAlgorithm(parsed.algorithm());
        key.setIdentity(parsed.identity());
        key.setExpiresDate(parsed.expiresAt() == null ? null : Date.from(parsed.expiresAt()));
    }

    private void refuseWhileInUse(ProviderSigningKey key) {
        List<Version> versions = versionRepository.findAllBySigningKeyId(key.getId());
        if (versions.isEmpty()) {
            return;
        }
        String listed = versions.stream()
                .limit(MAX_LISTED_VERSIONS)
                .map(version -> version.getProvider().getName() + " " + version.getVersionNumber())
                .collect(Collectors.joining(", "));
        String more = versions.size() > MAX_LISTED_VERSIONS
                ? " and " + (versions.size() - MAX_LISTED_VERSIONS) + " more" : "";
        throw new ProviderManagementException(HttpStatus.CONFLICT.value(),
                "Signing key " + key.getKeyId() + " signed " + listed + more
                        + ". Delete those versions first, or they would stop installing.");
    }
}
