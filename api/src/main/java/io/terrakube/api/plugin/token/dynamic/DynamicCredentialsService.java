package io.terrakube.api.plugin.token.dynamic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.terrakube.common.credentials.AwsWebIdentity;
import io.terrakube.common.credentials.DynamicCredentialFlags;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Exceptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.rs.job.Job;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@Slf4j
@Service
public class DynamicCredentialsService {

    @Value("#{@publicUrls.issuerHost()}")
    String hostname;

    @Value("${io.terrakube.dynamic.credentials.hostname}")
    String overrideHostname;

    @Autowired
    DynamicCredentialSigner signingProvider;

    @Value("${io.terrakube.dynamic.credentials.kid}")
    String kid;

    @Value("${io.terrakube.dynamic.credentials.ttl}")
    int dynamicCredentialTtl;

    @Value("${io.terrakube.dynamic.credentials.vault.connect-timeout-seconds:3}")
    int vaultConnectTimeoutSeconds;

    @Value("${io.terrakube.dynamic.credentials.vault.read-timeout-seconds:10}")
    int vaultReadTimeoutSeconds;

    @Value("${io.terrakube.dynamic.credentials.vault.deadline-seconds:20}")
    int vaultDeadlineSeconds;

    private static final int VAULT_MAX_ATTEMPTS = 2;

    // The characters AWS allows in a session tag value, minus ':', and AWS's 256-character limit.
    private static final int MAX_SESSION_TAG_VALUE_LENGTH = 256;
    private static final Pattern SESSION_TAG_VALUE =
            Pattern.compile("[A-Za-z0-9 _./=+@-]{1," + MAX_SESSION_TAG_VALUE_LENGTH + "}");

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    WebClient.Builder webClientBuilder;

    // Global kill switch (default true); see io.terrakube.dynamic.credentials.run-phase.enabled.
    @Value("${io.terrakube.dynamic.credentials.run-phase.enabled:true}")
    boolean runPhaseEnabled = true;

    // Opt-in flag (default false); see io.terrakube.dynamic.credentials.project-in-subject.enabled.
    @Value("${io.terrakube.dynamic.credentials.project-in-subject.enabled:false}")
    boolean projectInSubjectEnabled = false;

    // Opt-in flag (default false); see io.terrakube.dynamic.credentials.project-only-subject.enabled.
    @Value("${io.terrakube.dynamic.credentials.project-only-subject.enabled:false}")
    boolean projectOnlySubjectEnabled = false;

    static final String RUN_PHASE_PLAN = "plan";
    static final String RUN_PHASE_APPLY = "apply";
    private static final Set<String> APPLY_FLOWS = Set.of(FlowType.terraformApply.name(),
            FlowType.terraformDestroy.name());

    /**
     * Returns the run phase of a step of the given flow type: "apply" for steps that change
     * infrastructure, "plan" for every other step. Returns null when run-phase credentials are
     * disabled or {@code flowType} is null.
     */
    public String runPhase(String flowType) {
        if (!runPhaseEnabled || flowType == null) {
            return null;
        }
        return APPLY_FLOWS.contains(flowType) ? RUN_PHASE_APPLY : RUN_PHASE_PLAN;
    }

    /**
     * Returns the run phase for a step within a job's TCL flow. Apply and destroy steps receive
     * "apply", and customScripts steps receive "apply" when preceded by an apply or destroy step
     * in the same flow; all other steps receive "plan".
     */
    public String runPhase(Job job, Flow flow) {
        if (!runPhaseEnabled || flow == null || flow.getType() == null) {
            return null;
        }
        if (FlowType.customScripts.name().equals(flow.getType())
                && TclService.hasPrecedingApplyOrDestroy(job, flow)) {
            return RUN_PHASE_APPLY;
        }
        return runPhase(flow.getType());
    }

