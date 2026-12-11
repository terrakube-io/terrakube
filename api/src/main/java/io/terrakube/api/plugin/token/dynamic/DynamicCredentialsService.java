package io.terrakube.api.plugin.token.dynamic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Exceptions;
import org.apache.commons.io.FileUtils;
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

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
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

    @Value("${io.terrakube.dynamic.credentials.public-key-path}")
    String publicKeyPath;

    @Value("${io.terrakube.dynamic.credentials.private-key-path}")
    String privateKeyPath;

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

    // Bounds all the Vault logins of a step together (the default configuration and the tagged ones).
    @Value("${io.terrakube.dynamic.credentials.vault.total-deadline-seconds:40}")
    int vaultTotalDeadlineSeconds = 40;

    private static final int VAULT_MAX_ATTEMPTS = 2;

    private static final String VAULT_LABEL = "Vault dynamic credentials";
    private static final String VAULT_FLAG = "ENABLE_DYNAMIC_CREDENTIALS_VAULT";
    // ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG> enables a tagged configuration. Upper case only, so that the lower-cased
    // TF_VAR_terrakube_vault_token_<tag> is unique per tag, and never PLAN or *_PLAN, which would read as the plan
    // variant of another setting (WORKLOAD_IDENTITY_VAULT_ROLE_<TAG>_PLAN).
    private static final String VAULT_TAG_FLAG_PREFIX = VAULT_FLAG + "_";
    private static final Pattern VAULT_TAG = Pattern.compile("[A-Z0-9][A-Z0-9_]{0,31}");
    // Bounds the number of logins that share the total deadline while the scheduler holds the job execution lock.
    static final int MAX_VAULT_TAGS = 10;
    private static final int MAX_DISPLAYED_TAG_LENGTH = 40;
    private static final Pattern NOT_TAG_CHARACTER = Pattern.compile("\\W");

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

    /**
     * True when the workspace enables the default Vault configuration ({@code ENABLE_DYNAMIC_CREDENTIALS_VAULT}) or a
     * tagged one ({@code ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>}).
     */
    public static boolean isVaultEnabled(Map<String, String> workspaceEnvVariables) {
        return workspaceEnvVariables.keySet().stream()
                .anyMatch(key -> VAULT_FLAG.equals(key) || key.startsWith(VAULT_TAG_FLAG_PREFIX));
    }

    /**
     * Logs in to Vault once per enabled configuration: the default one ({@code VAULT_TOKEN}) when
     * {@code ENABLE_DYNAMIC_CREDENTIALS_VAULT} is set, or when no tagged configuration is, and each tagged one
     * ({@code VAULT_TOKEN_<TAG>} and {@code TF_VAR_terrakube_vault_token_<tag>}). Every configuration is resolved and
     * checked, and its JWT generated, before the first login; the tokens are added only once every login succeeded.
     *
     * <p>Not transactional, unlike the other providers: the logins can take up to the Vault deadline each, and no
     * database connection may be held meanwhile. Nothing here reads the database: the JWT only reads the job's
     * organization, workspace and project, which are eager many-to-one associations of the job the scheduler loaded.
     */
    public HashMap<String, String> generateDynamicCredentialsVault(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        List<VaultLoginRequest> logins = new ArrayList<>();
        for (VaultConfiguration configuration : vaultConfigurations(workspaceEnvVariables)) {
            logins.add(prepareVaultLogin(job, workspaceEnvVariables, configuration, effectiveRunPhase));
        }
        // One deadline for all the logins: the scheduler holds the job execution lock until they are done.
        long totalDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(totalDeadlineSeconds());
        Map<String, String> tokens = new LinkedHashMap<>();
        for (VaultLoginRequest login : logins) {
            String vaultToken = postVaultLogin(login, totalDeadlineNanos);
            VaultConfiguration configuration = login.configuration();
            tokens.put(configuration.key("VAULT_TOKEN"), vaultToken);
            if (configuration.tag() != null) {
                tokens.put("TF_VAR_terrakube_vault_token_" + configuration.tag().toLowerCase(Locale.ROOT), vaultToken);
            }
        }
        workspaceEnvVariables.putAll(tokens);
        return workspaceEnvVariables;
    }

    private static List<VaultConfiguration> vaultConfigurations(Map<String, String> workspaceEnvVariables) {
        List<String> tags = workspaceEnvVariables.keySet().stream()
                .filter(key -> key.startsWith(VAULT_TAG_FLAG_PREFIX))
                .map(key -> key.substring(VAULT_TAG_FLAG_PREFIX.length()))
                .sorted()
                .toList();
        if (tags.size() > MAX_VAULT_TAGS) {
            throw new DynamicCredentialsException(String.format(
                    "%s: %d tagged configurations are enabled, at most %d are allowed",
                    VAULT_LABEL, tags.size(), MAX_VAULT_TAGS));
        }
        List<VaultConfiguration> configurations = new ArrayList<>();
        if (workspaceEnvVariables.containsKey(VAULT_FLAG) || tags.isEmpty()) {
            configurations.add(new VaultConfiguration(null));
        }
        for (String tag : tags) {
            if (!VAULT_TAG.matcher(tag).matches() || "PLAN".equals(tag) || tag.endsWith("_PLAN")) {
                String shown = displayTag(tag);
                throw new DynamicCredentialsException(String.format(
                        "%s: the tag '%s' of %s%s is not valid: it must be 1 to 32 upper-case letters, digits and _, "
                                + "start with a letter or digit, and not be PLAN or end in _PLAN",
                        VAULT_LABEL, shown, VAULT_TAG_FLAG_PREFIX, shown));
            }
            configurations.add(new VaultConfiguration(tag));
        }
        return configurations;
    }

    // Never shorter than one login's deadline, so an operator who raised that one keeps it for a single configuration.
    private int totalDeadlineSeconds() {
        return Math.max(vaultTotalDeadlineSeconds, vaultDeadlineSeconds);
    }

    // An invalid tag is any variable name suffix, so what the job output and logs show of it is bounded and plain.
    private static String displayTag(String tag) {
        String shown = tag.length() > MAX_DISPLAYED_TAG_LENGTH ? tag.substring(0, MAX_DISPLAYED_TAG_LENGTH) : tag;
        shown = NOT_TAG_CHARACTER.matcher(shown).replaceAll("?");
        return tag.length() > MAX_DISPLAYED_TAG_LENGTH ? shown + "..." : shown;
    }

    // The login request of a configuration: the default one reads VAULT_ADDR, WORKLOAD_IDENTITY_VAULT_ROLE and so on,
    // a tagged one the same names suffixed with _<TAG>, with no fallback to the default ones. A tagged configuration
    // also needs its own audience; the default one keeps sending the JWT without one when it is not set.
    private VaultLoginRequest prepareVaultLogin(Job job, Map<String, String> workspaceEnvVariables,
            VaultConfiguration configuration, String effectiveRunPhase) {
        String label = configuration.label();
        String audienceKey = configuration.key("WORKLOAD_IDENTITY_VAULT_AUDIENCE");
        String jwtToken = generateJwt(job, workspaceEnvVariables.get(audienceKey), null, effectiveRunPhase,
                isRunPhaseSubjectEnabled(workspaceEnvVariables));
        if (jwtToken.isEmpty()) {
            throw new DynamicCredentialsException(label + ": could not generate the workload identity JWT, check the dynamic credentials key configuration");
        }

        String addressKey = configuration.key("VAULT_ADDR");
        String roleKey = configuration.key("WORKLOAD_IDENTITY_VAULT_ROLE");
        String vaultAddress = workspaceEnvVariables.get(addressKey);
        String vaultRole = forRunPhase(workspaceEnvVariables, roleKey, effectiveRunPhase);
        requireSetting(label, addressKey, vaultAddress);
        requireSetting(label, roleKey, vaultRole);
        if (configuration.tag() != null) {
            requireSetting(label, audienceKey, workspaceEnvVariables.get(audienceKey));
        }
        String vaultJwtPath = workspaceEnvVariables.getOrDefault(configuration.key("WORKLOAD_IDENTITY_VAULT_AUTH_PATH"), "jwt");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Find if vault have namespace then add special header to request
        String namespaceKey = configuration.key("VAULT_NAMESPACE");
        if (workspaceEnvVariables.containsKey(namespaceKey)) {
            headers.add("X-Vault-Namespace", workspaceEnvVariables.get(namespaceKey));
        }

        String jsonPayload;
        try {
            jsonPayload = objectMapper.writeValueAsString(Map.of("role", vaultRole, "jwt", jwtToken));
        } catch (JsonProcessingException e) {
            throw new DynamicCredentialsException(label + ": could not build the login request", e);
        }
        String url = String.format("%s/v1/auth/%s/login", vaultAddress, vaultJwtPath);
        return new VaultLoginRequest(configuration, addressKey, url, headers, jsonPayload);
    }

    private static void requireSetting(String label, String key, String value) {
        if (value == null || value.isBlank()) {
            throw new DynamicCredentialsException(label + ": " + key + " is not set");
        }
    }

    // The payload carries the JWT: never log it or put it in a message.
    private record VaultLoginRequest(VaultConfiguration configuration, String addressKey, String url,
            HttpHeaders headers, String jsonPayload) {
    }

    // A tag of null is the default configuration.
    private record VaultConfiguration(String tag) {
        String label() {
            return tag == null ? VAULT_LABEL : VAULT_LABEL + " [" + tag + "]";
        }

        String key(String name) {
            return tag == null ? name : name + "_" + tag;
        }
    }

    // Everything here is bounded by the smaller of vaultDeadlineSeconds and what is left of the
    // total deadline of all the logins. A connect or read timeout is per socket operation, so on their own they do not stop a slow responder from holding the
    // caller (the scheduler holds the job execution lock while this runs). The deadline is a
    // Reactor timeout, so when it expires the subscription is cancelled and the channel closed,
    // there is no abandoned thread left blocked on the socket. Transient failures (I/O errors,
    // 5xx) are retried inside the deadline; a 4xx is Vault saying no and is not. Nothing from
    // the request or response (JWT, client token, body) is logged or put in the exception message.
    private String postVaultLogin(VaultLoginRequest login, long totalDeadlineNanos) {
        String label = login.configuration().label();
        WebClient webClient = webClientBuilder
                .clone()
                .clientConnector(ReactorNettyWebClientFactory.connector(
                        Duration.ofSeconds(vaultConnectTimeoutSeconds), Duration.ofSeconds(vaultReadTimeoutSeconds)))
                .build();
        long loginDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(vaultDeadlineSeconds);
        boolean boundedByTotal = totalDeadlineNanos - loginDeadlineNanos < 0;
        long deadlineNanos = boundedByTotal ? totalDeadlineNanos : loginDeadlineNanos;
        DynamicCredentialsException lastFailure = null;
        for (int attempt = 1; attempt <= VAULT_MAX_ATTEMPTS; attempt++) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMillis <= 0) {
                break;
            }
            try {
                ResponseEntity<String> response = webClient.post()
                        .uri(login.url())
                        .headers(h -> h.addAll(login.headers()))
                        .bodyValue(login.jsonPayload())
                        .retrieve()
                        .toEntity(String.class)
                        .timeout(Duration.ofMillis(remainingMillis))
                        .block();
                return extractVaultToken(response, label, login.addressKey());
            } catch (DynamicCredentialsException failure) {
                throw failure;
            } catch (RuntimeException e) {
                lastFailure = vaultAttemptFailure(e, label, boundedByTotal, attempt);
            }
        }
        throw lastFailure != null ? lastFailure : vaultTimeout(label, boundedByTotal);
    }

    // Throws immediately on non-retryable failures (interrupt, deadline timeout, 4xx);
    // logs and returns the failure to record on retryable ones (I/O errors, 5xx).
    private DynamicCredentialsException vaultAttemptFailure(RuntimeException e, String label,
            boolean boundedByTotal, int attempt) {
        Throwable cause = Exceptions.unwrap(e);
        if (cause instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            throw new DynamicCredentialsException(label + ": interrupted while waiting for Vault", cause);
        }
        if (cause instanceof TimeoutException) {
            throw vaultTimeout(label, boundedByTotal);
        }
        if (cause instanceof WebClientResponseException http && !http.getStatusCode().is5xxServerError()) {
            throw new DynamicCredentialsException(String.format(
                    "%s: Vault rejected the login with HTTP %d, check the role, audience and auth path",
                    label, http.getStatusCode().value()));
        }
        String failure = describe(cause);
        log.warn("{}: Vault login attempt {} of {} failed: {}", label, attempt, VAULT_MAX_ATTEMPTS, failure);
        return new DynamicCredentialsException(String.format("%s: Vault login failed (%s)", label, failure));
    }

    private DynamicCredentialsException vaultTimeout(String label, boolean boundedByTotal) {
        if (boundedByTotal) {
            return new DynamicCredentialsException(String.format(
                    "%s: the Vault logins did not finish within %d seconds", VAULT_LABEL, totalDeadlineSeconds()));
        }
        return new DynamicCredentialsException(String.format(
                "%s: no response from Vault within %d seconds", label, vaultDeadlineSeconds));
    }

    private String extractVaultToken(ResponseEntity<String> response, String label, String addressKey) {
        if (response == null) {
            throw new DynamicCredentialsException(label + ": Vault returned an empty response");
        }
        // Redirects are not followed, so a 3xx is Vault (or something in front of it) not
        // answering the login and must not be read as an empty or malformed body.
        HttpStatusCode status = response.getStatusCode();
        if (!status.is2xxSuccessful()) {
            throw new DynamicCredentialsException(String.format(
                    "%s: Vault answered the login with HTTP %d, check %s and the auth path",
                    label, status.value(), addressKey));
        }
        String vaultResponse = response.getBody();
        if (vaultResponse == null || vaultResponse.isBlank()) {
            throw new DynamicCredentialsException(label + ": Vault returned an empty response");
        }
        try {
            JsonNode token = objectMapper.readTree(vaultResponse).path("auth").path("client_token");
            if (token.isTextual() && !token.asText().isBlank()) {
                return token.asText();
            }
        } catch (JsonProcessingException _) {
            throw new DynamicCredentialsException(label + ": Vault returned a response that is not valid JSON");
        }
        throw new DynamicCredentialsException(label + ": Vault response does not contain auth.client_token");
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
        if (privateKeyPath == null || privateKeyPath.isEmpty()) {
            log.error("DynamicCredentialPrivateKeyPath not set, to generate Dynamic Credentials the value is need it");
            return "";
        }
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
            var builder = Jwts.builder()
                    .subject(buildSubject(organizationName, projectName, workspaceName, effectiveRunPhase,
                            includeRunPhaseInSubject, projectOnlySubjectEnabled))
                    .setAudience(tokenAudience)
                    .id(UUID.randomUUID().toString())
                    .header().add("kid", kid).and()
                    .claim("terrakube_workspace_id", job.getWorkspace().getId().toString())
                    .claim("terrakube_organization_id", job.getOrganization().getId().toString())
                    .claim("terrakube_workspace_name", workspaceName)
                    .claim("terrakube_organization_name", organizationName)
                    .claim("terrakube_job_id", String.valueOf(job.getId()))
                    .issuedAt(Date.from(now))
                    .issuer(String.format("https://%s", overrideHostname.isEmpty() ? hostname : overrideHostname))
                    .expiration(Date.from(now.plus(dynamicCredentialTtl, ChronoUnit.MINUTES)));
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
            return builder
                    .signWith(getPrivateKey(), Jwts.SIG.RS512)
                    .compact();
        } catch (Exception e) {
            log.error(e.getMessage());
            return "";
        }
    }

    @Transactional
    public HashMap<String, String> generateDynamicCredentialsAws(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        boolean includeRunPhaseInSubject = isRunPhaseSubjectEnabled(workspaceEnvVariables);
        Map<String, Object> extraClaims = null;
        if (Boolean.parseBoolean(workspaceEnvVariables.get("ENABLE_AWS_SESSION_TAGS"))) {
            extraClaims = Map.of("https://aws.amazon.com/tags",
                    buildAwsSessionTags(job, includeRunPhaseInSubject ? effectiveRunPhase : null));
        }

        String awsWebIdentityToken = generateJwt(job, workspaceEnvVariables.get("WORKLOAD_IDENTITY_AUDIENCE_AWS"),
                extraClaims, effectiveRunPhase, includeRunPhaseInSubject);

        workspaceEnvVariables.put("TERRAKUBE_AWS_CREDENTIALS_FILE", awsWebIdentityToken);
        String awsRoleArn = forRunPhase(workspaceEnvVariables, "WORKLOAD_IDENTITY_ROLE_AWS", effectiveRunPhase);
        if (awsRoleArn != null) {
            workspaceEnvVariables.put("AWS_ROLE_ARN", awsRoleArn);
        }
        // AWS_WEB_IDENTITY_TOKEN_FILE is set by the executor once it knows the absolute
        // path of the file it wrote (the workspace clone dir is only known there).

        return workspaceEnvVariables;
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

    private PrivateKey getPrivateKey() throws Exception {
        String rsaPrivateKey = FileUtils.readFileToString(new File(privateKeyPath), StandardCharsets.UTF_8);

        rsaPrivateKey = rsaPrivateKey.replace("-----BEGIN PRIVATE KEY-----", "");
        rsaPrivateKey = rsaPrivateKey.replace("-----END PRIVATE KEY-----", "");

        String privateKeyPEMFinal = "";
        String line;
        BufferedReader bufReader = new BufferedReader(new StringReader(rsaPrivateKey));
        while ((line = bufReader.readLine()) != null) {
            privateKeyPEMFinal += line;
        }
        PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKeyPEMFinal));
        KeyFactory kf = KeyFactory.getInstance("RSA");

        return kf.generatePrivate(keySpec);
    }

    public String getPublicKey() {
        String publicKeyPEM = "";
        try {
            publicKeyPEM = FileUtils.readFileToString(new File(publicKeyPath), StandardCharsets.UTF_8);

            publicKeyPEM = publicKeyPEM.replace("-----BEGIN PUBLIC KEY-----", "");
            publicKeyPEM = publicKeyPEM.replace("-----END PUBLIC KEY-----", "");

            String publicKeyPEMFinal = "";
            String line;
            BufferedReader bufReader = new BufferedReader(new StringReader(publicKeyPEM));
            while ((line = bufReader.readLine()) != null) {
                publicKeyPEMFinal += line;
            }

            log.info("Dynamic Credentials Public Key: {}", publicKeyPEMFinal);
            return publicKeyPEMFinal;
        } catch (Exception ex) {
            publicKeyPEM = "";
            log.error(ex.getMessage());
        }

        return publicKeyPEM;
    }
}
