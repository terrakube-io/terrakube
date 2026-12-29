package io.terrakube.api.plugin.token.dynamic;

import io.terrakube.common.credentials.DynamicCredentialFlags;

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

import java.net.URI;
import java.net.URISyntaxException;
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

    final DynamicCredentialsProperties properties;

    @Autowired
    DynamicCredentialSigner signingProvider;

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
    private static final String DEFAULT_VAULT_AUTH_PATH = "jwt";
    private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$");
    private static final Pattern EDGE_SLASHES = Pattern.compile("(^/+)|(/+$)");

    private static final String WORKLOAD_AUDIENCE = "TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE";
    private static final String WORKLOAD_TOKEN = "TERRAKUBE_WORKLOAD_IDENTITY_TOKEN";
    private static final Pattern WORKLOAD_SUFFIX = Pattern.compile("_[A-Za-z0-9_]+");

    // The characters AWS allows in a session tag value, minus ':', and AWS's 256-character limit.
    private static final int MAX_SESSION_TAG_VALUE_LENGTH = 256;
    private static final Pattern SESSION_TAG_VALUE =
            Pattern.compile("[A-Za-z0-9 _./=+@-]{1," + MAX_SESSION_TAG_VALUE_LENGTH + "}");

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    WebClient.Builder webClientBuilder;

    public DynamicCredentialsService(DynamicCredentialsProperties properties) {
        this.properties = properties;
    }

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
        if (!properties.getRunPhase().isEnabled() || flowType == null) {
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
        if (!properties.getRunPhase().isEnabled() || flow == null || flow.getType() == null) {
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
        return properties.getRunPhase().isEnabled() ? runPhase : null;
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

    public static boolean isWorkloadIdentityAudience(Map.Entry<String, String> entry) {
        String key = entry.getKey();
        if (!WORKLOAD_AUDIENCE.equals(key) && !key.startsWith(WORKLOAD_AUDIENCE + "_")) {
            return false;
        }
        // Even a disabled plan override must fail validation before the base audience can be used.
        String value = entry.getValue();
        return key.endsWith("_PLAN") || (value != null && !value.isBlank() && !"false".equalsIgnoreCase(value.trim()));
    }

    @Transactional
    public Map<String, String> generateWorkloadIdentityTokens(Job job, Map<String, String> environment, String runPhase) {
        String phase = normalizeRunPhase(runPhase);
        boolean includePhase = isRunPhaseSubjectEnabled(environment);
        Map<String, String> tokens = new HashMap<>();
        for (var entry : environment.entrySet()) {
            if (!isWorkloadIdentityAudience(entry)) {
                continue;
            }
            String suffix = entry.getKey().substring(WORKLOAD_AUDIENCE.length());
            if (suffix.endsWith("_PLAN")) {
                throw new DynamicCredentialsException("Workload identity audience names ending in _PLAN are reserved. "
                        + "Per-phase audience overrides are not supported.");
            }
            if (!suffix.isEmpty() && ("_TYPE".equals(suffix) || !WORKLOAD_SUFFIX.matcher(suffix).matches())) {
                throw new DynamicCredentialsException("Invalid workload identity tag. Use letters, digits or "
                        + "underscores after " + WORKLOAD_AUDIENCE + "_. TYPE is reserved.");
            }
            tokens.put(WORKLOAD_TOKEN + suffix, entry.getValue());
        }
        tokens.replaceAll((key, audience) -> generateJwt(job, audience, null, phase, includePhase));
        return tokens;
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
     * tagged one ({@code ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>}). Each flag enables as {@link DynamicCredentialFlags}
     * says: set to anything but {@code false}.
     */
    public static boolean isVaultEnabled(Map<String, String> workspaceEnvVariables) {
        return workspaceEnvVariables.keySet().stream()
                .filter(key -> VAULT_FLAG.equals(key) || key.startsWith(VAULT_TAG_FLAG_PREFIX))
                .anyMatch(key -> DynamicCredentialFlags.isEnabled(workspaceEnvVariables, key));
    }

    /**
     * Logs in to Vault once per enabled configuration: the default one ({@code VAULT_TOKEN}) when
     * {@code ENABLE_DYNAMIC_CREDENTIALS_VAULT} is set, or when neither it nor any tagged configuration is, and each
     * tagged one ({@code VAULT_TOKEN_<TAG>} and {@code TF_VAR_terrakube_vault_token_<tag>}). Every configuration is
     * resolved and checked before the first JWT is signed, and every JWT is signed before the first login; the tokens
     * are added only once every login succeeded.
     *
     * <p>Not transactional, unlike the other providers: the logins can take up to the Vault deadline each, and no
     * database connection may be held meanwhile. Nothing here reads the database: the JWT only reads the job's
     * organization, workspace and project, which are eager many-to-one associations of the job the scheduler loaded.
     */
    public HashMap<String, String> generateDynamicCredentialsVault(Job job, HashMap<String, String> workspaceEnvVariables,
            String runPhase) {
        String effectiveRunPhase = normalizeRunPhase(runPhase);
        // Checked first, so a misconfigured workspace fails without a signing call (a remote KMS one when KMS signs).
        List<VaultLoginTarget> targets = new ArrayList<>();
        for (VaultConfiguration configuration : vaultConfigurations(workspaceEnvVariables)) {
            targets.add(resolveVaultLogin(workspaceEnvVariables, configuration, effectiveRunPhase));
        }
        boolean includeRunPhaseInSubject = isRunPhaseSubjectEnabled(workspaceEnvVariables);
        List<VaultLoginRequest> logins = new ArrayList<>();
        for (VaultLoginTarget target : targets) {
            logins.add(signVaultLogin(job, target, effectiveRunPhase, includeRunPhaseInSubject));
        }
        DynamicCredentialsProperties.Vault vault = properties.getVault();
        WebClient webClient = webClientBuilder
                .clone()
                .clientConnector(ReactorNettyWebClientFactory.connector(
                        Duration.ofSeconds(vault.getConnectTimeoutSeconds()),
                        Duration.ofSeconds(vault.getReadTimeoutSeconds())))
                .build();
        // One deadline for all the logins: the scheduler holds the job execution lock until they are done.
        long totalDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(totalDeadlineSeconds());
        Map<String, String> tokens = new LinkedHashMap<>();
        for (VaultLoginRequest login : logins) {
            String vaultToken = postVaultLogin(webClient, login, totalDeadlineNanos);
            VaultConfiguration configuration = login.target().configuration();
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
                .filter(key -> DynamicCredentialFlags.isEnabled(workspaceEnvVariables, key))
                .map(key -> key.substring(VAULT_TAG_FLAG_PREFIX.length()))
                .sorted()
                .toList();
        if (tags.size() > MAX_VAULT_TAGS) {
            throw new DynamicCredentialsException(String.format(
                    "%s: %d tagged configurations are enabled, at most %d are allowed",
                    VAULT_LABEL, tags.size(), MAX_VAULT_TAGS));
        }
        List<VaultConfiguration> configurations = new ArrayList<>();
        // Without any flag (a direct call) the default configuration is the one meant; an explicit false never is.
        if (DynamicCredentialFlags.isEnabled(workspaceEnvVariables, VAULT_FLAG)
                || (!workspaceEnvVariables.containsKey(VAULT_FLAG) && tags.isEmpty())) {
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
        DynamicCredentialsProperties.Vault vault = properties.getVault();
        return Math.max(vault.getTotalDeadlineSeconds(), vault.getDeadlineSeconds());
    }

    // An invalid tag is any variable name suffix, so what the job output and logs show of it is bounded and plain.
    private static String displayTag(String tag) {
        String shown = tag.length() > MAX_DISPLAYED_TAG_LENGTH ? tag.substring(0, MAX_DISPLAYED_TAG_LENGTH) : tag;
        shown = NOT_TAG_CHARACTER.matcher(shown).replaceAll("?");
        return tag.length() > MAX_DISPLAYED_TAG_LENGTH ? shown + "..." : shown;
    }

    // The settings of a configuration: the default one reads VAULT_ADDR, WORKLOAD_IDENTITY_VAULT_ROLE and so on,
    // a tagged one the same names suffixed with _<TAG>, with no fallback to the default ones. A tagged configuration
    // also needs its own audience; the default one keeps sending the JWT without one when it is not set. Only reads
    // and checks the settings: nothing is signed or sent here.
    private static VaultLoginTarget resolveVaultLogin(Map<String, String> workspaceEnvVariables,
            VaultConfiguration configuration, String effectiveRunPhase) {
        String label = configuration.label();
        String addressKey = configuration.key("VAULT_ADDR");
        String roleKey = configuration.key("WORKLOAD_IDENTITY_VAULT_ROLE");
        String audienceKey = configuration.key("WORKLOAD_IDENTITY_VAULT_AUDIENCE");
        String vaultAddress = workspaceEnvVariables.get(addressKey);
        String vaultRole = forRunPhase(workspaceEnvVariables, roleKey, effectiveRunPhase);
        String audience = workspaceEnvVariables.get(audienceKey);
        requireSetting(label, addressKey, vaultAddress);
        requireSetting(label, roleKey, vaultRole);
        if (configuration.tag() != null) {
            requireSetting(label, audienceKey, audience);
        }
        String authPathKey = configuration.key("WORKLOAD_IDENTITY_VAULT_AUTH_PATH");
        URI loginUri = vaultLoginUri(label, addressKey, vaultAddress, authPathKey, workspaceEnvVariables.get(authPathKey));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String namespace = workspaceEnvVariables.get(configuration.key("VAULT_NAMESPACE"));
        if (namespace != null && !namespace.isBlank()) {
            headers.add("X-Vault-Namespace", namespace.strip());
        }
        return new VaultLoginTarget(configuration, addressKey, loginUri, headers, vaultRole, audience);
    }

    // <address>/v1/auth/<path>/login, built and checked here so that a malformed address fails before any login
    // instead of on its own login, and is never retried. The address and path are never put in the message: an
    // address can carry credentials (https://user:password@host).
    private static URI vaultLoginUri(String label, String addressKey, String vaultAddress, String authPathKey,
            String authPath) {
        String address = TRAILING_SLASHES.matcher(vaultAddress.strip()).replaceAll("");
        String path = authPath == null ? "" : EDGE_SLASHES.matcher(authPath.strip()).replaceAll("");
        if (path.isEmpty()) {
            path = DEFAULT_VAULT_AUTH_PATH;
        }
        try {
            URI base = new URI(address);
            if (!isHttpScheme(base.getScheme()) || base.getRawAuthority() == null
                    || base.getRawQuery() != null || base.getRawFragment() != null) {
                throw new DynamicCredentialsException(String.format(
                        "%s: %s must be an http or https URL with a host and no query", label, addressKey));
            }
            URI login = new URI(address + "/v1/auth/" + path + "/login");
            if (login.getRawQuery() != null || login.getRawFragment() != null) {
                throw new DynamicCredentialsException(String.format(
                        "%s: %s is not a valid Vault auth path", label, authPathKey));
            }
            return login;
        } catch (URISyntaxException _) {
            throw new DynamicCredentialsException(String.format(
                    "%s: %s and %s do not form a valid URL (percent-encode special characters)", label, addressKey,
                    authPathKey));
        }
    }

    private static boolean isHttpScheme(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private VaultLoginRequest signVaultLogin(Job job, VaultLoginTarget target, String effectiveRunPhase,
            boolean includeRunPhaseInSubject) {
        String label = target.configuration().label();
        String jwtToken;
        try {
            jwtToken = generateJwt(job, target.audience(), null, effectiveRunPhase, includeRunPhaseInSubject);
        } catch (DynamicCredentialsException e) {
            // Name the configuration, and keep whether a retry can help (a KMS hiccup) or not.
            throw new DynamicCredentialsException(label + ": " + e.getMessage(), e, e.isRetryable());
        }
        try {
            return new VaultLoginRequest(target,
                    objectMapper.writeValueAsString(Map.of("role", target.role(), "jwt", jwtToken)));
        } catch (JsonProcessingException e) {
            throw new DynamicCredentialsException(label + ": could not build the login request", e);
        }
    }

    private static void requireSetting(String label, String key, String value) {
        if (value == null || value.isBlank()) {
            throw new DynamicCredentialsException(label + ": " + key + " is not set");
        }
    }

    // What a configuration logs in with, checked, before any JWT is signed.
    private record VaultLoginTarget(VaultConfiguration configuration, String addressKey, URI uri,
            HttpHeaders headers, String role, String audience) {
    }

    // The payload carries the JWT: never log it or put it in a message.
    private record VaultLoginRequest(VaultLoginTarget target, String jsonPayload) {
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

    // Everything here is bounded by the smaller of the per-login Vault deadline and what is left of the
    // total deadline of all the logins. A connect or read timeout is per socket operation, so on their own they do not stop a slow responder from holding the
    // caller (the scheduler holds the job execution lock while this runs). The deadline is a
    // Reactor timeout, so when it expires the subscription is cancelled and the channel closed,
    // there is no abandoned thread left blocked on the socket. Transient failures (I/O errors,
    // 5xx) are retried inside the deadline; a 4xx is Vault saying no and is not. Nothing from
    // the request or response (JWT, client token, body) is logged or put in the exception message.
    private String postVaultLogin(WebClient webClient, VaultLoginRequest login, long totalDeadlineNanos) {
        VaultLoginTarget target = login.target();
        String label = target.configuration().label();
        long loginDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.getVault().getDeadlineSeconds());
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
                        .uri(target.uri())
                        .headers(h -> h.addAll(target.headers()))
                        .bodyValue(login.jsonPayload())
                        .retrieve()
                        .toEntity(String.class)
                        .timeout(Duration.ofMillis(remainingMillis))
                        .block();
                return extractVaultToken(response, label, target.addressKey());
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
                    "%s: the Vault logins did not finish within %d seconds", label, totalDeadlineSeconds()));
        }
        return new DynamicCredentialsException(String.format(
                "%s: no response from Vault within %d seconds", label, properties.getVault().getDeadlineSeconds()));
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
        String organizationName = job.getOrganization().getName();
        String workspaceName = job.getWorkspace().getName();
        var project = job.getWorkspace().getProject();
        boolean projectInSubjectEnabled = properties.getProjectInSubject().isEnabled();
        boolean projectOnlySubjectEnabled = properties.getProjectOnlySubject().isEnabled();
        String overrideHostname = properties.getHostname() != null ? properties.getHostname() : "";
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
                    .expirationTime(Date.from(now.plus(properties.getTtl(), ChronoUnit.MINUTES)));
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
            var jwt = new SignedJWT(new JWSHeader.Builder(signingProvider.algorithm()).keyID(properties.getKid()).build(),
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
