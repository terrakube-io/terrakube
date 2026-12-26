package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Validated
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.ephemeral")
public class EphemeralConfiguration {

    private String namespace;
    private String image;
    private String serviceAccountName;
    private List<String> secret;
    private List<String> configMap;
    private boolean emptyDirSecret = false;
    private String initSecretImage = "busybox:1.37.0";
    private boolean automountServiceAccountToken = false;
    private boolean allowWorkspaceServiceAccountOverride = false;
    private List<String> allowedServiceAccounts;
    private boolean allowWorkspaceProxyEnvVars = false;
    private List<String> allowedJobEnvVars;
    private List<String> allowedConfigMapMountPaths = new ArrayList<>();
    private List<String> allowedPluginCacheMountPaths = new ArrayList<>();
    private String trustedCaConfigMap;

    @jakarta.annotation.PostConstruct
    void validatePaths() throws Exception {
        allowedConfigMapMountPaths = normalize(allowedConfigMapMountPaths, "allowedConfigMapMountPaths");
        allowedPluginCacheMountPaths = normalize(allowedPluginCacheMountPaths, "allowedPluginCacheMountPaths");
    }

    private static List<String> normalize(List<String> paths, String setting) throws Exception {
        List<String> result = new ArrayList<>();
        for (String path : paths) result.add(EphemeralExecutorService.validateMountPath(path, setting));
        return result;
    }
    private boolean allowWorkspaceConfigMapOverride = false;
    private List<String> allowedConfigMaps;
    private boolean allowWorkspacePvcOverride = false;
    private List<String> allowedPvcClaims = new ArrayList<>();
    private Map<String, String> nodeSelector;
    /** Kubernetes rejects a Job whose activeDeadlineSeconds is not greater than zero. */
    @Positive
    private Long activeDeadlineSeconds;
    /** Zero is meaningful here: never retry a failed pod. */
    @PositiveOrZero
    private Integer backoffLimit;
    @PositiveOrZero
    private Integer ttlSecondsAfterFinished = 30;
    /**
     * Zero is legal but means an immediate SIGKILL, leaving terraform no time to release its
     * state lock. Defaults to 60 (double the measured ~28s JVM/library shutdown budget) rather
     * than inheriting Kubernetes' 30s pod default, which leaves no margin.
     */
    @PositiveOrZero
    private Long terminationGracePeriodSeconds = 60L;
}
