package io.terrakube.executor.service.workspace.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.configuration.ModuleMirrorProperties;
import io.terrakube.executor.configuration.ProviderMirrorProperties;

import io.terrakube.executor.configuration.security.InternalSecretLoader;

import javax.crypto.SecretKey;
import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

@Slf4j
@Service
public class WorkspaceSecurityImpl implements WorkspaceSecurity {

    private static final String ISSUER = "TerrakubeInternal";
    private static final String SUBJECT = "TerrakubeInternal (EXECUTOR)";
    private static final String EMAIL = "no-reply@terrakube.io";
    private static final String NAME = "TerrakubeInternal Client";
    private static final String CREDENTIALS_FILE_NAME = "/.terraformrc";
    private static final String CREDENTIALS_CONTENT = "credentials \"%s\" {\n" +
            "token = \"%s\"" +
            "}";

    RestClientProperties clientProperties;
    String registryDomain;

    String apiUrl;

    String internalSecret;

    private final boolean providerMirrorEnabled;
    private final boolean providerMirrorOnly;
    private final String providerMirrorRegistryUrl;
    private final boolean moduleMirrorEnabled;
    private final List<String> moduleMirrorHosts;
    private static final Pattern REGISTRY_HOST = Pattern.compile("[a-z0-9][a-z0-9.-]{0,252}");

    @Autowired
    public WorkspaceSecurityImpl(
            RestClientProperties restClientProperties,
            @Value("${io.terrakube.registry.domain}") String registryDomain,
            @Value("${io.terrakube.api.url}") String apiUrl,
            @Value("${io.terrakube.public-url:}") String publicUrl,
            InternalSecretLoader secretLoader,
            ProviderMirrorProperties providerMirror,
            ModuleMirrorProperties moduleMirror) {
        this.clientProperties = restClientProperties;
        this.registryDomain = resolveRegistryDomain(registryDomain, publicUrl);
        this.apiUrl = apiUrl;
        this.internalSecret = secretLoader.getInternalSecret();
        this.providerMirrorEnabled = providerMirror.isEnabled();
        this.providerMirrorOnly = providerMirror.isOnly();
        this.providerMirrorRegistryUrl = resolveMirrorRegistryUrl(providerMirror.getRegistryUrl(), registryDomain, publicUrl);
        this.moduleMirrorEnabled = moduleMirror.isEnabled();
        this.moduleMirrorHosts = moduleMirror.getHosts().stream().map(String::trim).filter(host -> !host.isEmpty()).toList();
        if (moduleMirrorEnabled && !providerMirrorEnabled) {
            log.warn("The module mirror is enabled without the provider mirror: providers of {} cannot be installed "
                    + "while their host block is written", moduleMirrorHosts);
        }
    }

    public WorkspaceSecurityImpl(
            RestClientProperties restClientProperties,
            String registryDomain,
            String apiUrl,
            String publicUrl,
            InternalSecretLoader secretLoader,
            ProviderMirrorProperties providerMirror) {
        this(restClientProperties, registryDomain, apiUrl, publicUrl, secretLoader, providerMirror, new ModuleMirrorProperties());
    }

    public WorkspaceSecurityImpl(
            RestClientProperties restClientProperties,
            String registryDomain,
            String apiUrl,
            String publicUrl,
            InternalSecretLoader secretLoader) {
        this(restClientProperties, registryDomain, apiUrl, publicUrl, secretLoader, new ProviderMirrorProperties());
    }

    public WorkspaceSecurityImpl(RestClientProperties restClientProperties, String registryDomain, String apiUrl,
                                 InternalSecretLoader secretLoader) {
        this(restClientProperties, registryDomain, apiUrl, "", secretLoader);
    }

    public WorkspaceSecurityImpl(RestClientProperties restClientProperties, String registryDomain, String apiUrl, String internalSecret) {
        this(restClientProperties, registryDomain, apiUrl, "", new InternalSecretLoader(internalSecret, null));
    }

