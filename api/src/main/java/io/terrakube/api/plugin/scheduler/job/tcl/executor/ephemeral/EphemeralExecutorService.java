package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorBootstrapTokenService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorContext;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.rs.job.Job;

import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;

@Slf4j
@Service
public class EphemeralExecutorService {

    private static final String DISPATCH_ID = "terrakube.io/dispatch-id";
    private static final String PENDING_PREFIX = "pending:";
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
    ObjectMapper objectMapper;
    ExecutorBootstrapTokenService bootstrapTokenService;
    boolean bootstrapAuthEnabled;

    public EphemeralExecutorService(
            KubernetesClient kubernetesClient,
            EphemeralConfiguration ephemeralConfiguration,
            EncryptionService encryptionService,
            ObjectMapper objectMapper) {
        this(kubernetesClient, ephemeralConfiguration, encryptionService, objectMapper, null, false);
    }

    @Autowired
    public EphemeralExecutorService(
            KubernetesClient kubernetesClient,
            EphemeralConfiguration ephemeralConfiguration,
            EncryptionService encryptionService,
            ObjectMapper objectMapper,
            @Autowired(required = false) ExecutorBootstrapTokenService bootstrapTokenService,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled) {
        this.kubernetesClient = kubernetesClient;
        this.ephemeralConfiguration = ephemeralConfiguration;
        this.encryptionService = encryptionService;
        this.objectMapper = objectMapper;
        this.bootstrapTokenService = bootstrapTokenService;
        this.bootstrapAuthEnabled = bootstrapAuthEnabled;
    }