    private String normalizeRunPhase(String runPhase) {
        if (runPhase != null && !RUN_PHASE_PLAN.equals(runPhase) && !RUN_PHASE_APPLY.equals(runPhase)) {
            throw new IllegalArgumentException("Invalid run phase: " + runPhase);
        }
        return runPhaseEnabled ? runPhase : null;
    }

    /**
     * The subject joins names with ':' (organization:<org>:workspace:<ws>:run_phase:<phase>), so a name containing
     * ':' could produce the subject of another workspace, for example a workspace named "prod:run_phase:apply" that
     * gets the subject of prod's apply phase (GHSA-46v9-49r4-cgrj). Such a name gets no credentials at all.
     */
    private static void requireSubjectSafeName(String kind, String name) {
        if (name != null && name.indexOf(':') >= 0) {
            throw new DynamicCredentialsException(String.format(
                    "Dynamic credentials: the %s name '%s' contains ':', which would make the token subject ambiguous. "
                            + "Rename the %s to use dynamic credentials.", kind, name, kind));
        }
    }

    private static String buildSubject(String organizationName, String projectName, String workspaceName,
            String effectiveRunPhase, boolean includeRunPhaseInSubject, boolean projectOnlySubject) {
        boolean hasProject = projectName != null && !projectName.isBlank();
        if (projectOnlySubject && hasProject) {
            return String.format("organization:%s:project:%s", organizationName, projectName);
        }
        String subject = hasProject
                ? String.format("organization:%s:project:%s:workspace:%s", organizationName, projectName, workspaceName)
                : String.format("organization:%s:workspace:%s", organizationName, workspaceName);
        if (effectiveRunPhase != null && includeRunPhaseInSubject) {
            return subject + ":run_phase:" + effectiveRunPhase;
        }
        return subject;
    }

    // The "_PLAN" variant of a setting for a plan-phase step when it is set, the setting itself otherwise.
    private static String forRunPhase(Map<String, String> workspaceEnvVariables, String key, String runPhase) {
        if (RUN_PHASE_PLAN.equals(runPhase)) {
            String planValue = workspaceEnvVariables.get(key + "_PLAN");
            if (planValue != null && !planValue.isBlank()) {
                return planValue;
            }
        }
        return workspaceEnvVariables.get(key);
    }

    private static boolean isRunPhaseSubjectEnabled(Map<String, String> workspaceEnvVariables) {
        String value = workspaceEnvVariables.get("ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE");
        return value != null && Boolean.parseBoolean(value.trim());
    }

    @Transactional
    public HashMap<String, String> generateDynamicCredentialsAzure(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        String jwtToken = generateJwt(job, workspaceEnvVariables.get("WORKLOAD_IDENTITY_AUDIENCE_AZURE"), null,
                effectiveRunPhase, isRunPhaseSubjectEnabled(workspaceEnvVariables));

        workspaceEnvVariables.put("ARM_OIDC_TOKEN", jwtToken);
        String clientId = forRunPhase(workspaceEnvVariables, "ARM_CLIENT_ID", effectiveRunPhase);
        if (clientId != null) {
            workspaceEnvVariables.put("ARM_CLIENT_ID", clientId);
        }

        return workspaceEnvVariables;
    }

