package io.terrakube.api.plugin.vcs;

import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The OAuth {@code state} of a VCS connection (GHSA-3gxq-4hpv-r8g2). A user who may manage the connection gets a
 * random one-time value before going to the provider. Only its hash is stored, next to the connection. The public
 * callback accepts a code only together with that value, before it expires, and only once. So a flow someone
 * else started with their own VCS account cannot replace the connection's token.
 */
@Service
public class VcsOAuthStateService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final VcsRepository vcsRepository;
    private final Duration ttl;

    public VcsOAuthStateService(VcsRepository vcsRepository,
            @Value("${io.terrakube.vcs.oauth-state-ttl-seconds:900}") long ttlSeconds) {
        this.vcsRepository = vcsRepository;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    static boolean sameSettings(Vcs a, Vcs b) {
        return a.getVcsType() == b.getVcsType() && a.getConnectionType() == b.getConnectionType()
                && Objects.equals(a.getEndpoint(), b.getEndpoint())
                && Objects.equals(a.getApiUrl(), b.getApiUrl())
                && Objects.equals(a.getCallback(), b.getCallback())
                && Objects.equals(a.getClientId(), b.getClientId())
                && Objects.equals(a.getClientSecret(), b.getClientSecret());
    }

    /**
     * Issues a new state for the connection; it replaces any state issued before. Only the state columns are
     * written, so this cannot overwrite a token that a callback stored meanwhile. Null when there is no connection.
     */
    @Transactional
    public String issue(UUID vcsId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        int updated = vcsRepository.storeOAuthState(vcsId, hash(state), Date.from(Instant.now().plus(ttl)));
        return updated == 1 ? state : null;
    }

    /**
     * Uses up the state for the connection the callback path names and returns that connection, once, while the state
     * is the one issued last and has not expired. Null when no OAuth connection there has this state.
     */
    @Transactional
    public Vcs consume(String callbackOrId, String state) {
        return consume(callbackOrId, state, true);
    }

    @Transactional
    public void decline(String callbackOrId, String state) {
        consume(callbackOrId, state, false);
    }

    private Vcs consume(String callbackOrId, String state, boolean exchanging) {
        if (callbackOrId == null || state == null || state.isBlank() || state.length() > 128) {
            return null;
        }
        String stateHash = hash(state);
        Date now = new Date();
        for (Vcs candidate : connectionsNamedBy(callbackOrId)) {
            if (usesOAuth(candidate) && stateHash.equals(candidate.getOauthStateHash())
                    && vcsRepository.consumeOAuthState(candidate.getId(), stateHash, now, exchanging ? stateHash : null) == 1) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Only OAuth connections of a provider with a code exchange have a state. GitHub Apps, Azure managed identities
     * and public connections get no token through the callback.
     */
    public static boolean usesOAuth(Vcs vcs) {
        VcsConnectionType connectionType = vcs.getConnectionType();
        return (connectionType == null || connectionType == VcsConnectionType.OAUTH)
                && OAUTH_TYPES.contains(vcs.getVcsType());
    }

    private static final Set<VcsType> OAUTH_TYPES =
            EnumSet.of(VcsType.GITHUB, VcsType.GITLAB, VcsType.BITBUCKET, VcsType.AZURE_DEVOPS);

    // A callback id is set by whoever manages a connection and was never unique, and it may equal another
    // connection's id. Every connection the path could name is a candidate, and only the one whose pending state
    // matches is used, so a connection in another organization that copies this callback id can neither break the
    // callback nor take it over.
    private List<Vcs> connectionsNamedBy(String callbackOrId) {
        List<Vcs> candidates = new ArrayList<>(vcsRepository.findAllByCallback(callbackOrId));
        UUID id;
        try {
            id = UUID.fromString(callbackOrId);
        } catch (IllegalArgumentException e) {
            return candidates;
        }
        if (candidates.stream().noneMatch(candidate -> id.equals(candidate.getId()))) {
            vcsRepository.findById(id).ifPresent(candidates::add);
        }
        return candidates;
    }

    public static String hash(String state) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