    public void send(Job job, ExecutorContext executorContext) throws ExecutionException {
        final boolean useBootstrap = bootstrapAuthEnabled;
        if (useBootstrap && bootstrapTokenService == null) throw new ExecutionException("Bootstrap service is required");
        final String jobName = "job-" + job.getId() + "-" + (useBootstrap ? UUID.randomUUID() : System.currentTimeMillis());
        log.info("Ephemeral Executor Image {}, Job: {}, Namespace: {}, NodeSelector: {}, BootstrapAuth: {}",
                ephemeralConfiguration.getImage(), jobName, ephemeralConfiguration.getNamespace(),
                ephemeralConfiguration.getNodeSelector(), useBootstrap);
        final List<EnvFromSource> executorEnvFromSources = new ArrayList<>();
        final List<String> validSecrets = new ArrayList<>();
        if (!useBootstrap) {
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
        }

        final Set<String> addedConfigMaps = new LinkedHashSet<>();
        if (ephemeralConfiguration.getConfigMap() != null) {
            for (String configMapName : ephemeralConfiguration.getConfigMap()) {
                addConfigMapEnvFrom(configMapName, addedConfigMaps, executorEnvFromSources);
            }
        }

        Set<String> workspaceMaps = new LinkedHashSet<>();
        Optional<String> configMapEnvFromNames = Optional.ofNullable(
                executorContext.getEnvironmentVariables().getOrDefault(ENVFROM_CONFIG_MAP, null));
        if (configMapEnvFromNames.isPresent()) {
            for (String configMapName : configMapEnvFromNames.get().split(",")) {
                String trimmed = configMapName.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String allowedConfigMap = validateWorkspaceConfigMap(trimmed, ENVFROM_CONFIG_MAP);
                if (!addedConfigMaps.contains(allowedConfigMap)) workspaceMaps.add(allowedConfigMap);
            }
        }

        EnvVar executorFlagBatch = new EnvVar();
        executorFlagBatch.setName("EphemeralFlagBatch");
        executorFlagBatch.setValue("true");

        final List<EnvVar> executorEnvVarFlags = new LinkedList<>();
        executorEnvVarFlags.add(executorFlagBatch);

        if (useBootstrap) {
            EnvVar bootstrapTokenEnv = new EnvVar();
            bootstrapTokenEnv.setName("ExecutorBootstrapToken");
            bootstrapTokenEnv.setValueFrom(new EnvVarSourceBuilder()
                    .withNewSecretKeyRef().withName(jobName).withKey("token").withOptional(false)
                    .endSecretKeyRef().build());
            executorEnvVarFlags.add(bootstrapTokenEnv);

            EnvVar bootstrapEnabledEnv = new EnvVar();
            bootstrapEnabledEnv.setName("ExecutorBootstrapAuthEnabled");
            bootstrapEnabledEnv.setValue("true");
            executorEnvVarFlags.add(bootstrapEnabledEnv);
        } else {
            EnvVar executorFlagBatchJsonContent = new EnvVar();
            try {
                executorFlagBatchJsonContent.setName("EphemeralJobData");
                String jobJson = objectMapper.writeValueAsString(executorContext);
                String encryptedJobJson = encryptionService.encrypt(jobJson);
                executorFlagBatchJsonContent.setValue(Base64.getEncoder().encodeToString(encryptedJobJson.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception e) {
                log.error("Failed to encrypt ephemeral job data: {}", e.getMessage(), e);
                throw new ExecutionException(e);
            }
            executorEnvVarFlags.add(executorFlagBatchJsonContent);
            if (ephemeralConfiguration.isEmptyDirSecret() && !validSecrets.isEmpty()) {
                EnvVar secretsDirEnvVar = new EnvVar();
                secretsDirEnvVar.setName("ExecutorSecretsDirectory");
                secretsDirEnvVar.setValue("/etc/terrakube/secrets");
                executorEnvVarFlags.add(secretsDirEnvVar);
            }
        }

        Optional<String> additionalEnvVars = Optional.ofNullable(executorContext.getEnvironmentVariables().getOrDefault(EPHEMERAL_JOB_ENV_VARS, null));

        if (additionalEnvVars.isPresent()) {
            Set<String> protectedEnvNames = new HashSet<>();
            for (EnvVar existing : executorEnvVarFlags) {
                if (existing.getName() != null) {
                    protectedEnvNames.add(normalizeEnvKey(existing.getName()));
                }
            }
            Map<String, String> parsedEnvVars = parseKeyValueString(additionalEnvVars.get());
            for (Map.Entry<String, String> entry : parsedEnvVars.entrySet()) {
                validateWorkspaceJobEnvVar(entry.getKey(), protectedEnvNames);
                EnvVar envVar = new EnvVar();
                envVar.setName(entry.getKey());
                envVar.setValue(entry.getValue());
                executorEnvVarFlags.add(envVar);
            }
        }

        // Only platform-selected maps get unrestricted envFrom. Reference individual approved
        // keys so changes to a workspace-selected map cannot introduce startup settings.
        if (!workspaceMaps.isEmpty()) {
            Set<String> protectedKeys = new HashSet<>();
            executorEnvVarFlags.forEach(v -> protectedKeys.add(normalizeEnvKey(v.getName())));
            List<String> allowed = ephemeralConfiguration.getAllowedJobEnvVars();
            if (allowed == null || allowed.isEmpty()) {
                throw new ExecutionException("Workspace environment ConfigMaps require allowed-job-env-vars");
            }
            for (String key : new LinkedHashSet<>(allowed)) {
                if (key == null || key.isBlank() || protectedKeys.contains(normalizeEnvKey(key))) continue;
                validateWorkspaceJobEnvVar(key, protectedKeys);
                for (String map : workspaceMaps) {
                    executorEnvVarFlags.add(new EnvVarBuilder().withName(key).withNewValueFrom()
                            .withNewConfigMapKeyRef().withName(map).withKey(key).withOptional(true)
                            .endConfigMapKeyRef().endValueFrom().build());
                }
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
        String requestedServiceAccount = serviceAccountInfo
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .orElse(null);
        String serviceAccount;
        if (requestedServiceAccount != null) {
            serviceAccount = resolveWorkspaceServiceAccount(requestedServiceAccount);
        } else {
            String configured = ephemeralConfiguration.getServiceAccountName();
            serviceAccount = (configured != null && !configured.isBlank()) ? configured.trim() : null;
        }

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
            String configMapName = validateWorkspaceConfigMap(configMapNameOpt.get(), CONFIG_MAP_NAME);
            String mountPath = configMapMountPathOpt.orElse("/data");
            if ("/mnt/platform/bindings/ca-certificates".equals(mountPath)
                    && configMapName.equals(ephemeralConfiguration.getTrustedCaConfigMap())) {
                // This exact operator-selected certificate source is the only binding exception.
            } else {
                mountPath = validateMountPath(mountPath, CONFIG_MAP_PATH);
                if (!mountPath.equals("/data") && !mountPath.startsWith("/data/")
                        && !ephemeralConfiguration.getAllowedConfigMapMountPaths().contains(mountPath)) {
                    throw new ExecutionException("ConfigMap destination is not permitted");
                }
            }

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
            configMapMount.setReadOnly(true);
            volumeMounts.add(configMapMount);
        }

        Optional<String> configPVCOpt = Optional.ofNullable(executorContext.getEnvironmentVariables().get(TF_CACHE_DIR));
        if (configPVCOpt.isPresent()) {
            String configPVCpath = validateMountPath(configPVCOpt.get(), TF_CACHE_DIR);
            if (volumeMounts.stream().anyMatch(m -> overlap(configPVCpath, m.getMountPath()))
                    || (!configPVCpath.equals("/home/cnb/.terraform.d/plugin-cache")
                    && !configPVCpath.equals("/opt/terrakube/cache")
                    && !ephemeralConfiguration.getAllowedPluginCacheMountPaths().contains(configPVCpath))) {
                throw new ExecutionException("Plugin cache destination is not permitted");
            }
            String PluginVolumeName = "tf-plugin-volume";
            String requestedPvc = executorContext.getEnvironmentVariables().get(PVC_CLAIM_NAME);
            String pvcClaimName = requestedPvc != null
                    ? validateWorkspacePvcClaim(requestedPvc)
                    : DEFAULT_PLUGIN_PVC_CLAIM;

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
                        boolean runAsNonRoot = Boolean.parseBoolean(entry.getValue());
                        if (!runAsNonRoot) {
                            throw new ExecutionException(new IllegalArgumentException(
                                    "runAsNonRoot=false is not permitted in " + POD_SECURITY_CONTEXT));
                        }
                        podSecurityContext.setRunAsNonRoot(true);
                        break;
                    case "runAsUser":
                        long runAsUser = Long.parseLong(entry.getValue());
                        if (runAsUser <= 0) {
                            throw new ExecutionException(new IllegalArgumentException(
                                    "runAsUser <= 0 (root) is not permitted in " + POD_SECURITY_CONTEXT));
                        }
                        podSecurityContext.setRunAsUser(runAsUser);
                        break;
                    default:
                        throw new ExecutionException(new Throwable(String.format("Unknown value %s for %s", entry.getValue(), POD_SECURITY_CONTEXT)));
                }
            }
        }

        Optional<String> configSecurityContext = Optional
                .ofNullable(executorContext.getEnvironmentVariables().getOrDefault(SECURITY_CONTEXT, null));
        SecurityContext securityContext = new SecurityContext();
        securityContext.setAllowPrivilegeEscalation(false);
        if (configSecurityContext.isPresent()) {
            log.info("Using custom security context");
            Map<String, String> securityContextData = parseKeyValueString(configSecurityContext.get());
            for (Map.Entry<String, String> entry : securityContextData.entrySet()) {
                switch (entry.getKey()) {
                    case "allowPrivilegeEscalation":
                        boolean allowEscalation = Boolean.parseBoolean(entry.getValue());
                        if (allowEscalation) {
                            throw new ExecutionException(new IllegalArgumentException(
                                    "allowPrivilegeEscalation=true is not permitted in " + SECURITY_CONTEXT));
                        }
                        securityContext.setAllowPrivilegeEscalation(false);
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
                .withAutomountServiceAccountToken(ephemeralConfiguration.isAutomountServiceAccountToken())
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
                .withSuspend(useBootstrap ? Boolean.TRUE : null)
                .withBackoffLimit(useBootstrap ? Integer.valueOf(0) : ephemeralConfiguration.getBackoffLimit())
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
            if (useBootstrap) {
                dispatchSuspended(k8sJob, executorContext);
            } else {
                kubernetesClient.batch().v1().jobs().inNamespace(ephemeralConfiguration.getNamespace()).resource(k8sJob).serverSideApply();
            }
        } catch (ExecutionException e) {
            throw e;
        } catch (KubernetesClientException e) {
            if (isRetryable(e)) {
                throw new ExecutorUnavailableException(e);
            }
            throw new ExecutionException(e);
        } catch (Exception e) {
            throw new ExecutionException(e);
        }
    }

    void dispatchSuspended(io.fabric8.kubernetes.api.model.batch.v1.Job manifest, ExecutorContext context)
            throws ExecutionException {
        String namespace = ephemeralConfiguration.getNamespace();
        String name = manifest.getMetadata().getName();
        String dispatchId = UUID.randomUUID().toString();
        manifest.getMetadata().getAnnotations().put(DISPATCH_ID, dispatchId);
        String key = namespace + "/" + name;
        String pendingCreate = key + "/" + PENDING_PREFIX + dispatchId;
        var jobs = kubernetesClient.batch().v1().jobs().inNamespace(namespace);
        // Register before create so an API restart cannot strand a suspended Job.
        bootstrapTokenService.track(pendingCreate);
        io.fabric8.kubernetes.api.model.batch.v1.Job created;
        try {
            created = jobs.resource(manifest).create();
        } catch (KubernetesClientException failure) {
            if (failure.getCode() != 409) throw failure;
            // Fabric8 can replay this same POST after losing the create response.
            reconcileCreate(namespace, name, dispatchId, pendingCreate);
            return;
        }
        String uid = Objects.requireNonNull(created.getMetadata().getUid());
        String attempt = key + "/" + uid;
        String token = null;
        try {
            bootstrapTokenService.track(attempt);
            bootstrapTokenService.finish(pendingCreate);
            context.setBootstrapAttempt(attempt);
            token = bootstrapTokenService.stage(context);
            var secret = new SecretBuilder().withNewMetadata().withName(name).withNamespace(namespace)
                    .addNewOwnerReference().withApiVersion("batch/v1").withKind("Job")
                    .withName(name).withUid(uid).endOwnerReference().endMetadata()
                    .withImmutable(true).withType("Opaque").addToStringData("token", token).build();
            // Do not surface client exceptions containing the Secret payload.
            kubernetesClient.secrets().inNamespace(namespace).resource(secret).create();
        } catch (Exception failure) {
            var rejection = dispatchFailure("stage bootstrap Secret", name, failure);
            try {
                if (token != null) bootstrapTokenService.revoke(token);
                jobs.resource(created).delete();
                bootstrapTokenService.finish(attempt);
            } catch (RuntimeException cleanup) {
                throw uncertainDispatch(name, cleanup);
            }
            throw rejection;
        }

        // The Job controller may update status while we create the Secret. Resume only
        // this Job, without depending on the resourceVersion returned by create.
        var resume = objectMapper.createArrayNode();
        resume.addObject().put("op", "test").put("path", "/metadata/uid").put("value", uid);
        resume.addObject().put("op", "replace").put("path", "/spec/suspend").put("value", false);
        try {
            jobs.resource(created).patch(PatchContext.of(PatchType.JSON), resume.toString());
        } catch (RuntimeException uncertain) {
            try {
                var observed = jobs.withName(name).get();
                if (observed != null && uid.equals(observed.getMetadata().getUid())) {
                    if (!Boolean.TRUE.equals(observed.getSpec().getSuspend())) return;
                    // Use the observed resource version to avoid deleting a resumed job.
                    jobs.resource(observed).lockResourceVersion(observed.getMetadata().getResourceVersion()).delete();
                    bootstrapTokenService.revoke(token);
                    bootstrapTokenService.finish(attempt);
                    throw dispatchFailure("resume suspended Job", name, uncertain);
                }
            } catch (RuntimeException unavailable) {
                throw uncertainDispatch(name, unavailable);
            }
            throw uncertainDispatch(name, uncertain);
        }
    }

    private void reconcileCreate(String namespace, String name, String dispatchId, String pendingCreate)
            throws ExecutionException {
        try {
            var observed = kubernetesClient.batch().v1().jobs().inNamespace(namespace).withName(name).get();
            if (observed != null) {
                var metadata = observed.getMetadata();
                if (!dispatchId.equals(metadata.getAnnotations().get(DISPATCH_ID))) {
                    bootstrapTokenService.finish(pendingCreate);
                    throw new ExecutorUnavailableException("Unrelated Job already exists for " + name);
                }
                if (observed.getSpec().getSuspend() == null) {
                    throw new IllegalStateException("Missing Job suspension state");
                }
                if (!observed.getSpec().getSuspend()) {
                    bootstrapTokenService.finish(pendingCreate);
                    return;
                }
                deleteSuspendedJob(namespace, name, metadata);
            }
            bootstrapTokenService.finish(pendingCreate);
        } catch (RuntimeException uncertain) {
            throw uncertainDispatch(name, uncertain);
        }
        throw new ExecutorUnavailableException("Retry suspended Job creation for " + name);
    }

    private void deleteSuspendedJob(String namespace, String name, ObjectMeta metadata) {
        if (metadata.getUid() == null || metadata.getResourceVersion() == null) {
            throw new IllegalStateException("Incomplete suspended Job metadata");
        }
        // Fabric8 lockResourceVersion alone omits the UID from DeleteOptions.
        var options = new DeleteOptionsBuilder().withNewPreconditions()
                .withUid(metadata.getUid()).withResourceVersion(metadata.getResourceVersion())
                .endPreconditions().build();
        kubernetesClient.raw("/apis/batch/v1/namespaces/" + namespace + "/jobs/" + name, "DELETE", options);
    }

    // Fabric8 exceptions may contain the Secret body. Never propagate the raw cause.
    private ExecutionException dispatchFailure(String operation, String name, Exception failure) {
        logDispatchFailure(operation, name, failure);
        String message = "Could not " + operation + " for " + name;
        return failure instanceof KubernetesClientException kube && isRetryable(kube)
                ? new ExecutorUnavailableException(message) : new ExecutionException(message);
    }

    private ExecutorUnavailableException uncertainDispatch(String name, RuntimeException failure) {
        logDispatchFailure("reconcile suspended Job", name, failure);
        return new ExecutorUnavailableException("Unknown dispatch outcome for " + name, null, true);
    }

    private void logDispatchFailure(String operation, String name, Exception failure) {
        log.warn("Could not {} for {} ({} HTTP status {})", operation, name,
                failure.getClass().getSimpleName(),
                failure instanceof KubernetesClientException kube ? kube.getCode() : "unavailable");
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void cleanAbandonedAttempts() {
        if (!bootstrapAuthEnabled) return;
        String namespace = ephemeralConfiguration.getNamespace();
        for (Object raw : bootstrapTokenService.overdue()) {
            String attempt = raw.toString();
            if (!attempt.startsWith(namespace + "/")) continue;
            String[] parts = attempt.substring(namespace.length() + 1).split("/", 2);
            String name = parts[0];
            if (!name.matches("job-[0-9]+-[0-9a-f-]{36}")) continue;
            // Only one replica can take an overdue attempt. A successful claim already removed it.
            if (!bootstrapTokenService.finish(attempt)) continue;
            try {
                var jobs = kubernetesClient.batch().v1().jobs().inNamespace(namespace);
                var observed = jobs.withName(name).get();
                if (observed == null) continue;
                if (parts.length == 2 && parts[1].startsWith(PENDING_PREFIX)) {
                    String dispatchId = parts[1].substring(PENDING_PREFIX.length());
                    if (!dispatchId.equals(observed.getMetadata().getAnnotations().get(DISPATCH_ID))
                            || !Boolean.TRUE.equals(observed.getSpec().getSuspend())) continue;
                    deleteSuspendedJob(namespace, name, observed.getMetadata());
                    continue;
                }
                if (parts.length == 2) {
                    if (!parts[1].equals(observed.getMetadata().getUid())) continue;
                } else if (!Boolean.TRUE.equals(observed.getSpec().getSuspend())) {
                    // A create that timed out cannot have resumed an attempt by itself.
                    continue;
                }
                jobs.resource(observed).lockResourceVersion(observed.getMetadata().getResourceVersion()).delete();
            } catch (RuntimeException failure) {
                bootstrapTokenService.track(attempt);
                log.warn("Will retry abandoned Job cleanup for {}", name);
            }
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

    private String resolveWorkspaceServiceAccount(String requestedServiceAccount) throws ExecutionException {
        if (ephemeralConfiguration.isAllowWorkspaceServiceAccountOverride()) {
            log.warn("Workspace ServiceAccount override is enabled (io.terrakube.executor.ephemeral.allow-workspace-service-account-override=true); using requested ServiceAccount '{}'",
                    requestedServiceAccount);
            return requestedServiceAccount;
        }
        List<String> allowedServiceAccounts = ephemeralConfiguration.getAllowedServiceAccounts();
        if (allowedServiceAccounts != null) {
            for (String allowed : allowedServiceAccounts) {
                if (allowed != null && allowed.trim().equals(requestedServiceAccount)) {
                    return requestedServiceAccount;
                }
            }
        }
        throw new ExecutionException(new IllegalArgumentException(
                "Workspace override of " + SERVICE_ACCOUNT + " ('" + requestedServiceAccount
                        + "') is disabled by default; configure io.terrakube.executor.ephemeral.service-account-name or allowed-service-accounts"));
    }

    private String validateWorkspaceConfigMap(String requestedConfigMap, String sourceVar) throws ExecutionException {
        String trimmed = requestedConfigMap != null ? requestedConfigMap.trim() : "";
        if (trimmed.isEmpty()) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Blank ConfigMap name is not permitted in " + sourceVar));
        }
        if (ephemeralConfiguration.isAllowWorkspaceConfigMapOverride()) {
            log.warn("Workspace ConfigMap override is enabled (io.terrakube.executor.ephemeral.allow-workspace-config-map-override=true); permitting ConfigMap '{}' from {}",
                    trimmed, sourceVar);
            return trimmed;
        }
        List<String> allowedConfigMaps = ephemeralConfiguration.getAllowedConfigMaps();
        if (allowedConfigMaps != null) {
            for (String allowed : allowedConfigMaps) {
                if (allowed != null && allowed.trim().equals(trimmed)) {
                    return trimmed;
                }
            }
        }
        throw new ExecutionException(new IllegalArgumentException(
                "Workspace override of " + sourceVar + " ('" + trimmed
                        + "') is disabled by default; configure io.terrakube.executor.ephemeral.allowed-config-maps"));
    }

    private String validateWorkspacePvcClaim(String rawPvcClaimName) throws ExecutionException {
        if (rawPvcClaimName == null || rawPvcClaimName.isBlank()) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Blank PVC name is not permitted in " + PVC_CLAIM_NAME));
        }
        String trimmed = rawPvcClaimName.trim();
        if (DEFAULT_PLUGIN_PVC_CLAIM.equals(trimmed)) {
            return trimmed;
        }
        if (ephemeralConfiguration.isAllowWorkspacePvcOverride()) {
            log.warn("Workspace PVC override is enabled (io.terrakube.executor.ephemeral.allow-workspace-pvc-override=true); attaching requested PVC '{}' from {}",
                    trimmed, PVC_CLAIM_NAME);
            return trimmed;
        }
        List<String> allowedPvcClaims = ephemeralConfiguration.getAllowedPvcClaims();
        if (allowedPvcClaims != null) {
            for (String allowed : allowedPvcClaims) {
                if (allowed != null && allowed.trim().equals(trimmed)) {
                    return trimmed;
                }
            }
        }
        throw new ExecutionException(new IllegalArgumentException(
                "Workspace override of " + PVC_CLAIM_NAME + " ('" + trimmed
                        + "') is disabled by default; configure io.terrakube.executor.ephemeral.allowed-pvc-claims"));
    }

    private static boolean overlap(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    static String validateMountPath(String rawPath, String envVarName) throws ExecutionException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Blank mount path is not permitted in " + envVarName));
        }
        String trimmed = rawPath.trim();
        if (!trimmed.startsWith("/") || trimmed.contains("\\")) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Mount path '" + trimmed + "' in " + envVarName + " must be an absolute POSIX path"));
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new ExecutionException(new IllegalArgumentException(
                        "Mount path '" + trimmed + "' in " + envVarName + " must not contain whitespace or control characters"));
            }
        }
        for (String segment : trimmed.split("/")) {
            if ("..".equals(segment)) {
                throw new ExecutionException(new IllegalArgumentException(
                        "Mount path '" + trimmed + "' in " + envVarName + " must not contain '..' segments"));
            }
        }
        String normalized = Paths.get(trimmed).normalize().toString();
        if ("/".equals(normalized) || "/tmp".equals(normalized)) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Mounting over a system root is not permitted in " + envVarName));
        }
        for (String protectedPrefix : PROTECTED_MOUNT_PREFIXES) {
            if (overlap(normalized, protectedPrefix)) {
                throw new ExecutionException(new IllegalArgumentException(
                        "Mount path '" + normalized + "' in " + envVarName
                                + " targets protected path prefix '" + protectedPrefix + "'"));
            }
        }
        return normalized;
    }

