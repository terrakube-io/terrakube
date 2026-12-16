package io.terrakube.api.plugin.vcs;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.text.ParseException;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.quartz.SchedulerException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.plugin.scheduler.ScheduleVcsService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsToken;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketToken;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitbucketTokenService;
import io.terrakube.api.plugin.vcs.provider.exception.TokenException;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.plugin.vcs.provider.github.GitHubToken;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabToken;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@AllArgsConstructor
@Slf4j
@Service
public class TokenService {

    public static final String QUARTZ_EVERY_60_MINUTES = "0 0 0/1 ? * *";
    public static final String QUARTZ_EVERY_30_MINUTES = "0 0/30 * ? * *";

    VcsRepository vcsRepository;
    GitHubTokenService gitHubTokenService;
    BitbucketTokenService bitbucketTokenService;
    GitLabTokenService gitLabTokenService;
    AzDevOpsTokenService azDevOpsTokenService;
    ScheduleVcsService scheduleVcsService;

    /** Whether the provider gave a token for the code, and where to send the browser then (may be empty). */
    public record ConnectResult(boolean connected, String redirectUrl) {
    }

    // What a code exchange returned, before anything is written to the connection.
    private record ExchangedToken(String accessToken, String refreshToken, Date expiration, String refreshCron) {
    }

    /**
     * Exchanges an OAuth code for the connection the callback already resolved and checked the state of. A failed
     * exchange changes no token; a connection that already works stays as it is, any other is marked ERROR. A failure
     * to schedule the token refresh rolls everything back (IllegalStateException).
     */
    @Transactional
    public ConnectResult generateAccessToken(UUID id, String tempCode) {
        Vcs vcs = vcsRepository.findById(id).orElseThrow();
        ExchangedToken token;
        try {
            token = exchange(vcs, tempCode);
        } catch (TokenException | RuntimeException e) {
            // Only the type: a WebClient exception message carries the request URI, client secret included.
            log.error("Could not exchange the OAuth code for VCS {}: {}", vcs.getId(), e.getClass().getSimpleName());
            if (vcs.getStatus() != VcsStatus.COMPLETED) {
                vcs.setStatus(VcsStatus.ERROR);
                vcsRepository.save(vcs);
            }
            return new ConnectResult(false, "");
        }

        vcs.setAccessToken(token.accessToken());
        if (token.refreshCron() != null) {
            vcs.setRefreshToken(token.refreshToken());
            vcs.setTokenExpiration(token.expiration());
            scheduleRefresh(token.refreshCron(), vcs);
        }
        vcs.setStatus(VcsStatus.COMPLETED);
        vcsRepository.save(vcs);
        return new ConnectResult(true, vcs.getRedirectUrl() != null ? vcs.getRedirectUrl() : "");
    }

    private ExchangedToken exchange(Vcs vcs, String tempCode) throws TokenException {
        int minutes = Calendar.getInstance().get(Calendar.MINUTE);
        switch (vcs.getVcsType()) {
            case GITHUB:
                GitHubToken gitHubToken = gitHubTokenService.getAccessToken(vcs.getClientId(),
                        vcs.getClientSecret(), tempCode, null, vcs.getEndpoint());
                return new ExchangedToken(gitHubToken.getAccess_token(), null, null, null);
            case BITBUCKET:
                BitBucketToken bitBucketToken = bitbucketTokenService.getAccessToken(vcs.getClientId(),
                        vcs.getClientSecret(), tempCode, null, vcs.getEndpoint());
                // Refresh token every hour, Bitbucket Token expire after 2 hours (7200 seconds)
                return new ExchangedToken(bitBucketToken.getAccess_token(), bitBucketToken.getRefresh_token(),
                        new Date(System.currentTimeMillis() + bitBucketToken.getExpires_in() * 1000),
                        String.format(QUARTZ_EVERY_60_MINUTES, minutes));
            case GITLAB:
                GitLabToken gitLabToken = gitLabTokenService.getAccessToken(vcs.getId().toString(),
                        vcs.getClientId(), vcs.getClientSecret(), tempCode, vcs.getCallback(), vcs.getEndpoint());
                // Refresh token every hour, GitLab Token expire after 2 hours (7200 seconds)
                return new ExchangedToken(gitLabToken.getAccess_token(), gitLabToken.getRefresh_token(),
                        new Date(System.currentTimeMillis() + gitLabToken.getExpires_in() * 1000),
                        String.format(QUARTZ_EVERY_60_MINUTES, minutes));
            case AZURE_DEVOPS:
                AzDevOpsToken azDevOpsToken = azDevOpsTokenService.getAccessToken(vcs.getId().toString(),
                        vcs.getClientSecret(), tempCode, vcs.getCallback(), vcs.getEndpoint());
                // Refresh token every 30 minutes, Azure DevOps Token expire after 1 hour (3599 seconds)
                return new ExchangedToken(azDevOpsToken.getAccess_token(), azDevOpsToken.getRefresh_token(),
                        new Date(System.currentTimeMillis() + azDevOpsToken.getExpires_in() * 1000),
                        String.format(QUARTZ_EVERY_30_MINUTES, minutes));
            default:
                // VcsOAuthStateService.usesOAuth keeps other types away from the callback; never mark one connected.
                throw new TokenException("400", "VCS type " + vcs.getVcsType() + " has no OAuth code exchange");
        }
    }

