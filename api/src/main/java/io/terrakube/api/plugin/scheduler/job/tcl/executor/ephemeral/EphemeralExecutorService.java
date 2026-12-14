package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorContext;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.rs.job.Job;

import java.nio.charset.StandardCharsets;
import java.util.*;

@Slf4j
@Service
@AllArgsConstructor
public class EphemeralExecutorService {

    private static final String NODE_SELECTOR = "EPHEMERAL_CONFIG_NODE_SELECTOR_TAGS";
    private static final String TOLERATIONS = "EPHEMERAL_CONFIG_TOLERATIONS";
    private static final String SERVICE_ACCOUNT = "EPHEMERAL_CONFIG_SERVICE_ACCOUNT";
    private static final String ANNOTATIONS = "EPHEMERAL_CONFIG_ANNOTATIONS";
    private static final String CONFIG_MAP_NAME = "EPHEMERAL_CONFIG_MAP_NAME";
    private static final String CONFIG_MAP_PATH = "EPHEMERAL_CONFIG_MAP_MOUNT_PATH";
    private static final String TF_CACHE_DIR = "TF_PLUGIN_CACHE_DIR";
    private static final String PVC_CLAIM_NAME = "PVC_CLAIM_NAME";
    private static final String POD_SECURITY_CONTEXT = "EPHEMERAL_CONFIG_POD_SECURITY_CONTEXT";
    private static final String SECURITY_CONTEXT = "EPHEMERAL_CONFIG_SECURITY_CONTEXT";
    private static final String EPHEMERAL_CPU_REQUEST = "EPHEMERAL_CPU_REQUEST";
    private static final String EPHEMERAL_MEMORY_REQUEST = "EPHEMERAL_MEMORY_REQUEST";
    private static final String EPHEMERAL_STORAGE_REQUEST = "EPHEMERAL_STORAGE_REQUEST";
    private static final String EPHEMERAL_CPU_LIMIT = "EPHEMERAL_CPU_LIMIT";
    private static final String EPHEMERAL_MEMORY_LIMIT = "EPHEMERAL_MEMORY_LIMIT";
    private static final String EPHEMERAL_STORAGE_LIMIT = "EPHEMERAL_STORAGE_LIMIT";
    private static final String EPHEMERAL_JOB_ENV_VARS = "EPHEMERAL_JOB_ENV_VARS";
    private static final String LABELS = "EPHEMERAL_CONFIG_LABELS";
    private static final String ENVFROM_CONFIG_MAP = "EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP";
    private static final String POD_ANNOTATIONS = "EPHEMERAL_CONFIG_POD_ANNOTATIONS";
    private static final String WRITABLE_SECRETS_VOLUME = "writable-executor-secrets";
    private static final String DEFAULT_INIT_SECRET_IMAGE = "busybox:1.37.0";

    KubernetesClient kubernetesClient;
    EphemeralConfiguration ephemeralConfiguration;
    EncryptionService encryptionService;