    @Transactional
    public HashMap<String, String> generateDynamicCredentialsVault(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        String jwtToken = generateJwt(job, workspaceEnvVariables.get("WORKLOAD_IDENTITY_VAULT_AUDIENCE"), null,
                effectiveRunPhase, isRunPhaseSubjectEnabled(workspaceEnvVariables));

        String vaultAddress = workspaceEnvVariables.get("VAULT_ADDR");
        String vaultRole = forRunPhase(workspaceEnvVariables, "WORKLOAD_IDENTITY_VAULT_ROLE", effectiveRunPhase);
        if (vaultAddress == null || vaultAddress.isBlank()) {
            throw new DynamicCredentialsException("Vault dynamic credentials: VAULT_ADDR is not set");
        }
        if (vaultRole == null || vaultRole.isBlank()) {
            throw new DynamicCredentialsException("Vault dynamic credentials: WORKLOAD_IDENTITY_VAULT_ROLE is not set");
        }
        String vaultJwtPath = workspaceEnvVariables.getOrDefault("WORKLOAD_IDENTITY_VAULT_AUTH_PATH", "jwt");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Find if vault have namespace then add special header to request
        if (workspaceEnvVariables.containsKey("VAULT_NAMESPACE")) {
            headers.add("X-Vault-Namespace", workspaceEnvVariables.get("VAULT_NAMESPACE"));
        }

        String jsonPayload;
        try {
            jsonPayload = objectMapper.writeValueAsString(Map.of("role", vaultRole, "jwt", jwtToken));
        } catch (JsonProcessingException e) {
            throw new DynamicCredentialsException("Vault dynamic credentials: could not build the login request", e);
        }
        String url = String.format("%s/v1/auth/%s/login", vaultAddress, vaultJwtPath);

        String vaultToken = loginToVault(url, headers, jsonPayload);
        workspaceEnvVariables.put("VAULT_TOKEN", vaultToken);

        return workspaceEnvVariables;
    }