    // Refresh jobs used to be keyed by the callback path segment, which is the custom callback id when the connection
    // has one. Once the job keyed by the id exists, that older job is dropped so two jobs do not race on the rotating
    // refresh token. It is dropped only when the callback id names this connection alone: a job keyed by a shared
    // callback id, or by another connection's id, may be another connection's.
    private void scheduleRefresh(String cronExpression, Vcs vcs) {
        String id = vcs.getId().toString();
        String callback = vcs.getCallback();
        try {
            scheduleVcsService.createTask(cronExpression, id);
            if (callback != null && !callback.isBlank() && !callback.equals(id) && namesOnly(callback, vcs)) {
                scheduleVcsService.deleteTask(callback);
            }
        } catch (ParseException | SchedulerException e) {
            throw new IllegalStateException("Could not schedule the token refresh of VCS " + id, e);
        }
    }

    private boolean namesOnly(String callback, Vcs vcs) {
        List<Vcs> named = vcsRepository.findAllByCallback(callback);
        if (named.size() != 1 || !named.get(0).getId().equals(vcs.getId())) {
            return false;
        }
        try {
            return !vcsRepository.existsById(UUID.fromString(callback));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    public Map refreshAccessToken(String vcsId, VcsType vcsType, Date tokenExpiration, String clientId,
            String clientSecret, String refreshToken, String callback, String endpoint) {
        Map<String, Object> tokenInformation = new HashMap<>();
        log.info("Renew Token before: {} {}", tokenExpiration, vcsId);

        switch (vcsType) {
            case BITBUCKET:
                try {
                    BitBucketToken bitBucketToken = bitbucketTokenService.refreshAccessToken(clientId, clientSecret,
                            refreshToken, endpoint);
                    tokenInformation.put("accessToken", bitBucketToken.getAccess_token());
                    tokenInformation.put("refreshToken", bitBucketToken.getRefresh_token());
                    tokenInformation.put("tokenExpiration",
                            new Date(System.currentTimeMillis() + bitBucketToken.getExpires_in() * 1000));
                } catch (TokenException e) {
                    log.error(e.getMessage());
                }
                break;
            case GITLAB:
                try {
                    GitLabToken gitLabToken = gitLabTokenService.refreshAccessToken(vcsId, clientId, clientSecret,
                            refreshToken, callback, endpoint);
                    tokenInformation.put("accessToken", gitLabToken.getAccess_token());
                    tokenInformation.put("refreshToken", gitLabToken.getRefresh_token());
                    tokenInformation.put("tokenExpiration",
                            new Date(System.currentTimeMillis() + gitLabToken.getExpires_in() * 1000));
                } catch (TokenException e) {
                    log.error(e.getMessage());
                }
                break;
            case AZURE_DEVOPS:
                try {
                    AzDevOpsToken azDevOpsToken = azDevOpsTokenService.refreshAccessToken(vcsId, clientSecret,
                            refreshToken, callback, endpoint);
                    tokenInformation.put("accessToken", azDevOpsToken.getAccess_token());
                    tokenInformation.put("refreshToken", azDevOpsToken.getRefresh_token());
                    tokenInformation.put("tokenExpiration",
                            new Date(System.currentTimeMillis() + azDevOpsToken.getExpires_in() * 1000));
                } catch (TokenException e) {
                    log.error(e.getMessage());
                }
                break;
            default:
                break;
        }
        return tokenInformation;
    }
    
    // Get the access token for access to the supplied repository, ownerAndRepo is
    // an array of the owner and the repository name
    public String getAccessToken(String[] ownerAndRepo, Vcs vcs)
            throws JsonMappingException, JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        String token = vcs.getAccessToken();
        // If the token is already set, return it, normally this is oAuth token
        if (token!=null && !token.isEmpty()) return token;
        
        // Otherwise, get the token from other table, currently only GitHub is supported.
        return  gitHubTokenService.getAccessToken(vcs, ownerAndRepo);
    }

    // Get the access token for access to the supplied repository in full URL
    public String getAccessToken(String gitPath, Vcs vcs) throws URISyntaxException, JsonMappingException,
            JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException, VcsTokenAcquisitionException {
        return getAccessToken(gitPath, vcs, false);
    }

    // Get the read-only scoped access token for access to the supplied repository in full URL
    public String getReadOnlyRepositoryAccessToken(String gitPath, Vcs vcs) throws URISyntaxException, JsonMappingException,
            JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException, VcsTokenAcquisitionException {
        return getAccessToken(gitPath, vcs, true);
    }

    private String getAccessToken(String gitPath, Vcs vcs, boolean scoped) throws URISyntaxException, JsonMappingException,
            JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException, VcsTokenAcquisitionException {
        if (scoped) {
            log.debug("Getting read-only access token for repository {} using vcs id: {}", gitPath, vcs.getId());
        } else {
            log.info("Getting access token for repository {} using vcs id: {}", gitPath, vcs.getId());
        }

        String token = vcs.getAccessToken();
        // If the token is already set, return it, normally this is oAuth token
        if (token != null && !token.isEmpty()) return token;

        // this is a special case for Azure DevOps with Managed Identity
        if (vcs.getVcsType().equals(VcsType.AZURE_SP_MI)) return "";

        URI uri = new URI(gitPath);
        String[] ownerAndRepo = Arrays.copyOfRange(uri.getPath().replaceAll("\\.git$", "").split("/"), 1, 3);
        return scoped
                ? gitHubTokenService.getReadOnlyRepositoryAccessToken(vcs, ownerAndRepo)
                : gitHubTokenService.getAccessToken(vcs, ownerAndRepo);
    }
}