    public void send(Job job, ExecutorContext executorContext) throws ExecutionException {
        final String jobName = String.format("job-%s-%s", job.getId(), System.currentTimeMillis());
        log.info("Ephemeral Executor Image {}, Job: {}, Namespace: {}, NodeSelector: {}", ephemeralConfiguration.getImage(), jobName, ephemeralConfiguration.getNamespace(), ephemeralConfiguration.getNodeSelector());
        final List<EnvFromSource> executorEnvFromSources = new ArrayList<>();
        final List<String> validSecrets = new ArrayList<>();
        if (!ephemeralConfiguration.isEmptyDirSecret()) {
            log.warn("Ephemeral executor emptyDirSecret is disabled. InternalSecret and credentials will be exposed via container envFrom (/proc/1/environ), allowing code executed in the workspace to decrypt EphemeralJobData. Enable emptyDirSecret to protect credentials.");
        }
        if (ephemeralConfiguration.getSecret() != null) {
            for (String secretName : ephemeralConfiguration.getSecret()) {
                if (secretName == null) {
                    continue;
                }
                String trimmed = secretName.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                validSecrets.add(trimmed);
                if (!ephemeralConfiguration.isEmptyDirSecret()) {
                    SecretEnvSource secretEnvSource = new SecretEnvSource();
                    secretEnvSource.setName(trimmed);
                    EnvFromSource envFromSource = new EnvFromSource();
                    envFromSource.setSecretRef(secretEnvSource);
                    executorEnvFromSources.add(envFromSource);
                }
            }
        }

        Optional<String> configMapEnvFromNames = Optional.ofNullable(
                executorContext.getEnvironmentVariables().getOrDefault(ENVFROM_CONFIG_MAP, null));
        if (configMapEnvFromNames.isPresent()) {
            for (String configMapName : configMapEnvFromNames.get().split(",")) {
                String trimmed = configMapName.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                ConfigMapEnvSource configMapEnvSource = new ConfigMapEnvSource();
                configMapEnvSource.setName(trimmed);
                EnvFromSource configMapEnvFrom = new EnvFromSource();
                configMapEnvFrom.setConfigMapRef(configMapEnvSource);
                executorEnvFromSources.add(configMapEnvFrom);
            }
        }

        EnvVar executorFlagBatch = new EnvVar();
        executorFlagBatch.setName("EphemeralFlagBatch");
        executorFlagBatch.setValue("true");

        EnvVar executorFlagBatchJsonContent = new EnvVar();
        try {
            executorFlagBatchJsonContent.setName("EphemeralJobData");
            ObjectMapper mapper = new ObjectMapper();
            String jobJson = mapper.writeValueAsString(executorContext);
            String encryptedJobJson = encryptionService.encrypt(jobJson);
            executorFlagBatchJsonContent.setValue(Base64.getEncoder().encodeToString(encryptedJobJson.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            log.error("Failed to encrypt ephemeral job data: {}", e.getMessage(), e);
            throw new ExecutionException(e);
        }

        final List<EnvVar> executorEnvVarFlags = new LinkedList<>();
        executorEnvVarFlags.add(executorFlagBatch);
        executorEnvVarFlags.add(executorFlagBatchJsonContent);
        if (ephemeralConfiguration.isEmptyDirSecret() && !validSecrets.isEmpty()) {
            EnvVar secretsDirEnvVar = new EnvVar();
            secretsDirEnvVar.setName("ExecutorSecretsDirectory");
            secretsDirEnvVar.setValue("/etc/terrakube/secrets");
            executorEnvVarFlags.add(secretsDirEnvVar);
        }

        Optional<String> additionalEnvVars=Optional.ofNullable(executorContext.getEnvironmentVariables().getOrDefault(EPHEMERAL_JOB_ENV_VARS, null));

        if (additionalEnvVars.isPresent()) {
            Map<String, String> parsedEnvVars = parseKeyValueString(additionalEnvVars.get());
            for (Map.Entry<String, String> entry : parsedEnvVars.entrySet()) {
                if (isOperatorOnlyInfracostEnvVar(entry.getKey())) {
                    log.warn("Skipping operator-only Infracost environment variable {} from {}", entry.getKey(), EPHEMERAL_JOB_ENV_VARS);
                    continue;
                }
                EnvVar envVar = new EnvVar();
                envVar.setName(entry.getKey());
                envVar.setValue(entry.getValue());
                executorEnvVarFlags.add(envVar);
            }
        }

        Optional<String> nodeSelector = Optional.ofNullable(executorContext.getEnvironmentVariables().getOrDefault(NODE_SELECTOR, null));
        Map<String, String> nodeSelectorInfo = new HashMap<>();
        log.info("Custom Node selector: {} {}", nodeSelector.isPresent(), nodeSelector.isEmpty());
        if(nodeSelector.isPresent()) {
            nodeSelectorInfo.putAll(parseKeyValueString(nodeSelector.get()));
        } else {
            log.info("Using default node selector information");
            nodeSelectorInfo = ephemeralConfiguration.getNodeSelector();
        }

        Optional<String> tolerationsInfo = Optional.ofNullable(
                executorContext.getEnvironmentVariables().getOrDefault(TOLERATIONS, null));
        List<Toleration> tolerations = new ArrayList<>();

        if (tolerationsInfo.isPresent()) {
            for (String tolerationData : tolerationsInfo.get().split(";")) {
                String[] info = tolerationData.split(":");
                Toleration toleration = new Toleration();

                if (info[0].contains("=")) {
                    String[] keyValue = info[0].split("=");
                    toleration.setKey(keyValue[0]);
                    toleration.setValue(keyValue[1]);
                } else {
                    toleration.setKey(info[0]);
                }
                
                toleration.setOperator(info.length > 1 ? info[1] : "Exists");
                toleration.setEffect(info.length > 2 ? info[2] : null);

                tolerations.add(toleration);
            }
        }

        Optional<String> annotationsInfo = Optional.ofNullable(executorContext.getEnvironmentVariables().getOrDefault(ANNOTATIONS, null));
        Map<String, String> annotations = new HashMap<>();
        log.info("Custom Annotations: {}", annotationsInfo.isPresent());
        if(annotationsInfo.isPresent()) {
            annotations.putAll(parseKeyValueString(annotationsInfo.get()));
        }

        Optional<String> podAnnotationsInfo = Optional.ofNullable(
                executorContext.getEnvironmentVariables().getOrDefault(POD_ANNOTATIONS, null));
        Map<String, String> podAnnotations = new HashMap<>();
        if (podAnnotationsInfo.isPresent()) {
            podAnnotations.putAll(parseKeyValueString(podAnnotationsInfo.get()));
        }

        Optional<String> serviceAccountInfo = Optional.ofNullable(
                executorContext.getEnvironmentVariables().getOrDefault(SERVICE_ACCOUNT, null));
        String serviceAccount = serviceAccountInfo
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .orElseGet(() -> {
                    String configured = ephemeralConfiguration.getServiceAccountName();
                    return (configured != null && !configured.isBlank()) ? configured.trim() : null;
                });

        // Volume and VolumeMount for ConfigMap if specified
        List<Volume> volumes = new ArrayList<>();
        List<VolumeMount> volumeMounts = new ArrayList<>();
        List<Container> initContainers = new ArrayList<>();

        if (ephemeralConfiguration.isEmptyDirSecret() && !validSecrets.isEmpty()) {
            Volume rawSecretVolume = new Volume();
            rawSecretVolume.setName("raw-secret");
            ProjectedVolumeSource projected = new ProjectedVolumeSource();
            List<VolumeProjection> sources = new ArrayList<>();
            for (String sName : validSecrets) {
                SecretProjection secretProj = new SecretProjection();
                secretProj.setName(sName);
                VolumeProjection proj = new VolumeProjection();
                proj.setSecret(secretProj);
                sources.add(proj);
            }
            projected.setSources(sources);
            rawSecretVolume.setProjected(projected);
            volumes.add(rawSecretVolume);

            Volume writableSecretsVolume = new Volume();
            writableSecretsVolume.setName(WRITABLE_SECRETS_VOLUME);
            EmptyDirVolumeSource emptyDir = new EmptyDirVolumeSource();
            emptyDir.setMedium("Memory");
            emptyDir.setSizeLimit(new Quantity("64Mi"));
            writableSecretsVolume.setEmptyDir(emptyDir);
            volumes.add(writableSecretsVolume);

            VolumeMount secretMount = new VolumeMount();
            secretMount.setName(WRITABLE_SECRETS_VOLUME);
            secretMount.setMountPath("/etc/terrakube/secrets");
            volumeMounts.add(secretMount);

            VolumeMount roMount = new VolumeMount();
            roMount.setName("raw-secret");
            roMount.setMountPath("/config-ro");
            roMount.setReadOnly(true);

            VolumeMount rwMount = new VolumeMount();
            rwMount.setName(WRITABLE_SECRETS_VOLUME);
            rwMount.setMountPath("/config-rw");

            String initImage = (ephemeralConfiguration.getInitSecretImage() != null && !ephemeralConfiguration.getInitSecretImage().isBlank())
                    ? ephemeralConfiguration.getInitSecretImage()
                    : DEFAULT_INIT_SECRET_IMAGE;

            SecurityContext initSecurityContext = new SecurityContextBuilder()
                    .withAllowPrivilegeEscalation(false)
                    .withCapabilities(new CapabilitiesBuilder().addToDrop("ALL").build())
                    .withSeccompProfile(new SeccompProfileBuilder().withType("RuntimeDefault").build())
                    .build();

            ResourceRequirements initResources = new ResourceRequirementsBuilder()
                    .addToRequests("cpu", new Quantity("50m"))
                    .addToRequests("memory", new Quantity("64Mi"))
                    .addToLimits("cpu", new Quantity("100m"))
                    .addToLimits("memory", new Quantity("64Mi"))
                    .build();

            Container initContainer = new ContainerBuilder()
                    .withName("copy-executor-secrets")
                    .withImage(initImage)
                    .withCommand("/bin/sh", "-c")
                    .withArgs("set -eu\nchmod 2770 /config-rw\nfor f in /config-ro/*; do\n  if [ -f \"$f\" ]; then\n    target=\"/config-rw/$(basename \"$f\")\"\n    cp -L \"$f\" \"$target\"\n    chmod 0660 \"$target\"\n  fi\ndone\n")
                    .withVolumeMounts(List.of(roMount, rwMount))
                    .withSecurityContext(initSecurityContext)
                    .withResources(initResources)
                    .build();
            initContainers.add(initContainer);
        }

        Optional<String> configMapNameOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(CONFIG_MAP_NAME));
        Optional<String> configMapMountPathOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(CONFIG_MAP_PATH));
        if (configMapNameOpt.isPresent()) {
            String configMapName = configMapNameOpt.get();
            String mountPath = configMapMountPathOpt.orElse("/data");  // Default mount path if not specified

            // Define ConfigMap volume
            Volume configMapVolume = new Volume();
            configMapVolume.setName("config-volume");
            ConfigMapVolumeSource configMapVolumeSource = new ConfigMapVolumeSource();
            configMapVolumeSource.setName(configMapName);
            configMapVolume.setConfigMap(configMapVolumeSource);
            volumes.add(configMapVolume);

            // Define VolumeMount for the container
            VolumeMount configMapMount = new VolumeMount();
            configMapMount.setName("config-volume");
            configMapMount.setMountPath(mountPath);
            volumeMounts.add(configMapMount);
        }

        Optional<String> configPVCOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(TF_CACHE_DIR));
        if (configPVCOpt.isPresent()) {
            String configPVCpath = configPVCOpt.get();
            String PluginVolumeName = "tf-plugin-volume";
            String pvcClaimName = executorContext.getEnvironmentVariables().getOrDefault(PVC_CLAIM_NAME, "terrakube-plugin-pvc");

            boolean pvcExists = kubernetesClient.persistentVolumeClaims()
                    .inNamespace(ephemeralConfiguration.getNamespace())
                    .withName(pvcClaimName)
                    .get() != null;

            if (pvcExists) {
                log.info("PVC {} exists, attaching to the volume.", pvcClaimName);
                Volume sharedVolume = new Volume();
                sharedVolume.setName(PluginVolumeName);
                PersistentVolumeClaimVolumeSource pvcSource = new PersistentVolumeClaimVolumeSource();
                pvcSource.setClaimName(pvcClaimName);
                sharedVolume.setPersistentVolumeClaim(pvcSource);

                VolumeMount sharedVolumeMount = new VolumeMount();
                sharedVolumeMount.setName(PluginVolumeName);
                sharedVolumeMount.setMountPath(configPVCpath);

                volumes.add(sharedVolume);
                volumeMounts.add(sharedVolumeMount);
            } else {
                log.warn("PVC {} does not exist, skipping volume attachment.", pvcClaimName);
            }
        }