    private void validateWorkspaceJobEnvVar(String rawKey, Set<String> protectedEnvNames) throws ExecutionException {
        if (rawKey == null || rawKey.isBlank()) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Blank environment variable name is not permitted in " + EPHEMERAL_JOB_ENV_VARS));
        }
        String normalized = normalizeEnvKey(rawKey);
        if (protectedEnvNames.contains(normalized)) {
            throw new ExecutionException(new IllegalArgumentException(
                    "Environment variable '" + rawKey + "' cannot override platform-managed variable in " + EPHEMERAL_JOB_ENV_VARS));
        }

        if (isSensitiveEnvKey(normalized)) {
            throw new ExecutionException("Reserved runtime variable");
        }
        if (isExplicitlyAllowlisted(normalized)) return;

        if (PROXY_ENV_NAMES.contains(normalized) && ephemeralConfiguration.isAllowWorkspaceProxyEnvVars()) {
            log.warn("Permitting proxy environment variable '{}' from {} because io.terrakube.executor.ephemeral.allow-workspace-proxy-env-vars=true",
                    rawKey, EPHEMERAL_JOB_ENV_VARS);
            return;
        }

        throw new ExecutionException(new IllegalArgumentException(
                "Environment variable '" + rawKey + "' is not permitted in " + EPHEMERAL_JOB_ENV_VARS
                        + "; configure io.terrakube.executor.ephemeral.allowed-job-env-vars to allow it"));
    }

    private static boolean isSensitiveEnvKey(String normalizedKey) {
        for (String prefix : FORBIDDEN_ENV_PREFIXES) {
            if (normalizedKey.startsWith(prefix)) {
                return true;
            }
        }
        return FORBIDDEN_ENV_EXACT_NAMES.contains(normalizedKey);
    }

    private boolean isExplicitlyAllowlisted(String normalizedKey) {
        List<String> allowlist = ephemeralConfiguration.getAllowedJobEnvVars();
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        for (String entry : allowlist) {
            if (entry != null && !entry.isBlank() && normalizeEnvKey(entry).equals(normalizedKey)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeEnvKey(String key) {
        return key.trim().toUpperCase(Locale.ROOT).replaceAll("[_\\-.]", "");
    }

    private static final List<String> FORBIDDEN_ENV_PREFIXES = List.of(
            "SERVICEBINDING", "TFCLI", "TFTOKEN", "JAVAHOME", "HOME", "TRUSTSTORE",
            "JAVA", "JDK", "LD", "BPL", "LOADER", "CATALINA", "DYLD", "AZBUILDER",
            "TERRAKUBE",
            "IOTERRAKUBE",
            "IOEXECUTOR",
            "EXECUTOR",
            "EPHEMERAL",
            "INTERNALSECRET",
            "TERRAFORMSTATE",
            "AZURETERRAFORMSTATE",
            "AWSTERRAFORMSTATE",
            "AWSENDPOINT",
            "GCPTERRAFORMSTATE",
            "SPRING",
            "SERVER",
            "MANAGEMENT",
            "LOGGING",
            "BPE",
            "BP"
    );

    private static final Set<String> FORBIDDEN_ENV_EXACT_NAMES = Set.of(
            "LOGVIAAPI",
            "CUSTOMTERRAFORMRELEASESURL",
            "CUSTOMTOFURELEASESURL",
            "TERRAFORMDOWNLOADRESPONSETIMEOUT",
            "TERRAFORMRELEASESDOWNLOADTIMEOUT",
            "TERRAFORMBINARYDOWNLOADTIMEOUT",
            "AWSENABLEROLEAUTH",
            "AWSINCLUDEBACKENDKEYS",
            "AWSUSELOCKFILE",
            "AWSENDPOINTREGION",
            "AWSPATHSTYLEACCESS",
            "AWSCHUNKEDENCODINGENABLED",
            "AWSCHECKSUMVALIDATIONENABLED",
            "INFRACOSTPRICINGAPIENDPOINT",
            "INFRACOSTENABLEDASHBOARD",
            "JAVATOOLOPTIONS",
            "JAVAOPTIONS",
            "JDKJAVAOPTIONS",
            "JAVAOPTS",
            "LDPRELOAD",
            "LDLIBRARYPATH",
            "PATH",
            "CLASSPATH"
    );

    private static final String DEFAULT_PLUGIN_PVC_CLAIM = "terrakube-plugin-pvc";

    private static final List<String> PROTECTED_MOUNT_PREFIXES = List.of(
            "/mnt/platform",
            "/home/cnb/.terraformrc",
            "/home/cnb/.terraform.d/credentials.tfrc.json",
            "/etc",
            "/usr",
            "/bin",
            "/sbin",
            "/lib",
            "/lib64",
            "/proc",
            "/sys",
            "/dev",
            "/run",
            "/var/run",
            "/layers",
            "/workspace",
            "/cnb",
            "/home/cnb/.ssh",
            "/root"
    );

    private static final Set<String> PROXY_ENV_NAMES = Set.of(
            "HTTPPROXY",
            "HTTPSPROXY",
            "ALLPROXY",
            "NOPROXY"
    );

    private static void addConfigMapEnvFrom(
            String rawConfigMapName,
            Set<String> addedConfigMaps,
            List<EnvFromSource> envFromSources) {
        if (rawConfigMapName == null) {
            return;
        }
        String trimmed = rawConfigMapName.trim();
        if (trimmed.isEmpty() || !addedConfigMaps.add(trimmed)) {
            return;
        }
        ConfigMapEnvSource configMapEnvSource = new ConfigMapEnvSource();
        configMapEnvSource.setName(trimmed);
        EnvFromSource configMapEnvFrom = new EnvFromSource();
        configMapEnvFrom.setConfigMapRef(configMapEnvSource);
        envFromSources.add(configMapEnvFrom);
    }
}
