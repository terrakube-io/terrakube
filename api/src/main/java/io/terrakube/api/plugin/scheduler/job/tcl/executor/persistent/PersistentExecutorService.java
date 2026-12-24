package io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeoutException;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorBootstrapTokenService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorContext;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.job.Job;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.SecretKey;

@Slf4j
@Service
public class PersistentExecutorService {

    private final String executorUrl;

    private final GlobalVarRepository globalVarRepository;

    private final WebClient.Builder webClientBuilder;

    private final String base64KeyInternal;

    @Autowired(required = false)
    private AgentUrlValidator agentUrlValidator;

    @Autowired(required = false)
    private ExecutorBootstrapTokenService bootstrapTokenService;

    @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}")
    private boolean bootstrapAuthEnabled;

    // Manual all-args constructor because Lombok will not copy @Value
    @Autowired
    public PersistentExecutorService(
        @Value("${io.terrakube.executor.url}") String executorUrl,
        GlobalVarRepository globalVarRepository,
        WebClient.Builder webClientBuilder,
        @Value("${io.terrakube.token.internal}") String internalJwtSecret) {
            this.executorUrl = executorUrl;
            this.globalVarRepository = globalVarRepository;
            this.webClientBuilder = webClientBuilder;
            this.base64KeyInternal = internalJwtSecret;
            this.agentUrlValidator = new AgentUrlValidator(false);
    }

    public void setAgentUrlValidator(AgentUrlValidator agentUrlValidator) {
        this.agentUrlValidator = agentUrlValidator;
    }

    public void setBootstrapAuth(boolean bootstrapAuthEnabled, ExecutorBootstrapTokenService bootstrapTokenService) {
        this.bootstrapAuthEnabled = bootstrapAuthEnabled;
        this.bootstrapTokenService = bootstrapTokenService;
    }

    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration OUTER_BLOCK_SLACK = Duration.ofSeconds(10);

    private Duration responseTimeout = RESPONSE_TIMEOUT;
    private Duration blockSlackTimeout = OUTER_BLOCK_SLACK;

    public void send(Job job, ExecutorContext executorContext) throws ExecutionException {
        WebClient webClient = webClientBuilder
                .clone()
                .clientConnector(ReactorNettyWebClientFactory.connector(responseTimeout))
                .build();

        String executorUrlForRequest;
        try {
            executorUrlForRequest = getExecutorUrl(job);
        } catch (Exception e) {
            throw new ExecutionException(e);
        }

        // The executor answers POST /api/v1/terraform-rs with 202 Accepted the moment it has
        // queued the job for asynchronous execution. Its response body is NOT an API/executor
        // compatibility contract - deserializing it as ExecutorContext once meant a completed
        // run could be marked failed just because the acknowledgement body was shaped for a
        // different executor version. Read a bodyless entity: dispatch success is the 202 alone.
        // Keep an outer block deadline (responseTimeout + 10s) so Netty's per-phase handlers fire
        // first on connected sockets while still bounding stuck pool-acquire or DNS calls under
        // ExecutionLease.
        boolean useBootstrap = bootstrapAuthEnabled;
        if (useBootstrap && bootstrapTokenService == null) throw new ExecutionException("Bootstrap service is required");
        String bearerToken = useBootstrap ? bootstrapTokenService.stage(executorContext) : generateSystemToken();
        Object requestBody = useBootstrap ? Map.of() : executorContext;

        ResponseEntity<Void> response = null;
        try {
            response = webClient.post()
                    .uri(executorUrlForRequest)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + bearerToken)
                    .bodyValue(requestBody)
                    .retrieve()
                    .toBodilessEntity()
                    .block(responseTimeout.plus(blockSlackTimeout));
        } catch (Exception ex) {
            if (isBlockingTimeout(ex)) {
                throw new ExecutorUnavailableException(
                        ex.getMessage() + String.format(" (awaiting acknowledgement from %s; request may have been accepted)", executorUrlForRequest),
                        ex, true, true);
            }
            if (ex instanceof WebClientRequestException wcreq) {
                boolean preConnect = isPreConnectFailure(wcreq);
                String detail = preConnect
                        ? String.format(" Cannot connect to executor at %s. Check that the executor is running and reachable (io.terrakube.executor.url / AzBuilderExecutorUrl).", executorUrlForRequest)
                        : String.format(" (awaiting acknowledgement from %s; request may have been accepted)", executorUrlForRequest);
                throw new ExecutorUnavailableException(wcreq.getMessage() + detail, wcreq, !preConnect, true);
            }
            if (ex instanceof WebClientResponseException wcre && wcre.getStatusCode().equals(HttpStatus.ACCEPTED)) {
                // Status 202 already arrived; only draining the ignored response body failed.
                log.warn("Executor at {} returned 202 Accepted before closing response body ({}); treating dispatch as accepted",
                        executorUrlForRequest, wcre.getMessage());
                return;
            }
            if (ex instanceof WebClientResponseException wcre && isRetryableGatewayStatus(wcre.getStatusCode())) {
                // 503 rejects admission before creating a job; 502/504 can happen after the
                // executor already accepted the POST and only the upstream response was lost.
                // Only 503 comes from the executor itself (it is full); 502/504 mean it did not answer.
                boolean full = wcre.getStatusCode().equals(HttpStatus.SERVICE_UNAVAILABLE);
                throw new ExecutorUnavailableException(
                        "Executor at " + executorUrlForRequest + " returned " + wcre.getStatusCode().value() + ", will retry",
                        wcre, !full, !full);
            }
            throw new ExecutionException(ex.getMessage(), ex);
        }

        log.debug("Sending Job: /n {}", executorContext.toBuilder()
                .accessToken("****")
                .moduleSshKey("****")
                .build());
        log.info("Response Status: {}", response.getStatusCode().value());

        if (!response.getStatusCode().equals(HttpStatus.ACCEPTED)) {
            throw new ExecutionException(String.format("Executor error status %s", response.getStatusCode()));
        }
    }

    // 503 (per-pod admission control) plus the two proxy/ingress statuses that show up when the
    // hop between the API and the executor fails rather than the executor itself - retryable
    // capacity/transport problems, not a broken job.
    private static boolean isRetryableGatewayStatus(HttpStatusCode status) {
        return status.equals(HttpStatus.SERVICE_UNAVAILABLE)
                || status.equals(HttpStatus.BAD_GATEWAY)
                || status.equals(HttpStatus.GATEWAY_TIMEOUT);
    }

    static boolean isPreConnectFailure(Throwable throwable) {
        for (Throwable c = throwable; c != null; c = c.getCause()) {
            if (c instanceof ConnectException || c instanceof UnknownHostException
                    || c instanceof NoRouteToHostException || c instanceof UnresolvedAddressException) {
                return true;
            }
        }
        return false;
    }

    static boolean isBlockingTimeout(Throwable throwable) {
        return throwable instanceof IllegalStateException && throwable.getCause() instanceof TimeoutException;
    }

    /**
     * @param url     where the job is sent
     * @param trusted whether an operator set it ({@code io.terrakube.executor.url}); the others are set by the users of
     *                an organization and are checked against the SSRF rules
     */
    private record ExecutorTarget(String url, boolean trusted) {
    }

    private String getExecutorUrl(Job job) throws URISyntaxException {
        var agent = io.terrakube.api.plugin.execution.ExecutionSettings.agent(job.getWorkspace());
        ExecutorTarget target = agent != null
                ? new ExecutorTarget(agent.getUrl() + "/api/v1/terraform-rs", false)
                : defaultExecutor(job);
        log.info("Job {} Executor agent url: {}", job.getId(), target.url());
        if (!target.trusted()) {
            if (agentUrlValidator == null) {
                agentUrlValidator = new AgentUrlValidator(false);
            }
            agentUrlValidator.validate("agent", target.url());
        }
        return new URI(target.url()).normalize().toString();
    }

    private ExecutorTarget defaultExecutor(Job job) {
        Optional<Globalvar> executor = globalVarRepository.findByOrganizationAndKey(job.getOrganization(),
                "TERRAKUBE_DEFAULT_EXECUTOR");
        if (executor.isPresent()) {
            log.info("Found executor url {}", executor.get().getValue());
            return new ExecutorTarget(executor.get().getValue() + "/api/v1/terraform-rs", false);
        }
        // The chart's default is the executor Service, a private address by design.
        log.info("No default executor found, using default executor url {}", this.executorUrl);
        return new ExecutorTarget(this.executorUrl, true);
    }

    // ExecutorManagerResolver in terrakube/executor pins iss="TERRAKUBE_INTERNAL",
    // sub="Terrakube Internal (Token)", aud="TERRAKUBE_INTERNAL", and absence of workspaceId.
    public String generateSystemToken() {
        return Jwts.builder()
                .issuer("TERRAKUBE_INTERNAL")
                .subject(String.format("%s (Token)", "Terrakube Internal"))
                .audience().add("TERRAKUBE_INTERNAL").and()
                .id(UUID.randomUUID().toString())
                .claim("email", "internal@terrakube.io")
                .claim("email_verified", true)
                .claim("name", "Terrakube Api")
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(
                        Instant.now().plus(10, ChronoUnit.SECONDS)
                        )
                ).signWith(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(this.base64KeyInternal))).compact();
    }
}