        Optional<String> configPodSecurityContext = Optional
                .ofNullable(executorContext.getEnvironmentVariables().getOrDefault(POD_SECURITY_CONTEXT, null));
        PodSecurityContext podSecurityContext = new PodSecurityContextBuilder().withFsGroup(1000L).build();
        if (configPodSecurityContext.isPresent()) {
            log.info("Using custom pod security context");
            Map<String, String> podSecurityContextData = parseKeyValueString(configPodSecurityContext.get());
            for (Map.Entry<String, String> entry : podSecurityContextData.entrySet()) {
                switch (entry.getKey()) {
                    case "fsGroup":
                        podSecurityContext.setFsGroup(Long.parseLong(entry.getValue()));
                        break;
                    case "runAsNonRoot":
                        podSecurityContext.setRunAsNonRoot(Boolean.parseBoolean(entry.getValue()));
                        break;
                    case "runAsUser":
                        podSecurityContext.setRunAsUser(Long.parseLong(entry.getValue()));
                        break;
                    default:
                        throw new ExecutionException(new Throwable(String.format("Unknown value %s for %s", entry.getValue(), POD_SECURITY_CONTEXT)));
                }
            }
        }

        Optional<String> configSecurityContext = Optional
                .ofNullable(executorContext.getEnvironmentVariables().getOrDefault(SECURITY_CONTEXT, null));
        SecurityContext securityContext = new SecurityContext();
        if (configSecurityContext.isPresent()) {
            log.info("Using custom security context");
            Map<String, String> securityContextData = parseKeyValueString(configSecurityContext.get());
            for (Map.Entry<String, String> entry : securityContextData.entrySet()) {
                switch (entry.getKey()) {
                    case "allowPrivilegeEscalation":
                        securityContext.setAllowPrivilegeEscalation(Boolean.parseBoolean(entry.getValue()));
                        break;
                    default:
                        throw new ExecutionException(new Throwable(String.format("Unknown values %s for %s", entry.getValue(), SECURITY_CONTEXT)));
                }
            }
        }

