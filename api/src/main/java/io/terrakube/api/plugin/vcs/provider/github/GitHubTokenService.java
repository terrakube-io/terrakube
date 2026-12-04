package io.terrakube.api.plugin.vcs.provider.github;

import java.net.InetSocketAddress;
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

import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClient;
import io.terrakube.api.plugin.scheduler.ScheduleGitHubAppTokenService;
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
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GitHubTokenService implements GetAccessToken<GitHubToken> {

    private static final String DEFAULT_ENDPOINT = "https://github.com";
    // Treat a cached token as expired slightly before GitHub actually expires it,
    // so a request never races the real expiry.
    private static final Duration EXPIRY_SAFETY_BUFFER = Duration.ofMinutes(1);

    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    GitHubAppTokenRepository gitHubAppTokenRepository;
    @Autowired
    VcsRepository vcsRepository;
    @Autowired
    ScheduleGitHubAppTokenService scheduleGitHubAppTokenService;

    private static final int DEFAULT_PROXY_PORT = 80;

    private final RestClient restClient = createRestClientWithProxy();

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

        GitHubToken gitHubToken = client.post().uri(uriBuilder -> uriBuilder.path("/login/oauth/access_token")
                        .queryParam("client_id", clientId)
                        .queryParam("client_secret", clientSecret)
                        .queryParam("code", tempCode)
                        .build())
                .retrieve().bodyToMono(GitHubToken.class).block(Duration.ofSeconds(30));

        if (gitHubToken != null)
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
        Vcs vcs = vcsRepository.findFirstByClientId(gitHubAppToken.getAppId());
        if (vcs == null) {
            log.warn("No Vcs found for GitHub App id {}, removing orphaned GitHubAppToken {} for owner {}",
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
        log.info("Getting access token for user/organization {} and vcs {}", ownerAndRepo[0], vcs.getId());
        GitHubAppToken gitHubAppToken = gitHubAppTokenRepository.findByAppIdAndOwner(vcs.getClientId(), ownerAndRepo[0]);
        if (gitHubAppToken == null) {
            log.info("No token found in GitHubAppToken table, fetching new token");
            gitHubAppToken = fetchGitHubAppInstallationToken(vcs, ownerAndRepo);
        } else if (isExpired(gitHubAppToken.getExpiresAt())) {
            log.info("Cached GitHub App token for user/organization {} is expired or missing an expiry, refreshing",
                    ownerAndRepo[0]);
            String jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
            GitHubAppInstallationToken installationToken = fetchGitHubAppInstallationToken(
                    gitHubAppToken.getInstallationId(), vcs.getApiUrl(), jws, ownerAndRepo[0]);
            gitHubAppToken.setToken(installationToken.token());
            gitHubAppToken.setExpiresAt(installationToken.expiresAt());
            gitHubAppToken = gitHubAppTokenRepository.save(gitHubAppToken);
        }

        log.info("Token fetched for user/organization {}", ownerAndRepo[0]);
        log.debug("Token: {}", gitHubAppToken.getToken());

        return gitHubAppToken;
    }

    // Generates a new access token for a specific installation of the app that
    // hasn't been saved in the GitHubAppToken table yet
    private GitHubAppToken fetchGitHubAppInstallationToken(Vcs vcs, String[] ownerAndRepo)
            throws JsonMappingException, JsonProcessingException, NoSuchAlgorithmException, InvalidKeySpecException,
            VcsTokenAcquisitionException {
        GitHubAppToken gitHubAppToken = new GitHubAppToken();

        String jws = generateJWT(vcs.getClientId(), vcs.getPrivateKey());
        log.info("Generated JWT token for GitHub App");
        String url = vcs.getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/installation";
        log.info("Getting access token for user/organization {} using url {}", ownerAndRepo[0], url);
        ResponseEntity<String> tokenResponse = callGithubAPI("", url, HttpMethod.GET, jws, ownerAndRepo[0]);
        if (tokenResponse.getStatusCode().value() == 200) {
            log.info("Successfully fetched access token for user/organization {} and vcs {}", ownerAndRepo[0], vcs.getId());
            JsonNode rootNode = objectMapper.readTree(tokenResponse.getBody());
            String installationId = rootNode.path("id").asText();
            //gitHubAppToken.setId(UUID.randomUUID());
            gitHubAppToken.setInstallationId(installationId);
            gitHubAppToken.setOwner(ownerAndRepo[0]);
            gitHubAppToken.setAppId(vcs.getClientId());
            GitHubAppInstallationToken installationToken = fetchGitHubAppInstallationToken(installationId,
                    vcs.getApiUrl(), jws, ownerAndRepo[0]);
            gitHubAppToken.setToken(installationToken.token());
            gitHubAppToken.setExpiresAt(installationToken.expiresAt());
        }

        gitHubAppToken = gitHubAppTokenRepository.save(gitHubAppToken);
        log.info("Successfully saved token for user/organization {} and vcs {}", ownerAndRepo[0], vcs.getId());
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
        String token = null;
        Instant expiresAt = null;
        String url = vcsApiUrl + "/app/installations/" + installationId + "/access_tokens";
        log.debug("Getting access token for installation {} on user/organization {}", installationId, owner);
        ResponseEntity<String> tokenResponse = callGithubAPI("", url, HttpMethod.POST, jws, owner);
        if (tokenResponse.getStatusCode().value() == 201) {
            JsonNode rootNode = objectMapper.readTree(tokenResponse.getBody());
            token = rootNode.path("token").asText();
            String expiresAtText = rootNode.path("expires_at").asText();
            expiresAt = expiresAtText.isEmpty() ? null : Instant.parse(expiresAtText);
        }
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

        log.debug("Stripped PKCS8 private key starting with {} and ending with {}", keyPem.substring(0, 10),
                keyPem.substring(keyPem.length() - 10));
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

    private static RestClient createRestClientWithProxy() {
        // JdkClientHttpRequestFactory (java.net.http.HttpClient) is used instead of the
        // legacy SimpleClientHttpRequestFactory (java.net.HttpURLConnection): the latter
        // was observed to intermittently return an empty error body even when the server
        // sent one (e.g. GitHub's actual "'Expiration time' claim..." message came back
        // as "[no body]"), which made failures from this client impossible to diagnose.
        // java.net.http.HttpClient never follows redirects unless told to; that stays so.
        java.net.http.HttpClient.Builder httpClient = java.net.http.HttpClient.newBuilder()
                .connectTimeout(RestClientFactory.DEFAULT_CONNECT_TIMEOUT);
        InetSocketAddress proxyAddress = proxyAddressFromSystemProperties();
        if (proxyAddress != null) {
            log.info("RestClient proxy host: {} port: {}", proxyAddress.getHostString(), proxyAddress.getPort());
            httpClient.proxy(java.net.ProxySelector.of(proxyAddress));
        } else {
            log.info("No proxy setup");
        }
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient.build());
        requestFactory.setReadTimeout(RestClientFactory.DEFAULT_READ_TIMEOUT);
        return RestClientFactory.builder(requestFactory).build();
    }

    // -Dhttp.proxyHost / -Dhttp.proxyPort, read once when the bean is built. A bad value must not
    // throw here: that would stop the whole API from starting, where the per-call lookup this
    // replaces only made GitHub App calls fail. A missing, non-numeric or out-of-range port falls back
    // to 80, the default the JDK's own proxy selector uses for http.proxyPort, so GitHub calls still
    // go through the configured proxy host. A blank host means no proxy, as for the JDK.
    static InetSocketAddress proxyAddressFromSystemProperties() {
        String proxyHost = System.getProperty("http.proxyHost");
        if (proxyHost == null || proxyHost.isBlank()) {
            return null;
        }
        String proxyPortValue = System.getProperty("http.proxyPort");
        int proxyPort = DEFAULT_PROXY_PORT;
        try {
            int parsed = Integer.parseInt(proxyPortValue == null ? "" : proxyPortValue.trim());
            if (parsed > 0 && parsed <= 65535) {
                proxyPort = parsed;
            } else {
                log.warn("http.proxyPort '{}' is out of range, using port {}", proxyPortValue, DEFAULT_PROXY_PORT);
            }
        } catch (NumberFormatException _) {
            log.warn("http.proxyPort '{}' is missing or not a number, using port {}", proxyPortValue, DEFAULT_PROXY_PORT);
        }
        return new InetSocketAddress(proxyHost, proxyPort);
    }
}
