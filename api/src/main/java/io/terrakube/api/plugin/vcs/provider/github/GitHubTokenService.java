package io.terrakube.api.plugin.vcs.provider.github;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;

import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import io.terrakube.api.plugin.scheduler.ScheduleGitHubAppTokenService;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.vcs.provider.GetAccessToken;
import io.terrakube.api.plugin.vcs.provider.exception.TokenException;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.repository.GitHubAppTokenRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.GitHubAppToken;
import io.terrakube.api.rs.vcs.Vcs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GitHubTokenService implements GetAccessToken<GitHubToken> {

    private static final String DEFAULT_ENDPOINT = "https://github.com";
    // Treat a cached token as expired slightly before GitHub actually expires it,
    // so a request never races the real expiry.
    private static final Duration EXPIRY_SAFETY_BUFFER = Duration.ofMinutes(1);
    // Scoped tokens are cached across API pods in encrypted Redis until 10 minutes before GitHub's expiry.
    private static final Duration SCOPED_TOKEN_EXPIRY_BUFFER = Duration.ofMinutes(10);
    private static final Duration INSTALLATION_ID_CACHE_TTL = Duration.ofMinutes(50);
    static final String SCOPED_TOKEN_REDIS_PREFIX = "github-scoped-token:v2:";
    static final String INSTALLATION_ID_REDIS_PREFIX = "github-installation-id:v2:";

    @Value("${io.terrakube.vcs.github.scope-to-single-repo:true}")
    boolean scopeToSingleRepo = true;

    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    GitHubAppTokenRepository gitHubAppTokenRepository;
    @Autowired
    VcsRepository vcsRepository;
    @Autowired
    ScheduleGitHubAppTokenService scheduleGitHubAppTokenService;
    @Autowired(required = false)
    RedisTemplate<String, Object> redisTemplate;
    @Autowired(required = false)
    EncryptionService encryptionService;

    private final java.net.http.HttpClient httpClient = createHttpClient();
    private final RestClient restClient = createRestClient(httpClient);

    public GitHubToken getAccessToken(String clientId, String clientSecret, String tempCode, String callback,
                                      String endpoint) throws TokenException {
        if(System.getProperty("http.proxyHost") != null) {
            log.info("Using proxy host: {} port: {}", System.getProperty("http.proxyHost"), System.getProperty("http.proxyPort"));
        } else {
            log.info("No proxy host specified, using default proxy");
        }

        WebClient client = WebClient.builder()
                .baseUrl((endpoint != null)? endpoint : DEFAULT_ENDPOINT)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .clientConnector(ReactorNettyWebClientFactory.connector())
                .build();

        log.info("Calling GitHub API");

        GitHubToken gitHubToken;
        try {
            gitHubToken = client.post().uri(uriBuilder -> uriBuilder.path("/login/oauth/access_token")
                            .queryParam("client_id", clientId)
                            .queryParam("client_secret", clientSecret)
                            .queryParam("code", tempCode)
                            .build())
                    .retrieve().bodyToMono(GitHubToken.class).block(Duration.ofSeconds(30));
        } catch (WebClientResponseException e) {
            throw new TokenException(String.valueOf(e.getStatusCode().value()), "Unable to get GitHub Token");
        }

        // GitHub answers a bad or used code with 200 and an "error" field instead of a token.
        if (gitHubToken != null && gitHubToken.getAccess_token() != null && !gitHubToken.getAccess_token().isBlank())
            return gitHubToken;
        else {
            throw new TokenException("500", "Unable to get GitHub Token");
        }
    }

    public String getAccessToken(Vcs vcs, String[] ownerAndRepo)
            throws JsonMappingException, JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        return getGitHubAppToken(vcs, ownerAndRepo).getToken();
    }

    // Refreshes the access token for a specific installation of the app that's
    // already been saved in the GitHubAppToken table
    public String refreshAccessToken(GitHubAppToken gitHubAppToken)
            throws NoSuchAlgorithmException, InvalidKeySpecException, JsonMappingException, JsonProcessingException,
            VcsTokenAcquisitionException {
        Vcs vcs = gitHubAppToken.getVcsId() == null ? null
                : vcsRepository.findById(gitHubAppToken.getVcsId()).orElse(null);
        if (vcs == null || vcs.getVcsType() != VcsType.GITHUB
                || vcs.getConnectionType() != VcsConnectionType.STANDALONE
                || vcs.getPrivateKey() == null || vcs.getPrivateKey().isBlank()
                || vcs.getClientId() == null || !vcs.getClientId().equals(gitHubAppToken.getAppId())) {
            log.warn("No matching VCS connection for GitHub App id {}, removing orphaned GitHubAppToken {} for owner {}",
                    gitHubAppToken.getAppId(), gitHubAppToken.getId(), gitHubAppToken.getOwner());
            try {
                scheduleGitHubAppTokenService.deleteTask(gitHubAppToken.getId().toString());
            } catch (SchedulerException e) {
                log.error("Failed to delete refresh schedule for orphaned GitHubAppToken {}, error {}",
                        gitHubAppToken.getId(), e);
            }
            gitHubAppTokenRepository.delete(gitHubAppToken);
            return null;
        }
        String jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
        GitHubAppInstallationToken installationToken = fetchGitHubAppInstallationToken(
                gitHubAppToken.getInstallationId(), vcs.getApiUrl(), jws, gitHubAppToken.getOwner());
        gitHubAppToken.setExpiresAt(installationToken.expiresAt());
        return installationToken.token();
    }

    public GitHubAppToken getGitHubAppToken(Vcs vcs, String[] ownerAndRepo)
            throws JsonMappingException, JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        String owner = ownerAndRepo[0].toLowerCase(Locale.ROOT);
        log.info("Getting access token for user/organization {} and vcs {}", owner, vcs.getId());
        GitHubAppToken gitHubAppToken = gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(
                Objects.requireNonNull(vcs.getId(), "GitHub App tokens require a persisted VCS connection"),
                vcs.getClientId(), owner);
        if (gitHubAppToken == null) {
            log.info("No token found in GitHubAppToken table, fetching new token");
            gitHubAppToken = fetchGitHubAppInstallationToken(vcs, owner, ownerAndRepo[1]);
        } else if (isExpired(gitHubAppToken.getExpiresAt())) {
            log.info("Cached GitHub App token for user/organization {} is expired or missing an expiry, refreshing",
                    owner);
            String jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
            GitHubAppInstallationToken installationToken = fetchGitHubAppInstallationToken(
                    gitHubAppToken.getInstallationId(), vcs.getApiUrl(), jws, owner);
            gitHubAppToken.setToken(installationToken.token());
            gitHubAppToken.setExpiresAt(installationToken.expiresAt());
            gitHubAppToken = gitHubAppTokenRepository.save(gitHubAppToken);
        }

        log.info("Token fetched for user/organization {}", owner);

        return gitHubAppToken;
    }

    // Generates a new access token for a specific installation of the app that
    // hasn't been saved in the GitHubAppToken table yet
    private GitHubAppToken fetchGitHubAppInstallationToken(Vcs vcs, String owner, String repo)
            throws JsonMappingException, JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        String jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
        String url = vcs.getApiUrl() + "/repos/" + owner + "/" + repo + "/installation";
        ResponseEntity<String> response = callGithubAPI("", url, HttpMethod.GET, jws, owner);
        if (response.getStatusCode().value() != 200 || response.getBody() == null || response.getBody().isBlank()) {
            throw new VcsTokenAcquisitionException("Could not resolve GitHub App installation", null, false);
        }
        String installationId = objectMapper.readTree(response.getBody()).path("id").asText("");
        if (installationId.isBlank()) {
            throw new VcsTokenAcquisitionException("GitHub App installation id is missing", null, false);
        }

        GitHubAppInstallationToken installationToken = fetchGitHubAppInstallationToken(
                installationId, vcs.getApiUrl(), jws, owner);
        GitHubAppToken gitHubAppToken = new GitHubAppToken();
        gitHubAppToken.setVcsId(vcs.getId());
        gitHubAppToken.setInstallationId(installationId);
        gitHubAppToken.setOwner(owner);
        gitHubAppToken.setAppId(vcs.getClientId());
        gitHubAppToken.setToken(installationToken.token());
        gitHubAppToken.setExpiresAt(installationToken.expiresAt());
        try {
            gitHubAppToken = gitHubAppTokenRepository.insertToken(gitHubAppToken);
        } catch (DataIntegrityViolationException conflict) {
            GitHubAppToken winner = gitHubAppTokenRepository.findAfterConcurrentInsert(
                    vcs.getId(), vcs.getClientId(), owner);
            if (winner == null || winner.getToken() == null || winner.getToken().isBlank()
                    || isExpired(winner.getExpiresAt())) {
                throw new VcsTokenAcquisitionException("Could not store GitHub App installation token", null, true);
            }
            // Only the successful insert schedules a refresh.
            return winner;
        }
        log.info("Successfully saved token for user/organization {} and vcs {}", owner, vcs.getId());
        // Schedule a job to refresh the token every 55 minutes
        try {
            log.info("Scheduling task to refresh GitHub App token for owner/organization {}", gitHubAppToken.getOwner());
            scheduleGitHubAppTokenService.createTask(3300, gitHubAppToken.getId().toString());
            log.info("Successfully created schedule task to refresh GitHub App token for owner/organization {}",
                    gitHubAppToken.getOwner());
        } catch (SchedulerException e) {
            log.error("Failed to create schedule task to refresh GitHub App token for owner/organization {}, error {}",
                    gitHubAppToken.getOwner(), e);
        }
        return gitHubAppToken;
    }

    // Gets the access token with app installation ID for a specific installation of
    // the app
    private GitHubAppInstallationToken fetchGitHubAppInstallationToken(String installationId, String vcsApiUrl,
            String jws, String owner) throws JsonProcessingException, VcsTokenAcquisitionException {
        String url = vcsApiUrl + "/app/installations/" + installationId + "/access_tokens";
        log.debug("Getting access token for installation {} on user/organization {}", installationId, owner);
        ResponseEntity<String> tokenResponse = callGithubAPI("", url, HttpMethod.POST, jws, owner);
        if (tokenResponse.getStatusCode().value() != 201 || tokenResponse.getBody() == null
                || tokenResponse.getBody().isBlank()) {
            throw new VcsTokenAcquisitionException("Could not acquire GitHub App installation token", null, false);
        }
        JsonNode rootNode = objectMapper.readTree(tokenResponse.getBody());
        String token = rootNode.path("token").asText("");
        if (token.isBlank()) {
            throw new VcsTokenAcquisitionException("GitHub App installation token is missing", null, false);
        }
        String expiresAtText = rootNode.path("expires_at").asText("");
        Instant expiresAt = expiresAtText.isEmpty() ? null : Instant.parse(expiresAtText);
        return new GitHubAppInstallationToken(token, expiresAt);
    }

    private boolean isExpired(Instant expiresAt) {
        return expiresAt == null || !expiresAt.isAfter(Instant.now().plus(EXPIRY_SAFETY_BUFFER));
    }

    private record GitHubAppInstallationToken(String token, Instant expiresAt) {
    }

    // Generates a JWT token for the GitHub App
    private String generateJWT(String clientId, String privateKey)
            throws NoSuchAlgorithmException, InvalidKeySpecException {
        String keyPem = privateKey.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll(System.lineSeparator(), "");

        PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyPem));
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        PrivateKey key = keyFactory.generatePrivate(keySpec);

        // GitHub rejects a JWT if, from its own clock, "iat" looks like it's in the
        // future or "exp" is more than 10 minutes out. Backdating "iat" by 60 seconds
        // and keeping "exp" a bit under the 10-minute cap gives room for clock drift
        // between this server and GitHub's, as GitHub's own docs recommend.
        Instant now = Instant.now();
        String jws = Jwts.builder()
                .setIssuer(clientId)
                .setIssuedAt(Date.from(now.minus(60, ChronoUnit.SECONDS)))
                .setExpiration(Date.from(now.plus(9, ChronoUnit.MINUTES)))
                .signWith(key, SignatureAlgorithm.RS256)
                .compact();
        return jws;
    }

    // Calls the GitHub API. owner is used only to produce a safe, non-sensitive classification
    // message if the call fails (see GitHubHttpErrors) - never logged/returned on success.
    private ResponseEntity<String> callGithubAPI(String body, String apiUrl, HttpMethod method, String jws,
            String owner) throws VcsTokenAcquisitionException {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/vnd.github+json");
        headers.set("Authorization", "Bearer " + jws);
        headers.set("X-GitHub-Api-Version", "2022-11-28");
        if (body != null && !body.isEmpty()) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        try {
            RestClient.RequestBodySpec request = restClient.method(method)
                    .uri(apiUrl)
                    .headers(requestHeaders -> requestHeaders.putAll(headers));
            if (body != null) {
                request.body(body);
            }
            return request.retrieve().toEntity(String.class);
        } catch (RestClientException e) {
            throw GitHubHttpErrors.classify(e, owner);
        }
    }

    /**
     * Obtains an ephemeral, read-only installation access token with permissions {"contents": "read"}.
     * By default (scopeToSingleRepo=true), the token is restricted strictly to the single repository
     * being cloned; operators who require cross-repository private Git submodules can set
     * io.terrakube.vcs.github.scope-to-single-repo=false while keeping read-only contents permission.
     * Tokens are cached across API pods in Redis encrypted via EncryptionService until 10 minutes before expiry.
     */
    public String getReadOnlyRepositoryAccessToken(Vcs vcs, String[] ownerAndRepo)
            throws JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        if (ownerAndRepo == null || ownerAndRepo.length < 2
                || ownerAndRepo[0] == null || ownerAndRepo[0].isBlank()
                || ownerAndRepo[1] == null || ownerAndRepo[1].isBlank()) {
            throw new IllegalArgumentException("ownerAndRepo must contain both owner and repository name");
        }
        String owner = ownerAndRepo[0];
        String repo = ownerAndRepo[1].replaceAll("\\.git$", "");
        String ownerLower = owner.toLowerCase(Locale.ROOT);
        String repoLower = repo.toLowerCase(Locale.ROOT);
        log.debug("Getting scoped read-only access token for repository {}/{} and vcs {}", owner, repo, vcs.getId());

        String jws = null;
        String installationId = null;
        GitHubAppToken existingAppToken = vcs.getId() == null ? null
                : gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(vcs.getId(), vcs.getClientId(), ownerLower);
        if (existingAppToken != null && existingAppToken.getInstallationId() != null
                && !existingAppToken.getInstallationId().isEmpty()) {
            installationId = existingAppToken.getInstallationId();
            log.debug("Reusing cached installation id {} for owner {}", installationId, owner);
        }

        String installationCacheKey = vcs.getId() != null
                ? INSTALLATION_ID_REDIS_PREFIX + vcs.getId() + ":" + vcs.getClientId() + ":" + ownerLower + ":" + repoLower
                : null;
        if ((installationId == null || installationId.isEmpty()) && installationCacheKey != null && redisTemplate != null) {
            try {
                Object cachedInstallationId = redisTemplate.opsForValue().get(installationCacheKey);
                if (cachedInstallationId instanceof String cachedId && !cachedId.isEmpty()) {
                    installationId = cachedId;
                    log.debug("Reusing Redis-cached installation id {} for {}/{}", installationId, owner, repo);
                }
            } catch (RuntimeException e) {
                log.warn("Failed to read GitHub App installation id from Redis for {}/{}: {}", owner, repo, e.getMessage());
            }
        }

        if (installationId == null || installationId.isEmpty()) {
            jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
            String url = vcs.getApiUrl() + "/repos/" + owner + "/" + repo + "/installation";
            log.debug("Fetching installation id for {}/{} using url {}", owner, repo, url);
            ResponseEntity<String> tokenResponse = callGithubAPI("", url, HttpMethod.GET, jws, owner);
            if (tokenResponse.getStatusCode().value() == 200) {
                JsonNode rootNode = objectMapper.readTree(tokenResponse.getBody());
                installationId = rootNode.path("id").asText();
                if (installationId != null && !installationId.isEmpty() && installationCacheKey != null && redisTemplate != null) {
                    try {
                        redisTemplate.opsForValue().set(installationCacheKey, installationId, INSTALLATION_ID_CACHE_TTL);
                    } catch (RuntimeException e) {
                        log.warn("Failed to cache GitHub App installation id in Redis for {}/{}: {}", owner, repo, e.getMessage());
                    }
                }
            }
        }

        if (installationId == null || installationId.isEmpty()) {
            throw new VcsTokenAcquisitionException("Could not resolve GitHub App installation id for " + owner + "/" + repo, null, false);
        }

        String scopeSegment = scopeToSingleRepo ? repoLower : "*";
        String tokenCacheKey = vcs.getId() != null
                ? SCOPED_TOKEN_REDIS_PREFIX + vcs.getId() + ":" + vcs.getClientId() + ":" + installationId + ":" + ownerLower + ":" + scopeSegment
                : null;
        if (tokenCacheKey != null && redisTemplate != null && encryptionService != null) {
            try {
                Object cached = redisTemplate.opsForValue().get(tokenCacheKey);
                if (cached instanceof String encrypted && !encrypted.isBlank()) {
                    String decrypted = encryptionService.decrypt(encrypted);
                    if (decrypted != null && !decrypted.isEmpty()) {
                        log.debug("Reusing encrypted Redis-cached read-only token for {}/{} (vcs {})", owner, repo, vcs.getId());
                        return decrypted;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Failed to read/decrypt cached GitHub App token from Redis, minting fresh token: {}", e.getMessage());
            }
        }

        if (jws == null) {
            jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
        }

        Map<String, Object> requestBodyMap = new HashMap<>();
        if (scopeToSingleRepo) {
            requestBodyMap.put("repositories", List.of(repo));
        }
        requestBodyMap.put("permissions", Map.of("contents", "read"));
        String requestBody = objectMapper.writeValueAsString(requestBodyMap);

        String accessTokensUrl = vcs.getApiUrl() + "/app/installations/" + installationId + "/access_tokens";
        log.debug("Requesting read-only installation token for installation {} on repo {}/{} (singleRepoScope={})",
                installationId, owner, repo, scopeToSingleRepo);
        ResponseEntity<String> tokenResponse = callGithubAPI(requestBody, accessTokensUrl, HttpMethod.POST, jws, owner);
        if (tokenResponse.getStatusCode().value() == 201) {
            JsonNode rootNode = objectMapper.readTree(tokenResponse.getBody());
            String token = rootNode.path("token").asText();
            if (token != null && !token.isEmpty()) {
                String expiresAtText = rootNode.path("expires_at").asText();
                Instant expiresAt = expiresAtText.isEmpty() ? null : Instant.parse(expiresAtText);
                if (tokenCacheKey != null && redisTemplate != null && encryptionService != null && expiresAt != null) {
                    Duration ttl = Duration.between(Instant.now(), expiresAt).minus(SCOPED_TOKEN_EXPIRY_BUFFER);
                    if (!ttl.isZero() && !ttl.isNegative()) {
                        try {
                            String encrypted = encryptionService.encrypt(token);
                            redisTemplate.opsForValue().set(tokenCacheKey, encrypted, ttl);
                        } catch (RuntimeException e) {
                            log.warn("Failed to cache encrypted GitHub App token in Redis for {}/{}: {}", owner, repo, e.getMessage());
                        }
                    }
                }
                log.debug("Successfully acquired read-only token for {}/{}", owner, repo);
                return token;
            }
        }

        throw new VcsTokenAcquisitionException("Failed to acquire scoped GitHub App token for " + owner + "/" + repo, null, false);
    }

    // Generates the app-level JWT used to call GitHub App management endpoints (e.g. listing installations)
    public String generateAppJwt(Vcs vcs) throws NoSuchAlgorithmException, InvalidKeySpecException {
        return generateJWT(vcs.getClientId(), vcs.getPrivateKey());
    }

    // Exposes the installation access token fetch for callers that already know the installation id
    // (e.g. repository discovery, where the installation is picked from /app/installations)
    public String getInstallationToken(String installationId, String apiUrl, String jws, String owner)
            throws JsonProcessingException, VcsTokenAcquisitionException {
        return fetchGitHubAppInstallationToken(installationId, apiUrl, jws, owner).token();
    }

    // Calls a GitHub API endpoint authenticated with the app JWT (used for /app/installations).
    // Unused by any caller today (repository discovery uses its own local callAppApi); kept for
    // API compatibility.
    public ResponseEntity<String> callGithubAppApi(String apiUrl, HttpMethod method, String jws)
            throws VcsTokenAcquisitionException {
        return callGithubAPI("", apiUrl, method, jws, "unknown");
    }

    // Shared with GitHubRepositoryDiscoveryService so both reach GitHub through the same proxy and
    // timeout settings.
    public RestClient getRestClientWithProxy() {
        return restClient;
    }

    // Exposed for tests: the client every GitHub App call goes through.
    java.net.http.HttpClient httpClient() {
        return httpClient;
    }

    // shutdownNow rather than close: close waits for calls in flight, up to the 30s read timeout.
    @PreDestroy
    void closeHttpClient() {
        httpClient.shutdownNow();
    }

    private static java.net.http.HttpClient createHttpClient() {
        // java.net.http.HttpClient never follows redirects unless told to; that stays so.
        if (isSet("http.proxyHost") || isSet("https.proxyHost")) {
            log.info("GitHub RestClient proxy: http {}:{}, https {}:{}, nonProxyHosts {}",
                    System.getProperty("http.proxyHost"), System.getProperty("http.proxyPort"),
                    System.getProperty("https.proxyHost"), System.getProperty("https.proxyPort"),
                    System.getProperty("http.nonProxyHosts"));
        } else {
            log.info("No proxy setup");
        }
        return java.net.http.HttpClient.newBuilder()
                .connectTimeout(RestClientFactory.DEFAULT_CONNECT_TIMEOUT)
                .proxy(new GitHubProxySelector())
                .build();
    }

    private static RestClient createRestClient(java.net.http.HttpClient httpClient) {
        // JdkClientHttpRequestFactory (java.net.http.HttpClient) is used instead of the
        // legacy SimpleClientHttpRequestFactory (java.net.HttpURLConnection): the latter
        // was observed to intermittently return an empty error body even when the server
        // sent one (e.g. GitHub's actual "'Expiration time' claim..." message came back
        // as "[no body]"), which made failures from this client impossible to diagnose.
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(RestClientFactory.DEFAULT_READ_TIMEOUT);
        return RestClientFactory.builder(requestFactory).build();
    }

    // Set the way the JDK's proxy selector reads it: an empty value counts as unset.
    private static boolean isSet(String property) {
        String value = System.getProperty(property);
        return value != null && !value.isEmpty();
    }

    /**
     * The JDK's default proxy selector (https.proxyHost/Port, http.proxyHost/Port,
     * http.nonProxyHosts), plus two rules the per-call client had. An https URL with no
     * https.proxyHost set goes through http.proxyHost unless http.nonProxyHosts excludes its host.
     * A proxy port the JDK rejects as out of range becomes the JDK's own default for an unset one
     * (80 for http.proxyPort, 443 for https.proxyPort) instead of failing every call. The default selector reads the properties on every request and returns an
     * unresolved proxy address, so the proxy's name is resolved when each connection is opened.
     */
    static final class GitHubProxySelector extends ProxySelector {

        @Override
        public List<Proxy> select(URI uri) {
            ProxySelector system = ProxySelector.getDefault();
            if (system == null) {
                return List.of(Proxy.NO_PROXY);
            }
            boolean https = "https".equalsIgnoreCase(uri.getScheme());
            if (!https || uri.getHost() == null || isSet("https.proxyHost")) {
                return selectOrDefaultPort(system, uri, https ? "https" : "http");
            }
            try {
                return selectOrDefaultPort(system,
                        new URI("http", null, uri.getHost(), uri.getPort(), "/", null, null), "http");
            } catch (URISyntaxException _) {
                return system.select(uri);
            }
        }

        // DefaultProxySelector applies http.nonProxyHosts before it reads the port, so it only
        // throws here when the request would go through the proxy.
        private static List<Proxy> selectOrDefaultPort(ProxySelector system, URI uri, String prefix) {
            try {
                return system.select(uri);
            } catch (IllegalArgumentException e) {
                String host = System.getProperty(prefix + ".proxyHost");
                if (host == null || host.isEmpty()) {
                    throw e;
                }
                int defaultPort = "https".equals(prefix) ? 443 : 80;
                log.warn("{}.proxyPort '{}' is out of range, using port {}", prefix,
                        System.getProperty(prefix + ".proxyPort"), defaultPort);
                return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, defaultPort)));
            }
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            ProxySelector system = ProxySelector.getDefault();
            if (system != null) {
                system.connectFailed(uri, address, failure);
            }
        }
    }
}