        Optional<String> cpuRequestOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_CPU_REQUEST));
        Optional<String> memoryRequestOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_MEMORY_REQUEST));
        Optional<String> storageRequestOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_STORAGE_REQUEST));
        Optional<String> cpuLimitOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_CPU_LIMIT));
        Optional<String> memoryLimitOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_MEMORY_LIMIT));
        Optional<String> storageLimitOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(EPHEMERAL_STORAGE_LIMIT));

        ResourceRequirementsBuilder resourceBuilder = new ResourceRequirementsBuilder();
        boolean hasResources = false;

        if (cpuRequestOpt.isPresent()) {
            resourceBuilder.addToRequests("cpu", new Quantity(cpuRequestOpt.get()));
            hasResources = true;
        }
        if (memoryRequestOpt.isPresent()) {
            resourceBuilder.addToRequests("memory", new Quantity(memoryRequestOpt.get()));
            hasResources = true;
        }
        if (storageRequestOpt.isPresent()) {
            resourceBuilder.addToRequests("ephemeral-storage", new Quantity(storageRequestOpt.get()));
            hasResources = true;
        }
        if (cpuLimitOpt.isPresent()) {
            resourceBuilder.addToLimits("cpu", new Quantity(cpuLimitOpt.get()));
            hasResources = true;
        }
        if (memoryLimitOpt.isPresent()) {
            resourceBuilder.addToLimits("memory", new Quantity(memoryLimitOpt.get()));
            hasResources = true;
        }
        if (storageLimitOpt.isPresent()) {
            resourceBuilder.addToLimits("ephemeral-storage", new Quantity(storageLimitOpt.get()));
            hasResources = true;
        }

        Optional<String> labelsInfo = Optional.ofNullable(executorContext.getEnvironmentVariables().getOrDefault(LABELS, null));
        Map<String, String> labels = new HashMap<>();
        log.info("Custom Labels: {}", labelsInfo.isPresent());
        if(labelsInfo.isPresent()) {
            labels.putAll(parseKeyValueString(labelsInfo.get()));
        }

        labels.put("terrakube.io/organization", executorContext.getOrganizationId());
        labels.put("terrakube.io/workspace", executorContext.getWorkspaceId());

        JobBuilder jobBuilder = new JobBuilder()
                .withApiVersion("batch/v1")
                .withNewMetadata()
                .withName(jobName)
                .withLabels(labels)
                .withAnnotations(annotations)
                .endMetadata()
                .withNewSpec()
                .withNewTemplate()
                .withNewSpec()
                .withSecurityContext(podSecurityContext)
                .withNodeSelector(nodeSelectorInfo)
                .withServiceAccountName(serviceAccount)
                .withTolerations(tolerations)
                .withVolumes(volumes)
                .withInitContainers(initContainers)
                .addNewContainer()
                .withName("executor")
                .withEnvFrom(executorEnvFromSources)
                .withImage(ephemeralConfiguration.getImage())
                .withEnv(executorEnvVarFlags)
                .withVolumeMounts(volumeMounts)
                .withSecurityContext(securityContext)
                .withResources(hasResources ? resourceBuilder.build() : null)
                .endContainer()
                .withRestartPolicy("Never")
                .withTerminationGracePeriodSeconds(ephemeralConfiguration.getTerminationGracePeriodSeconds())
                .endSpec()
                .endTemplate()
                .withTtlSecondsAfterFinished(ephemeralConfiguration.getTtlSecondsAfterFinished())
                .withActiveDeadlineSeconds(ephemeralConfiguration.getActiveDeadlineSeconds())
                .withBackoffLimit(ephemeralConfiguration.getBackoffLimit())
                .endSpec();

        if (!podAnnotations.isEmpty()) {
            jobBuilder.editSpec().editTemplate().editOrNewMetadata()
                    .addToAnnotations(podAnnotations)
                    .endMetadata().endTemplate().endSpec();
        }

        if (!labels.isEmpty()) {
            jobBuilder.editSpec().editTemplate().editOrNewMetadata()
                    .addToLabels(labels)
                    .endMetadata().endTemplate().endSpec();
        }

        io.fabric8.kubernetes.api.model.batch.v1.Job k8sJob = jobBuilder.build();

        try {
            kubernetesClient.batch().v1().jobs().inNamespace(ephemeralConfiguration.getNamespace()).resource(k8sJob).serverSideApply();
        } catch (KubernetesClientException e) {
            if (isRetryable(e)) {
                throw new ExecutorUnavailableException(e);
            }
            throw new ExecutionException(e);
        } catch (Exception e) {
            throw new ExecutionException(e);
        }
    }

    // Mirrors PersistentExecutorService's ExecutorUnavailableException split: treat capacity/
    // availability signals from the Kubernetes API as retryable, and genuine request/config
    // rejections (a bad manifest, RBAC denial) as a real failure that retrying will never fix.
    private boolean isRetryable(KubernetesClientException e) {
        int code = e.getCode();
        if (code <= 0) {
            // No HTTP response reached at all - apiserver unreachable, connection refused, timed out.
            return true;
        }
        if (code == 429 || code >= 500) {
            // Throttled, or a server-side error - both expected to clear on their own.
            return true;
        }
        if (code == 403) {
            // Admission control returns 403 both when a ResourceQuota is exhausted (transient -
            // frees up as other jobs finish) and on RBAC denial (a real config error). Only the
            // former is worth retrying.
            String message = e.getMessage();
            return message != null && message.contains("exceeded quota");
        }
        return false;
    }

    private Map<String, String> parseKeyValueString(String input) {
        Map<String, String> result = new HashMap<>();

        if (input == null || input.trim().isEmpty()) {
            return result;
        }

        for (String pair : input.split(";")) {
            if (pair.trim().isEmpty()) {
                continue;
            }

            String[] keyValue = pair.split("=", 2);
            if (keyValue.length == 2) {
                result.put(keyValue[0].trim(), keyValue[1].trim());
            } else if (keyValue.length == 1) {
                result.put(keyValue[0].trim(), "");
            }
        }

        return result;
    }

    private static boolean isOperatorOnlyInfracostEnvVar(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.replaceAll("[_\\-.]", "").toLowerCase(Locale.ROOT);
        return normalized.startsWith("executorinfracost")
                || normalized.startsWith("ioterrakubeexecutorinfracost")
                || "infracostpricingapiendpoint".equals(normalized)
                || "infracostenabledashboard".equals(normalized);
    }
}