    // Everything here is bounded by vaultDeadlineSeconds in total. A connect or read timeout is
    // per socket operation, so on their own they do not stop a slow responder from holding the
    // caller (the scheduler holds the job execution lock while this runs). The deadline is a
    // Reactor timeout, so when it expires the subscription is cancelled and the channel closed,
    // there is no abandoned thread left blocked on the socket. Transient failures (I/O errors,
    // 5xx) are retried inside the deadline; a 4xx is Vault saying no and is not. Nothing from
    // the request or response (JWT, client token, body) is logged or put in the exception message.
    private String loginToVault(String url, HttpHeaders headers, String jsonPayload) {
        WebClient webClient = webClientBuilder
                .clone()
                .clientConnector(ReactorNettyWebClientFactory.connector(
                        Duration.ofSeconds(vaultConnectTimeoutSeconds), Duration.ofSeconds(vaultReadTimeoutSeconds)))
                .build();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(vaultDeadlineSeconds);
        DynamicCredentialsException lastFailure = null;
        for (int attempt = 1; attempt <= VAULT_MAX_ATTEMPTS; attempt++) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMillis <= 0) {
                break;
            }
            try {
                ResponseEntity<String> response = webClient.post()
                        .uri(url)
                        .headers(h -> h.addAll(headers))
                        .bodyValue(jsonPayload)
                        .retrieve()
                        .toEntity(String.class)
                        .timeout(Duration.ofMillis(remainingMillis))
                        .block();
                return extractVaultToken(response);
            } catch (DynamicCredentialsException failure) {
                throw failure;
            } catch (RuntimeException e) {
                Throwable cause = Exceptions.unwrap(e);
                if (cause instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new DynamicCredentialsException("Vault dynamic credentials: interrupted while waiting for Vault", cause);
                }
                if (cause instanceof TimeoutException) {
                    lastFailure = new DynamicCredentialsException(String.format(
                            "Vault dynamic credentials: no response from Vault within %d seconds", vaultDeadlineSeconds));
                    break;
                }
                if (cause instanceof WebClientResponseException http && !http.getStatusCode().is5xxServerError()) {
                    throw new DynamicCredentialsException(String.format(
                            "Vault dynamic credentials: Vault rejected the login with HTTP %d, check the role, audience and auth path",
                            http.getStatusCode().value()));
                }
                lastFailure = new DynamicCredentialsException(String.format(
                        "Vault dynamic credentials: Vault login failed (%s)", describe(cause)));
                log.warn("Vault login attempt {} of {} failed: {}", attempt, VAULT_MAX_ATTEMPTS, describe(cause));
            }
        }
        throw lastFailure != null ? lastFailure : new DynamicCredentialsException(String.format(
                "Vault dynamic credentials: no response from Vault within %d seconds", vaultDeadlineSeconds));
    }

    private String extractVaultToken(ResponseEntity<String> response) {
        if (response == null) {
            throw new DynamicCredentialsException("Vault dynamic credentials: Vault returned an empty response");
        }
        // Redirects are not followed, so a 3xx is Vault (or something in front of it) not
        // answering the login and must not be read as an empty or malformed body.
        HttpStatusCode status = response.getStatusCode();
        if (!status.is2xxSuccessful()) {
            throw new DynamicCredentialsException(String.format(
                    "Vault dynamic credentials: Vault answered the login with HTTP %d, check VAULT_ADDR and the auth path",
                    status.value()));
        }
        String vaultResponse = response.getBody();
        if (vaultResponse == null || vaultResponse.isBlank()) {
            throw new DynamicCredentialsException("Vault dynamic credentials: Vault returned an empty response");
        }
        try {
            JsonNode token = objectMapper.readTree(vaultResponse).path("auth").path("client_token");
            if (token.isTextual() && !token.asText().isBlank()) {
                return token.asText();
            }
        } catch (JsonProcessingException e) {
            throw new DynamicCredentialsException("Vault dynamic credentials: Vault returned a response that is not valid JSON");
        }
        throw new DynamicCredentialsException("Vault dynamic credentials: Vault response does not contain auth.client_token");
    }

    // Class name and HTTP status only, never getMessage(): a WebClientResponseException message
    // carries the response body.
    private static String describe(Throwable cause) {
        if (cause instanceof WebClientResponseException http) {
            return "HTTP " + http.getStatusCode().value();
        }
        return cause.getClass().getSimpleName();
    }

    private String generateJwt(Job job, String tokenAudience, Map<String, Object> extraClaims, String effectiveRunPhase,
            boolean includeRunPhaseInSubject) {
        String organizationName = job.getOrganization().getName();
        String workspaceName = job.getWorkspace().getName();
        var project = job.getWorkspace().getProject();
        String projectName = ((projectInSubjectEnabled || projectOnlySubjectEnabled) && project != null)
                ? project.getName()
                : null;
        requireSubjectSafeName("organization", organizationName);
        requireSubjectSafeName("project", projectName);
        requireSubjectSafeName("workspace", workspaceName);
        try {
            Instant now = Instant.now();
            var builder = new JWTClaimsSet.Builder()
                    .subject(buildSubject(organizationName, projectName, workspaceName, effectiveRunPhase,
                            includeRunPhaseInSubject, projectOnlySubjectEnabled))
                    .audience(tokenAudience)
                    .jwtID(UUID.randomUUID().toString())
                    .claim("terrakube_workspace_id", job.getWorkspace().getId().toString())
                    .claim("terrakube_organization_id", job.getOrganization().getId().toString())
                    .claim("terrakube_workspace_name", workspaceName)
                    .claim("terrakube_organization_name", organizationName)
                    .claim("terrakube_job_id", String.valueOf(job.getId()))
                    .issueTime(Date.from(now))
                    .issuer(String.format("https://%s", overrideHostname.isEmpty() ? hostname : overrideHostname))
                    .expirationTime(Date.from(now.plus(dynamicCredentialTtl, ChronoUnit.MINUTES)));
            // The workspace project is optional; expose its name as a claim so federated
            // trust policies (GCP/Azure/AWS/Vault) can scope by project when one is set.
            if (project != null) {
                builder.claim("terrakube_project_name", project.getName());
            }
            if (effectiveRunPhase != null) {
                builder.claim("terrakube_run_phase", effectiveRunPhase);
            }
            if (extraClaims != null) {
                extraClaims.forEach(builder::claim);
            }
            var jwt = new SignedJWT(new JWSHeader.Builder(DynamicCredentialSigner.ALGORITHM).keyID(kid).build(),
                    builder.build());
            jwt.sign(signingProvider.signer());
            return jwt.serialize();
        } catch (JOSEException e) {
            // Nimbus wraps unchecked signer failures; retain the provider's dispatch-retry classification.
            if (e.getCause() instanceof DynamicCredentialsException credentialFailure) {
                throw credentialFailure;
            }
            throw new DynamicCredentialsException("Could not sign the workload identity JWT", e);
        }
    }

    @Transactional
    public Map<String, AwsWebIdentity> generateTfcAwsCredentials(Job job, HashMap<String, String> env,
            Set<String> tags, String runPhase) {
        String phase = normalizeRunPhase(runPhase);
        Map<String, TfcAwsCredentials> configs = new LinkedHashMap<>();
        for (String tag : tags) {
            configs.put(tag, TfcAwsCredentials.resolve(env, tag, phase));
        }
        if (!tags.contains("") && DynamicCredentialFlags.isEnabled(env, "ENABLE_DYNAMIC_CREDENTIALS_AWS")) {
            var config = nativeAwsConfig(env, phase);
            if (config.roleArn() == null || config.roleArn().isBlank()) {
                throw new DynamicCredentialsException("Missing AWS role or token for the default provider");
            }
            TfcAwsCredentials.validateRole("", config.roleArn());
            configs.put("", config);
        }

        Map<String, AwsWebIdentity> identities = new LinkedHashMap<>();
        for (var entry : configs.entrySet()) {
            // The native default keeps its existing opt-in for a phase-qualified subject.
            boolean includePhase = tags.contains(entry.getKey()) || isRunPhaseSubjectEnabled(env);
            var config = entry.getValue();
            String token = generateAwsToken(job, env, config.audience(), phase, includePhase);
            identities.put(entry.getKey(), new AwsWebIdentity(config.roleArn(), token));
        }
        return identities;
    }

    @Transactional
    public HashMap<String, String> generateDynamicCredentialsAws(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        var config = nativeAwsConfig(workspaceEnvVariables, effectiveRunPhase);
        String token = generateAwsToken(job, workspaceEnvVariables, config.audience(), effectiveRunPhase,
                isRunPhaseSubjectEnabled(workspaceEnvVariables));
        workspaceEnvVariables.put("TERRAKUBE_AWS_CREDENTIALS_FILE", token);
        if (config.roleArn() != null) {
            workspaceEnvVariables.put("AWS_ROLE_ARN", config.roleArn());
        }
        // AWS_WEB_IDENTITY_TOKEN_FILE is set by the executor once it knows the absolute
        // path of the file it wrote (the workspace clone dir is only known there).

        return workspaceEnvVariables;
    }

    private static TfcAwsCredentials nativeAwsConfig(Map<String, String> env, String phase) {
        String role = forRunPhase(env, "WORKLOAD_IDENTITY_ROLE_AWS", phase);
        if (role == null) {
            role = env.get("AWS_ROLE_ARN");
        }
        String audience = env.get("WORKLOAD_IDENTITY_AUDIENCE_AWS");
        return new TfcAwsCredentials(role == null ? null : role.strip(), audience == null ? null : audience.strip());
    }

    private String generateAwsToken(Job job, Map<String, String> env, String audience, String phase, boolean includePhase) {
        Map<String, Object> claims = Boolean.parseBoolean(env.get("ENABLE_AWS_SESSION_TAGS"))
                ? Map.of("https://aws.amazon.com/tags", buildAwsSessionTags(job, includePhase ? phase : null)) : null;
        return generateJwt(job, audience, claims, phase, includePhase);
    }

    @Transactional
    public HashMap<String, String> generateDynamicCredentialsGcp(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        String jwtToken = generateJwt(job, workspaceEnvVariables.get("WORKLOAD_IDENTITY_AUDIENCE_GCP"), null,
                effectiveRunPhase, isRunPhaseSubjectEnabled(workspaceEnvVariables));

        String googleCredentialsFile = "{\n" +
                "    \"access_token\": \"%s\"\n" +
                "} ";

        googleCredentialsFile = String.format(googleCredentialsFile, jwtToken);

        String googleCredentialConfigFile = "{\n" +
                "    \"type\": \"external_account\",\n" +
                "    \"audience\": \"%s\",\n" +
                "    \"subject_token_type\": \"urn:ietf:params:oauth:token-type:jwt\",\n" +
                "    \"token_url\": \"https://sts.googleapis.com/v1/token\",\n" +
                "    \"service_account_impersonation_url\": \"https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/%s:generateAccessToken\",\n" +
                "    \"credential_source\": {\n" +
                "      \"file\": \"${WORKSPACE_DIRECTORY}/terrakube_dynamic_credentials.json\",\n" +
                "      \"format\": {\n" +
                "        \"type\": \"json\",\n" +
                "        \"subject_token_field_name\": \"access_token\"\n" +
                "      }\n" +
                "    }\n" +
                "  }";

        // The ${WORKSPACE_DIRECTORY} placeholder is substituted by the executor when
        // it writes the config to disk (only the executor knows the workspace clone path).
        String audience = workspaceEnvVariables.get("WORKLOAD_IDENTITY_AUDIENCE_GCP");
        String serviceAccountEmail = forRunPhase(workspaceEnvVariables, "WORKLOAD_IDENTITY_SERVICE_ACCOUNT_EMAIL",
                effectiveRunPhase);

        googleCredentialConfigFile = String.format(googleCredentialConfigFile, audience, serviceAccountEmail);

        workspaceEnvVariables.put("TERRAKUBE_GCP_CREDENTIALS_FILE", googleCredentialsFile);
        workspaceEnvVariables.put("TERRAKUBE_GCP_CREDENTIALS_CONFIG_FILE", googleCredentialConfigFile);
        // GOOGLE_APPLICATION_CREDENTIALS is set by the executor once it knows the absolute
        // path of the file it wrote (the workspace clone dir is only known there).

        return workspaceEnvVariables;
    }

    private Map<String, Object> buildAwsSessionTags(Job job, String runPhase) {
        Map<String, List<String>> principalTags = new LinkedHashMap<>();
        principalTags.put("terrakube:org",       List.of(requireTagValue("organization", job.getOrganization().getName())));
        principalTags.put("terrakube:workspace", List.of(requireTagValue("workspace", job.getWorkspace().getName())));
        var project = job.getWorkspace().getProject();
        if (project != null) {
            principalTags.put("terrakube:project", List.of(requireTagValue("project", project.getName())));
        }
        if (runPhase != null) {
            principalTags.put("terrakube:run_phase", List.of(runPhase));
        }
        return Map.of(
                "principal_tags",      principalTags,
                "transitive_tag_keys", new ArrayList<>(principalTags.keySet()));
    }

    /**
     * A session tag is what an IAM policy scopes by, so it must be the name itself: a name AWS would not accept as a
     * tag value is refused, never rewritten. Rewriting it would let two names share one tag, as "prod#eu" and
     * "prod,eu" would both become "prod_eu" and get each other's permissions (GHSA-46v9-49r4-cgrj). AWS also allows
     * ':' in a tag value, but a name containing ':' never gets credentials (see requireSubjectSafeName).
     */
    private static String requireTagValue(String kind, String name) {
        if (name == null || name.isBlank() || !SESSION_TAG_VALUE.matcher(name).matches()) {
            throw new DynamicCredentialsException(String.format(
                    "Dynamic credentials: the %s name '%s' cannot be an AWS session tag: it must be 1 to %d characters "
                            + "of letters, digits, spaces and _ . / = + @ -, and not only spaces. Rename the %s or turn "
                            + "off ENABLE_AWS_SESSION_TAGS.", kind, name, MAX_SESSION_TAG_VALUE_LENGTH, kind));
        }
        return name;
    }
}