    /**
     * The registry base URL the provider mirror hangs off: the explicit setting, else https://TerrakubeRegistryDomain,
     * else the single-domain public URL's /api/private-registry. Empty when none can be worked out.
     */
    static String resolveMirrorRegistryUrl(String explicit, String registryDomain, String publicUrl) {
        String url = "";
        if (explicit != null && !explicit.isBlank()) {
            url = explicit.trim();
        } else if (registryDomain != null && !registryDomain.isBlank()) {
            url = "https://" + registryDomain.trim();
        } else if (publicUrl != null && !publicUrl.isBlank()) {
            url = publicUrl.trim() + "/api/private-registry";
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    /** The CLI configuration block for the mirror, or an empty string when it is off or cannot be built. */
    String providerInstallationBlock(String organizationName) {
        if (!providerMirrorEnabled) {
            return "";
        }
        if (organizationName == null || organizationName.isBlank() || providerMirrorRegistryUrl.isEmpty()) {
            log.warn("Provider mirror is enabled but the organization name or the registry URL is unknown: providers are installed from their origin");
            return "";
        }
        // The name is free text, so encode it: nothing in it can then close the HCL string or start an interpolation.
        String encoded = URLEncoder.encode(organizationName, StandardCharsets.UTF_8).replace("+", "%20");
        // With the module mirror, the redirected hosts' discovery is replaced, so their providers must come from the
        // mirror, and only from it. Other hosts must not reach the mirror at all: once the direct method lists a
        // version, the CLI installs it from the first method, and a mirror without it fails the install.
        List<String> mirroredHosts = moduleMirrorEnabled && !providerMirrorOnly
                ? validModuleMirrorHosts().stream().map(host -> "\"" + host + "/*/*\"").toList()
                : List.of();
        StringBuilder block = new StringBuilder("provider_installation {\n")
                .append("  network_mirror {\n")
                .append("    url = \"").append(providerMirrorRegistryUrl)
                .append("/terraform/providers/mirror/v1/").append(encoded).append("/\"\n");
        if (!mirroredHosts.isEmpty()) {
            block.append("    include = [").append(String.join(", ", mirroredHosts)).append("]\n");
        }
        block.append("  }\n");
        if (!providerMirrorOnly) {
            if (mirroredHosts.isEmpty()) {
                block.append("  direct {\n  }\n");
            } else {
                block.append("  direct {\n    exclude = [").append(String.join(", ", mirroredHosts)).append("]\n  }\n");
            }
        }
        return block.append("}\n").toString();
    }

    /**
     * Host blocks that point the modules.v1 service of each public registry host at the registry's module
     * pull-through, with the job token as that host's credentials. A host block replaces the host's service
     * discovery, so the token is only ever sent to the registry. Empty when the module mirror is off or cannot be built.
     */
    String moduleMirrorBlock(String organizationName, String token) {
        if (!moduleMirrorEnabled) {
            return "";
        }
        if (organizationName == null || organizationName.isBlank() || providerMirrorRegistryUrl.isEmpty()) {
            log.warn("Module mirror is enabled but the organization name or the registry URL is unknown: modules are installed from their origin");
            return "";
        }
        String encoded = URLEncoder.encode(organizationName, StandardCharsets.UTF_8).replace("+", "%20");
        StringBuilder block = new StringBuilder();
        for (String host : validModuleMirrorHosts()) {
            block.append("host \"").append(host).append("\" {\n")
                    .append("  services = {\n")
                    .append("    \"modules.v1\" = \"").append(providerMirrorRegistryUrl)
                    .append("/terraform/modules/mirror/v1/").append(encoded).append("/").append(host).append("/\"\n")
                    .append("  }\n")
                    .append("}\n")
                    .append(String.format(CREDENTIALS_CONTENT, host, token)).append("\n");
        }
        return block.toString();
    }

    private List<String> validModuleMirrorHosts() {
        return moduleMirrorHosts.stream().filter(host -> {
            boolean valid = REGISTRY_HOST.matcher(host).matches();
            if (!valid) {
                log.warn("Skipping invalid module mirror host {}", host);
            }
            return valid;
        }).toList();
    }

    /** TerrakubeRegistryDomain, or the single-domain public URL's host when it is unset. */
    static String resolveRegistryDomain(String registryDomain, String publicUrl) {
        if (registryDomain != null && !registryDomain.isBlank()) {
            return registryDomain.trim();
        }
        if (publicUrl != null && !publicUrl.isBlank()) {
            return java.net.URI.create(publicUrl.trim()).getRawAuthority();
        }
        throw new IllegalStateException("Set TerrakubeRegistryDomain or TerrakubePublicUrl");
    }

    @Override
    public String generateServiceToken(int minutes, String organizationId, String jobId, String stepId) {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("An executor service token is always for one job: jobId is required");
        }
        // No workspaceId: that claim is what makes a token a runner token. The API reads the workspace from the job.
        return sign(minutes, organizationId, null, jobId, stepId);
    }

    @Override
    public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
        // Without a workspace this would not be a runner token but the executor's own, and it is handed to
        // the code of a job.
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("A runner token is always for one workspace: workspaceId is required");
        }
        return sign(minutes, organizationId, workspaceId, jobId, stepId);
    }

    private String sign(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
        SecretKey key = Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(this.internalSecret));

        var builder = Jwts.builder()
                .setHeaderParam("typ", "JWT")
                .setIssuer(WorkspaceSecurityImpl.ISSUER)
                .setSubject(WorkspaceSecurityImpl.SUBJECT)
                .setAudience(WorkspaceSecurityImpl.ISSUER)
                .claim("email", WorkspaceSecurityImpl.EMAIL)
                .claim("email_verified", true)
                .claim("name", WorkspaceSecurityImpl.NAME);

        if (organizationId != null && !organizationId.isBlank()) {
            builder.claim("organizationId", organizationId);
        }

        if (workspaceId != null && !workspaceId.isBlank()) {
            builder.claim("workspaceId", workspaceId);
        }

        if (jobId != null && !jobId.isBlank()) {
            builder.claim("jobId", jobId);
            String jti = (stepId != null && !stepId.isBlank()) ? (jobId + "-" + stepId) : jobId;
            builder.setId(jti);
        }

        if (stepId != null && !stepId.isBlank()) {
            builder.claim("stepId", stepId);
        }

        return builder.setIssuedAt(Date.from(Instant.now()))
                .setExpiration(Date.from(Instant.now().plus(minutes, ChronoUnit.MINUTES)))
                .signWith(key)
                .compact();
    }

    @Override
    public void addTerraformCredentials(String organizationId, String organizationName, String workspaceId,
                                        String jobId, String stepId) {

        String token = generateAccessToken(60, organizationId, workspaceId, jobId, stepId);
        String credentialFileContent = String.format(CREDENTIALS_CONTENT, registryDomain, token);
        String credentialFileContent2 = "";
        try {
            URL api = new URL(apiUrl);
            String apiHost = api.getHost();
            // On a single-domain host the registry and the API share one hostname: one block is enough.
            // registryDomain may carry a port (from the public URL's authority), so compare both forms.
            if (!apiHost.equalsIgnoreCase(registryDomain) && !api.getAuthority().equalsIgnoreCase(registryDomain)) {
                credentialFileContent2 = String.format(CREDENTIALS_CONTENT, apiHost, token);
            }
        } catch (MalformedURLException e) {
            log.error(e.getMessage());
        }

        try {
            File credentialFile = new File(
                    FilenameUtils.separatorsToSystem(
                            FileUtils.getUserDirectoryPath().concat(CREDENTIALS_FILE_NAME)
                    )
            );
            synchronized (this) {
                FileUtils.writeStringToFile(credentialFile, credentialFileContent, Charset.defaultCharset(), false);
                FileUtils.writeStringToFile(credentialFile, "\n", Charset.defaultCharset(), true);
                FileUtils.writeStringToFile(credentialFile, credentialFileContent2, Charset.defaultCharset(), true);
                String mirrorBlock = providerInstallationBlock(organizationName);
                if (!mirrorBlock.isEmpty()) {
                    FileUtils.writeStringToFile(credentialFile, "\n" + mirrorBlock, Charset.defaultCharset(), true);
                }
                String moduleBlock = moduleMirrorBlock(organizationName, token);
                if (!moduleBlock.isEmpty()) {
                    FileUtils.writeStringToFile(credentialFile, "\n" + moduleBlock, Charset.defaultCharset(), true);
                }

            }
        } catch (IOException e) {
            log.error(e.getMessage());
        }
    }

    /**
     * Purges ~/.terraformrc created for the executing job.
     * In Terrakube, persistent executor instances process a single job at a time due to capacity limits
     * and concurrency gating (ExecutorCapacityGate), and ephemeral executor runs use isolated 1:1
     * Kubernetes Job pods. Therefore, ~/.terraformrc belongs exclusively to the currently running
     * job and deleting it post-execution ensures no residual tokens linger on disk.
     */
    @Override
    public void cleanTerraformCredentials() {
        try {
            File credentialFile = new File(
                    FilenameUtils.separatorsToSystem(
                            FileUtils.getUserDirectoryPath().concat(CREDENTIALS_FILE_NAME)
                    )
            );
            synchronized (this) {
                if (credentialFile.exists()) {
                    FileUtils.deleteQuietly(credentialFile);
                    log.info("Terraform credentials file deleted: {}", credentialFile.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            log.error("Failed to clean terraform credentials: {}", e.getMessage());
        }
    }
}
