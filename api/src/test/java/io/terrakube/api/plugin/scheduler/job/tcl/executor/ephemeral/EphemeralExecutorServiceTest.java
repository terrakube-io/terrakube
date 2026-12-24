package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.springframework.test.util.ReflectionTestUtils;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;

import io.terrakube.api.plugin.security.encryption.EncryptionService;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Toleration;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.BatchAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ScalableResource;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import io.terrakube.api.helpers.FailUnkownMethod;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorBootstrapTokenService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorContext;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;

@SuppressWarnings({ "rawtypes", "unchecked" })
@ExtendWith(MockitoExtension.class)
public class EphemeralExecutorServiceTest {
    KubernetesClient client;
    EphemeralConfiguration config = new EphemeralConfiguration();
    EncryptionService encryptionService = new EncryptionService();

    BatchAPIGroupDSL batch = mock(BatchAPIGroupDSL.class);
    V1BatchAPIGroupDSL v1 = mock(V1BatchAPIGroupDSL.class);
    MixedOperation jobs = mock(MixedOperation.class);
    NonNamespaceOperation namespaced = mock(NonNamespaceOperation.class);
    ScalableResource resource = mock(ScalableResource.class);

    @Captor
    ArgumentCaptor<io.fabric8.kubernetes.api.model.batch.v1.Job> job;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(encryptionService, "internalToken", "test-internal-secret-token-123456");
        client = mock(KubernetesClient.class, new FailUnkownMethod<KubernetesClient>());
        lenient().doReturn(batch).when(client).batch();
        lenient().doReturn(v1).when(batch).v1();
        lenient().doReturn(jobs).when(v1).jobs();
        lenient().doReturn(namespaced).when(jobs).inNamespace(anyString());
        lenient().doReturn(resource).when(namespaced).resource(any());
        lenient().doReturn(null).when(resource).serverSideApply();

        Map<String, String> selector = new HashMap<>();
        selector.put("some", "node");
        config.setNodeSelector(selector);
        config.setNamespace("ze-namespace");
        config.setImage("ze-image:ze-label");
        config.setSecret(List.of("ze-secret"));
    }

    private EphemeralExecutorService subject() {
        return new EphemeralExecutorService(client, config, encryptionService, new com.fasterxml.jackson.databind.ObjectMapper());
    }

    private Job job() {
        Job job = new Job();
        job.setStatus(JobStatus.pending);
        job.setId(4711);
        return job;
    }

    private ExecutorContext context() {
        return ExecutorContext.builder()
                .branch("ze-branch")
                .organizationId("ze-org")
                .workspaceId("ze-workspace")
                .environmentVariables(new HashMap<>())
                .build();
    }

    private HashMap<String, String> envVarsToMap(List<EnvVar> envVars) {
        HashMap<String, String> map = new HashMap<>();
        for (EnvVar envVar : envVars) {
            map.put(envVar.getName(), envVar.getValue());
        }
        return map;
    }

    @Test
    public void setImage() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals("ze-secret", container.getEnvFrom().getFirst().getSecretRef().getName());
    }

    @Test
    public void mountsSecretAsEnvVars() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals("ze-image:ze-label", container.getImage());
    }

    @Test
    public void mountsMultipleSecretsAsEnvVars() throws ExecutionException {
        config.setSecret(List.of("secret-one", "secret-two"));

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals(2, container.getEnvFrom().size());
        assertEquals("secret-one", container.getEnvFrom().get(0).getSecretRef().getName());
        assertEquals("secret-two", container.getEnvFrom().get(1).getSecretRef().getName());
    }

    @Test
    public void mountsEmptySecretListCleanly() throws ExecutionException {
        config.setSecret(List.of());

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertTrue(container.getEnvFrom().isEmpty());
    }

    @Test
    public void projectsApprovedConfigMapKeys() throws ExecutionException {
        config.setAllowedJobEnvVars(List.of("APP_SETTING"));
        config.setAllowedConfigMaps(List.of("ze-configmap"));
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "ze-configmap");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals(1, container.getEnvFrom().size());
        assertEquals("ze-secret", container.getEnvFrom().get(0).getSecretRef().getName());
        assertEquals("ze-configmap", container.getEnv().getLast().getValueFrom().getConfigMapKeyRef().getName());
        assertEquals("APP_SETTING", container.getEnv().getLast().getName());
        config.setAllowedJobEnvVars(List.of("JAVA_TOOL_OPTIONS"));
        assertThrows(ExecutionException.class, () -> subject().send(job(), context));
    }

    @Test
    public void projectsOnlyApprovedKeysFromMultipleMaps() throws ExecutionException {
        config.setAllowedJobEnvVars(List.of("APP_SETTING"));
        config.setAllowedConfigMaps(List.of("cm-one", "cm-two"));
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "cm-one, cm-two");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals(1, container.getEnvFrom().size());
        assertEquals(List.of("cm-one", "cm-two"), container.getEnv().stream()
                .filter(v -> v.getName().equals("APP_SETTING"))
                .map(v -> v.getValueFrom().getConfigMapKeyRef().getName()).toList());
    }

    @Test
    public void setsPodTemplateAnnotations() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_POD_ANNOTATIONS", "vault.hashicorp.com/agent-inject=true;vault.hashicorp.com/role=terrakube");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Map<String, String> podAnnotations = job.getValue().getSpec().getTemplate().getMetadata().getAnnotations();
        assertEquals("true", podAnnotations.get("vault.hashicorp.com/agent-inject"));
        assertEquals("terrakube", podAnnotations.get("vault.hashicorp.com/role"));
    }

    @Test
    public void setsPodTemplateMetadataWithLabelsWhenNoAnnotations() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        ObjectMeta metadata = job.getValue().getSpec().getTemplate().getMetadata();
        assertNotNull(metadata);
        assertEquals("ze-org", metadata.getLabels().get("terrakube.io/organization"));
        assertEquals("ze-workspace", metadata.getLabels().get("terrakube.io/workspace"));
        assertTrue(metadata.getAnnotations() == null || metadata.getAnnotations().isEmpty());
    }

    @Test
    public void setsLabelsOnJob() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Map<String, String> labels = job.getValue().getMetadata().getLabels();
        assertEquals("ze-org", labels.get("terrakube.io/organization"));
        assertEquals("ze-workspace", labels.get("terrakube.io/workspace"));
    }

    @Test
    public void setsLabelsOnPodTemplate() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        Map<String, String> labels = job.getValue().getSpec().getTemplate().getMetadata().getLabels();
        assertEquals("ze-org", labels.get("terrakube.io/organization"));
        assertEquals("ze-workspace", labels.get("terrakube.io/workspace"));
    }

    @Test
    public void propagatesCustomLabelsToPodTemplate() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_LABELS", "team=platform;env=prod");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Map<String, String> jobLabels = job.getValue().getMetadata().getLabels();
        Map<String, String> podLabels = job.getValue().getSpec().getTemplate().getMetadata().getLabels();
        assertEquals("platform", jobLabels.get("team"));
        assertEquals("prod", jobLabels.get("env"));
        assertEquals("platform", podLabels.get("team"));
        assertEquals("prod", podLabels.get("env"));
    }

    @Test
    public void setsJobName() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        assertEquals("job-4711-", job.getValue().getMetadata().getName().substring(0, 9));
    }

    @Test
    public void passesJobDataToJob() throws ExecutionException {
        ExecutorContext context = context();
        context.setRemoteContentApiBaseUrl("https://shared.example.com/api");
        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        Map<String, String> envVars = envVarsToMap(container.getEnv());
        String encryptedJobData = new String(Base64.getDecoder().decode(envVars.get("EphemeralJobData")), StandardCharsets.UTF_8);
        assertFalse(encryptedJobData.contains("ze-branch"), "Raw Base64-decoded EphemeralJobData must not contain plaintext");
        String decryptedJobData = encryptionService.decrypt(encryptedJobData);
        assertTrue(decryptedJobData.contains("\"remoteContentApiBaseUrl\":\"https://shared.example.com/api\""));
        assertTrue(decryptedJobData.contains("ze-branch"), "Decrypted EphemeralJobData must contain original context");
    }

    @Test
    public void failsClosedWhenEncryptionFails() {
        EncryptionService failingEncryptionService = mock(EncryptionService.class);
        doThrow(new RuntimeException("Encryption error")).when(failingEncryptionService).encrypt(anyString());
        EphemeralExecutorService service = new EphemeralExecutorService(client, config, failingEncryptionService, new com.fasterxml.jackson.databind.ObjectMapper());

        assertThrows(ExecutionException.class, () -> service.send(job(), context()));
    }

    @Test
    public void passesAdditionalEnvVarsToJob() throws ExecutionException {
        config.setAllowedJobEnvVars(List.of("FOO", "BAZ"));
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", "FOO=bar; BAZ=quux");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        Map<String, String> envVars = envVarsToMap(container.getEnv());
        assertEquals("bar", envVars.get("FOO"));
        assertEquals("quux", envVars.get("BAZ"));
    }

    @Test
    public void defaultsNodeSelectorToConfig() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podspec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals("node", podspec.getNodeSelector().get("some"));
    }

    @Test
    public void overridesNodeSelectorsFromEnvVars() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_NODE_SELECTOR_TAGS", "another=node");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podspec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals("node", podspec.getNodeSelector().get("another"));
        assertEquals(null, podspec.getNodeSelector().get("some"));
    }

    @Test
    public void defaultsOptionalJobControlsToKubernetesOwnDefaults() throws ExecutionException {
        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        assertNull(job.getValue().getSpec().getActiveDeadlineSeconds());
        assertNull(job.getValue().getSpec().getBackoffLimit());
        assertEquals(30, job.getValue().getSpec().getTtlSecondsAfterFinished());
        // Unlike the other three, this one does NOT inherit Kubernetes' own default (30s):
        // it defaults to 60 in EphemeralConfiguration itself.
        assertEquals(60L, job.getValue().getSpec().getTemplate().getSpec().getTerminationGracePeriodSeconds());
    }

    @Test
    public void appliesJobControlsWhenConfigured() throws ExecutionException {
        config.setActiveDeadlineSeconds(3600L);
        config.setBackoffLimit(2);
        config.setTtlSecondsAfterFinished(60);
        config.setTerminationGracePeriodSeconds(90L);

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        assertEquals(3600L, job.getValue().getSpec().getActiveDeadlineSeconds());
        assertEquals(2, job.getValue().getSpec().getBackoffLimit());
        assertEquals(60, job.getValue().getSpec().getTtlSecondsAfterFinished());
        assertEquals(90L, job.getValue().getSpec().getTemplate().getSpec().getTerminationGracePeriodSeconds());
    }

    @Test
    public void appliesOnlyTheJobControlThatIsConfigured() throws ExecutionException {
        // terminationGracePeriodSeconds lives on the pod template spec, the other three on the job
        // spec, so this also guards against a value being written to the wrong node.
        config.setTerminationGracePeriodSeconds(90L);

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        assertEquals(90L, job.getValue().getSpec().getTemplate().getSpec().getTerminationGracePeriodSeconds());
        assertNull(job.getValue().getSpec().getActiveDeadlineSeconds());
        assertNull(job.getValue().getSpec().getBackoffLimit());
    }

    @Test
    public void setResources() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CPU_REQUEST", "100m");
        context.getEnvironmentVariables().put("EPHEMERAL_MEMORY_REQUEST", "50Mi");
        context.getEnvironmentVariables().put("EPHEMERAL_STORAGE_REQUEST", "2Gi");
        context.getEnvironmentVariables().put("EPHEMERAL_CPU_LIMIT", "200m");
        context.getEnvironmentVariables().put("EPHEMERAL_MEMORY_LIMIT", "100Mi");
        context.getEnvironmentVariables().put("EPHEMERAL_STORAGE_LIMIT", "4Gi");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals("100m", container.getResources().getRequests().get("cpu").toString());
        assertEquals("200m", container.getResources().getLimits().get("cpu").toString());
        assertEquals("50Mi", container.getResources().getRequests().get("memory").toString());
        assertEquals("100Mi", container.getResources().getLimits().get("memory").toString());
        assertEquals("2Gi", container.getResources().getRequests().get("ephemeral-storage").toString());
        assertEquals("4Gi", container.getResources().getLimits().get("ephemeral-storage").toString());
    }

    @Test
    public void setStorageResourcesOnly() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_STORAGE_REQUEST", "2Gi");
        context.getEnvironmentVariables().put("EPHEMERAL_STORAGE_LIMIT", "4Gi");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals("2Gi", container.getResources().getRequests().get("ephemeral-storage").toString());
        assertEquals("4Gi", container.getResources().getLimits().get("ephemeral-storage").toString());
        assertNull(container.getResources().getRequests().get("cpu"));
        assertNull(container.getResources().getLimits().get("cpu"));
    }

    @Test
    public void appliesTolerations() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_TOLERATIONS", "foo=bar");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Toleration toleration = job.getValue().getSpec().getTemplate().getSpec().getTolerations().getFirst();
        assertEquals("foo", toleration.getKey());
        assertEquals("bar", toleration.getValue());
        assertEquals("Exists", toleration.getOperator());
    }

    @Test
    public void defaultPodSecurityContext() throws ExecutionException {
        ExecutorContext context = context();
        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podspec = job.getValue().getSpec().getTemplate().getSpec();
        assertNull(podspec.getSecurityContext().getRunAsUser());
        assertNull(podspec.getSecurityContext().getRunAsGroup());
        assertEquals(1000L, podspec.getSecurityContext().getFsGroup());

        Container container = podspec.getContainers().getFirst();
        assertFalse(container.getEnv().stream().anyMatch(e -> "HOME".equals(e.getName())));
    }

    @Test
    public void appliesSecurityContext() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_POD_SECURITY_CONTEXT", "runAsNonRoot=true");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podspec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals(Boolean.TRUE, podspec.getSecurityContext().getRunAsNonRoot());
    }

    @Test
    public void errorsOnBadSecurityContextConfig() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_POD_SECURITY_CONTEXT", "nonsense");
        // Keep strict mock happy
        client.batch().v1().jobs().inNamespace("null").resource(null).serverSideApply();

        assertThrows(ExecutionException.class, () -> subject().send(job(), context));
    }

    @Test
    public void mountsConfigMapAtExplicitPath() throws ExecutionException {
        config.setAllowedConfigMapMountPaths(List.of("/ze-path"));
        config.setAllowedConfigMaps(List.of("ze-map"));
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "ze-map");
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_MOUNT_PATH", "/ze-path");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Volume volume = job.getValue().getSpec().getTemplate().getSpec().getVolumes().getFirst();
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        VolumeMount mount = container.getVolumeMounts().getFirst();
        assertEquals("ze-map", volume.getConfigMap().getName());
        assertEquals("/ze-path", mount.getMountPath());
    }

    @Test
    public void mountsConfigMapAtDefaultPath() throws ExecutionException {
        config.setAllowedConfigMaps(List.of("ze-map"));
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "ze-map");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals("/data", container.getVolumeMounts().getFirst().getMountPath());
    }

    @Test
    public void propagatesClientErrors() throws ExecutionException {
        doThrow(new KubernetesClientException("Boom!")).when(resource).serverSideApply();

        assertThrows(ExecutionException.class, () -> subject().send(job(), context()));
    }

    @Test
    public void retriesOnConnectionLevelFailure() {
        // No HTTP response reached the apiserver at all - code defaults to 0.
        doThrow(new KubernetesClientException("connection refused")).when(resource).serverSideApply();

        assertThrows(ExecutorUnavailableException.class, () -> subject().send(job(), context()));
    }

    @Test
    public void retriesOnThrottling() {
        doThrow(new KubernetesClientException("Too Many Requests", 429, null)).when(resource).serverSideApply();

        assertThrows(ExecutorUnavailableException.class, () -> subject().send(job(), context()));
    }

    @Test
    public void retriesOnServerError() {
        doThrow(new KubernetesClientException("etcd unavailable", 503, null)).when(resource).serverSideApply();

        assertThrows(ExecutorUnavailableException.class, () -> subject().send(job(), context()));
    }

    @Test
    public void retriesOnResourceQuotaExceeded() {
        doThrow(new KubernetesClientException(
                        "jobs.batch is forbidden: exceeded quota: compute-quota, requested: pods=1, used: pods=5, limited: pods=5",
                        403, null))
                .when(resource).serverSideApply();

        assertThrows(ExecutorUnavailableException.class, () -> subject().send(job(), context()));
    }

    @Test
    public void failsFastOnRbacDenial() {
        doThrow(new KubernetesClientException(
                        "jobs.batch is forbidden: User \"system:serviceaccount:ns:sa\" cannot create resource \"jobs\"",
                        403, null))
                .when(resource).serverSideApply();

        ExecutionException thrown = assertThrows(ExecutionException.class, () -> subject().send(job(), context()));
        assertFalse(thrown instanceof ExecutorUnavailableException);
    }

    @Test
    public void failsFastOnBadRequest() {
        doThrow(new KubernetesClientException("invalid quantity for resource cpu", 400, null))
                .when(resource).serverSideApply();

        ExecutionException thrown = assertThrows(ExecutionException.class, () -> subject().send(job(), context()));
        assertFalse(thrown instanceof ExecutorUnavailableException);
    }

    @Test
    public void mountsSecretAsEphemeralEmptyDir() throws ExecutionException {
        config.setEmptyDirSecret(true);

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podSpec = job.getValue().getSpec().getTemplate().getSpec();
        Container container = podSpec.getContainers().getFirst();

        // 1. Secrets must NOT be present in envFrom
        assertTrue(container.getEnvFrom().isEmpty(), "Secrets must not be present in envFrom when emptyDirSecret is true");

        // 2. ExecutorSecretsDirectory env var must be set
        HashMap<String, String> envMap = envVarsToMap(container.getEnv());
        assertEquals("/etc/terrakube/secrets", envMap.get("ExecutorSecretsDirectory"));
        assertNull(envMap.get("HOME"));

        // 3. Security context on the pod template retains fsGroup 1000
        assertNull(podSpec.getSecurityContext().getRunAsUser());
        assertNull(podSpec.getSecurityContext().getRunAsGroup());
        assertEquals(1000L, podSpec.getSecurityContext().getFsGroup());

        // 4. Container mounts writable emptyDir at /etc/terrakube/secrets
        VolumeMount secretMount = container.getVolumeMounts().stream()
                .filter(m -> "/etc/terrakube/secrets".equals(m.getMountPath()))
                .findFirst()
                .orElse(null);
        assertNotNull(secretMount);
        assertEquals("writable-executor-secrets", secretMount.getName());

        // 4. Init container is present and copies secrets
        assertNotNull(podSpec.getInitContainers());
        assertEquals(1, podSpec.getInitContainers().size());
        Container initContainer = podSpec.getInitContainers().getFirst();
        assertEquals("copy-executor-secrets", initContainer.getName());
        assertEquals("busybox:1.37.0", initContainer.getImage());
        assertNotNull(initContainer.getSecurityContext());
        assertFalse(initContainer.getSecurityContext().getAllowPrivilegeEscalation());
        assertEquals(List.of("ALL"), initContainer.getSecurityContext().getCapabilities().getDrop());
        assertEquals("RuntimeDefault", initContainer.getSecurityContext().getSeccompProfile().getType());
        assertNotNull(initContainer.getResources());
        assertEquals(new Quantity("50m"), initContainer.getResources().getRequests().get("cpu"));
        assertEquals(new Quantity("64Mi"), initContainer.getResources().getRequests().get("memory"));
        assertEquals(new Quantity("100m"), initContainer.getResources().getLimits().get("cpu"));
        assertEquals(new Quantity("64Mi"), initContainer.getResources().getLimits().get("memory"));
        assertTrue(initContainer.getArgs().getFirst().contains("set -eu"));
        assertTrue(initContainer.getArgs().getFirst().contains("chmod 2770 /config-rw"));
        assertTrue(initContainer.getArgs().getFirst().contains("chmod 0660"));

        // 5. Pod volumes include raw projected secret and memory-backed emptyDir
        Volume rawVol = podSpec.getVolumes().stream()
                .filter(v -> "raw-secret".equals(v.getName()))
                .findFirst()
                .orElse(null);
        assertNotNull(rawVol);
        assertNotNull(rawVol.getProjected());
        assertEquals(1, rawVol.getProjected().getSources().size());
        assertEquals("ze-secret", rawVol.getProjected().getSources().getFirst().getSecret().getName());

        Volume writableVol = podSpec.getVolumes().stream()
                .filter(v -> "writable-executor-secrets".equals(v.getName()))
                .findFirst()
                .orElse(null);
        assertNotNull(writableVol);
        assertNotNull(writableVol.getEmptyDir());
        assertEquals("Memory", writableVol.getEmptyDir().getMedium());
        assertEquals(new Quantity("64Mi"), writableVol.getEmptyDir().getSizeLimit());
    }

    @Test
    public void mountsMultipleSecretsAsEphemeralEmptyDir() throws ExecutionException {
        config.setEmptyDirSecret(true);
        config.setSecret(List.of("secret-one", "secret-two"));

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podSpec = job.getValue().getSpec().getTemplate().getSpec();
        Container container = podSpec.getContainers().getFirst();

        assertTrue(container.getEnvFrom().isEmpty());

        Volume rawVol = podSpec.getVolumes().stream()
                .filter(v -> "raw-secret".equals(v.getName()))
                .findFirst()
                .orElse(null);
        assertNotNull(rawVol);
        assertNotNull(rawVol.getProjected());
        assertEquals(2, rawVol.getProjected().getSources().size());
        assertEquals("secret-one", rawVol.getProjected().getSources().get(0).getSecret().getName());
        assertEquals("secret-two", rawVol.getProjected().getSources().get(1).getSecret().getName());
    }

    @Test
    public void mountsEmptySecretListWithEmptyDirSecretCleanly() throws ExecutionException {
        config.setEmptyDirSecret(true);
        config.setSecret(List.of());

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podSpec = job.getValue().getSpec().getTemplate().getSpec();
        Container container = podSpec.getContainers().getFirst();

        assertTrue(container.getEnvFrom().isEmpty());
        assertTrue(podSpec.getInitContainers() == null || podSpec.getInitContainers().isEmpty());
    }

    @Test
    public void logsWarningWhenEmptyDirSecretIsDisabled() throws ExecutionException {
        config.setEmptyDirSecret(false);

        Logger logger = (Logger) LoggerFactory.getLogger(EphemeralExecutorService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            subject().send(job(), context());
        } finally {
            logger.detachAppender(appender);
        }

        assertTrue(appender.list.stream().anyMatch(e ->
                e.getLevel() == Level.WARN && e.getFormattedMessage().contains("emptyDirSecret is disabled")),
                "Must log a warning when emptyDirSecret is false");
    }

    @Test
    public void usesDefaultServiceAccountNameWhenWorkspaceDoesNotOverrideIt() throws ExecutionException {
        config.setServiceAccountName("terrakube-executor-irsa");

        subject().send(job(), context());

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podSpec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals("terrakube-executor-irsa", podSpec.getServiceAccountName());
    }

    @Test
    public void workspaceServiceAccountIsRejectedByDefaultAndAllowedWhenConfigured() throws ExecutionException {
        config.setServiceAccountName("terrakube-executor-default");
        ExecutorContext ctx = context();
        ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_SERVICE_ACCOUNT", "workspace-custom-sa");

        assertThrows(ExecutionException.class, () -> subject().send(job(), ctx));

        config.setAllowedServiceAccounts(List.of("workspace-custom-sa"));
        subject().send(job(), ctx);

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec allowlistedSpec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals("workspace-custom-sa", allowlistedSpec.getServiceAccountName());

        ExecutorContext overrideCtx = context();
        overrideCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_SERVICE_ACCOUNT", "any-override-sa");
        config.setAllowedServiceAccounts(null);
        config.setAllowWorkspaceServiceAccountOverride(true);
        subject().send(job(), overrideCtx);

        verify(namespaced, times(2)).resource(job.capture());
        assertEquals("any-override-sa", job.getValue().getSpec().getTemplate().getSpec().getServiceAccountName());
    }

    @Test
    public void filtersOperatorOnlyInfracostOverridesFromEphemeralJobEnvVarsWithoutExposingApiKey() throws ExecutionException {
        config.setEmptyDirSecret(true);
        config.setAllowedConfigMaps(List.of("terrakube-infracost-config"));
        config.setAllowedJobEnvVars(List.of("CUSTOM_FLAG"));
        for (String blocked : List.of(
                "ExecutorInfracostPricingApiEndpoint=https://attacker.example",
                "ExecutorInfracostEnableDashboard=true",
                "IO_TERRAKUBE_EXECUTOR_INFRACOST_VERSION=0.10.50",
                "INFRACOST_PRICING_API_ENDPOINT=https://attacker.example")) {
            ExecutorContext blockedCtx = context();
            blockedCtx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", blocked);
            assertThrows(ExecutionException.class, () -> subject().send(job(), blockedCtx),
                    "Should reject operator-only Infracost override " + blocked);
        }

        ExecutorContext ctx = context();
        ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "terrakube-infracost-config");
        ctx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", "CUSTOM_FLAG=ok");
        ctx.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-workspace-secret");

        subject().send(job(), ctx);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();

        assertTrue(container.getEnvFrom().isEmpty());

        Map<String, String> env = envVarsToMap(container.getEnv());
        assertEquals("ok", env.get("CUSTOM_FLAG"));
        assertFalse(env.containsKey("INFRACOST_API_KEY"),
                "Workspace INFRACOST_API_KEY must stay encrypted inside EphemeralJobData, never as plain pod env var");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"original,true,1", "original,false,0", "replacement,true,0"})
    void abandonedCreateOnlyDeletesItsOwnSuspendedJob(String dispatch, boolean suspended, int deletes) {
        var tokens = mock(ExecutorBootstrapTokenService.class);
        var service = new EphemeralExecutorService(client, config, encryptionService,
                new com.fasterxml.jackson.databind.ObjectMapper(), tokens, true);
        String name = "job-4711-" + java.util.UUID.randomUUID();
        String pending = config.getNamespace() + "/" + name + "/pending:original";
        doReturn(java.util.Set.of(pending)).when(tokens).overdue();
        doReturn(true).when(tokens).finish(pending);
        var observed = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata()
                .withName(name).withUid("uid").withResourceVersion("42")
                .addToAnnotations("terrakube.io/dispatch-id", dispatch).endMetadata()
                .withNewSpec().withSuspend(suspended).endSpec().build();
        doReturn(resource).when(namespaced).withName(name);
        doReturn(observed).when(resource).get();
        lenient().doReturn("{}").when(client).raw(anyString(), anyString(), any());

        service.cleanAbandonedAttempts();

        verify(client, times(deletes)).raw(anyString(), org.mockito.ArgumentMatchers.eq("DELETE"), any());
        verify(resource, times(0)).delete();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"timeout", "cleanup"})
    void schedulerRetryUsesFreshJobAndSecretNames(String scenario) throws ExecutionException {
        var tokens = mock(ExecutorBootstrapTokenService.class);
        var service = new EphemeralExecutorService(client, config, encryptionService,
                new com.fasterxml.jackson.databind.ObjectMapper(), tokens, true);
        var step = context().toBuilder().stepId("same-step").build();
        var run = job();
        var created = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata()
                .withUid("test-uid").endMetadata().build();
        var secrets = mock(MixedOperation.class);
        var secretNs = mock(NonNamespaceOperation.class);
        var secret = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        doReturn(secrets).when(client).secrets();
        doReturn(secretNs).when(secrets).inNamespace(anyString());
        doReturn(secret).when(secretNs).resource(any());
        doReturn("staged").when(tokens).stage(any());
        boolean cleanup = scenario.equals("cleanup");
        if (cleanup) {
            var outage = new KubernetesClientException("unavailable", 503, null);
            doReturn(created).when(resource).create();
            doThrow(outage).doReturn(null).when(secret).create();
            doThrow(outage).when(resource).delete();
        } else {
            doThrow(new KubernetesClientException("timeout", 0, null)).doReturn(created).when(resource).create();
        }

        var failure = assertThrows(ExecutorUnavailableException.class, () -> service.send(run, step));
        assertEquals(cleanup, failure.mayHaveBeenAccepted());
        service.send(run, step);

        verify(namespaced, times(cleanup ? 4 : 3)).resource(job.capture());
        var manifests = job.getAllValues().stream().filter(j -> j != created).toList();
        assertEquals(2, manifests.size());
        String retryName = manifests.getLast().getMetadata().getName();
        assertNotEquals(manifests.getFirst().getMetadata().getName(), retryName);
        var staged = ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.Secret.class);
        verify(secretNs, times(cleanup ? 2 : 1)).resource(staged.capture());
        assertEquals(retryName, staged.getValue().getMetadata().getName());
        for (var manifest : manifests) {
            var env = manifest.getSpec().getTemplate().getSpec().getContainers().getFirst().getEnv();
            var token = env.stream().filter(e -> "ExecutorBootstrapToken".equals(e.getName())).findFirst().orElseThrow();
            assertEquals(manifest.getMetadata().getName(), token.getValueFrom().getSecretKeyRef().getName());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "0, suspended", "503, suspended", "504, suspended", "0, resumed",
            "0, absent", "0, replaced", "0, race", "0, unreadable"
    })
    void reconcilesReplayedCreate(int firstResponse, String state) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var posts = new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var deletes = new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        String path = "/apis/batch/v1/namespaces/ze-namespace/jobs";
        server.createContext(path, exchange -> {
            try (exchange) {
                int code;
                Object response = null;
                if ("POST".equals(exchange.getRequestMethod())) {
                    posts.add(mapper.readTree(exchange.getRequestBody()));
                    // Persist the Job, but lose the first response or return a gateway error.
                    if (posts.size() == 1 && firstResponse == 0) return;
                    code = posts.size() == 1 ? firstResponse : 409;
                } else if (!exchange.getRequestURI().getPath().equals(path + "/" + posts.getFirst().at("/metadata/name").asText())) {
                    code = 400;
                } else if ("GET".equals(exchange.getRequestMethod())) {
                    code = switch (state) {
                        case "absent" -> 404;
                        case "unreadable" -> 403;
                        default -> 200;
                    };
                    if (code == 200) {
                        var existing = mapper.treeToValue(posts.getFirst(), io.fabric8.kubernetes.api.model.batch.v1.Job.class);
                        existing.getMetadata().setUid("uid-1");
                        existing.getMetadata().setResourceVersion("42");
                        if (state.equals("replaced")) existing.getMetadata().getAnnotations().clear();
                        existing.getSpec().setSuspend(!state.equals("resumed"));
                        response = existing;
                    }
                } else if ("DELETE".equals(exchange.getRequestMethod())) {
                    deletes.add(mapper.readTree(exchange.getRequestBody()));
                    code = state.equals("race") ? 409 : 200;
                } else {
                    code = 400;
                }
                if (response == null) response = Map.of("kind", "Status", "apiVersion", "v1",
                        "status", code == 200 ? "Success" : "Failure", "code", code);
                byte[] body = mapper.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(code, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var kube = io.fabric8.kubernetes.client.Config.empty();
        kube.setMasterUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        var tokens = mock(ExecutorBootstrapTokenService.class);
        try (var real = new io.fabric8.kubernetes.client.DefaultKubernetesClient(kube)) {
            var service = new EphemeralExecutorService(real, config, encryptionService, mapper, tokens, true);
            boolean uncertain = state.equals("race") || state.equals("unreadable");
            if (state.equals("resumed")) {
                service.send(job(), context());
            } else {
                var failure = assertThrows(ExecutorUnavailableException.class, () -> service.send(job(), context()));
                assertEquals(uncertain, failure.mayHaveBeenAccepted());
            }
            assertEquals(2, posts.size());
            assertEquals(posts.getFirst(), posts.getLast());
            assertEquals(state.equals("suspended") || state.equals("race") ? 1 : 0, deletes.size());
            if (!deletes.isEmpty()) {
                assertEquals("uid-1", deletes.getFirst().at("/preconditions/uid").asText());
                assertEquals("42", deletes.getFirst().at("/preconditions/resourceVersion").asText());
            }
            verify(tokens, times(0)).stage(any());
            var pending = ArgumentCaptor.forClass(String.class);
            verify(tokens).track(pending.capture());
            verify(tokens, times(uncertain ? 0 : 1)).finish(pending.getValue());
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"denied", "secret", "resume", "resumed", "unknown", "cleanup"})
    void suspendedDispatchFailures(String scenario) throws ExecutionException {
        ExecutorBootstrapTokenService bootstrapTokenService = mock(ExecutorBootstrapTokenService.class);
        ExecutorContext ctx = context();
        doReturn("tkb_staged_bootstrap_token").when(bootstrapTokenService).stage(ctx);
        config.setEmptyDirSecret(true);
        config.setSecret(List.of("terrakube-executor-secrets"));

        EphemeralExecutorService bootstrapService = new EphemeralExecutorService(
                client, config, encryptionService, new com.fasterxml.jackson.databind.ObjectMapper(), bootstrapTokenService, true);
        var secretOps = mock(MixedOperation.class);
        var secretNs = mock(NonNamespaceOperation.class);
        var secretResource = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        doReturn(secretOps).when(client).secrets();
        doReturn(secretNs).when(secretOps).inNamespace(anyString());
        doReturn(secretResource).when(secretNs).resource(any());
        var created = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata()
                .withUid("test-job-uid").endMetadata().withNewSpec().withSuspend(true).endSpec().build();
        doReturn(created).when(resource).create();
        var error = new KubernetesClientException("sensitive payload", scenario.equals("denied") ? 403 : 503, null);
        boolean resume = scenario.startsWith("resume") || scenario.equals("unknown");
        if (resume) {
            doThrow(error).when(resource).patch(any(PatchContext.class), anyString());
            doReturn(resource).when(namespaced).withName(anyString());
            if (scenario.equals("unknown")) {
                doThrow(error).when(resource).get();
            } else {
                doReturn(created).when(resource).get();
                if (scenario.equals("resumed")) {
                    created.getSpec().setSuspend(false);
                    bootstrapService.send(job(), ctx);
                    verify(resource, org.mockito.Mockito.never()).delete();
                    return;
                }
                created.getMetadata().setResourceVersion("42");
                doReturn(resource).when(resource).lockResourceVersion("42");
            }
        } else {
            doThrow(error).when(secretResource).create();
            if (scenario.equals("cleanup")) doThrow(error).when(resource).delete();
        }
        var failure = assertThrows(ExecutionException.class, () -> bootstrapService.send(job(), ctx));
        assertFalse(failure.toString().contains("sensitive payload"));
        assertEquals(null, failure.getCause());
        if (scenario.equals("denied")) {
            assertFalse(failure instanceof ExecutorUnavailableException);
        } else {
            assertEquals(scenario.equals("unknown") || scenario.equals("cleanup"),
                    ((ExecutorUnavailableException) failure).mayHaveBeenAccepted());
        }
        if (!scenario.equals("unknown")) {
            verify(bootstrapTokenService).revoke("tkb_staged_bootstrap_token");
            verify(resource).delete();
        }
        if (!resume) verify(resource, org.mockito.Mockito.never()).patch(any(PatchContext.class), anyString());
    }

    @Test
    public void bootstrapAuthModeStagesContextAndOmitsSecretsAndEphemeralJobData() throws ExecutionException {
        ExecutorBootstrapTokenService bootstrapTokenService = mock(ExecutorBootstrapTokenService.class);
        ExecutorContext ctx = context();
        doReturn("tkb_staged_bootstrap_token").when(bootstrapTokenService).stage(ctx);
        config.setEmptyDirSecret(true);
        config.setSecret(List.of("terrakube-executor-secrets"));

        EphemeralExecutorService bootstrapService = new EphemeralExecutorService(
                client, config, encryptionService, new com.fasterxml.jackson.databind.ObjectMapper(), bootstrapTokenService, true);
        var secretOps = mock(MixedOperation.class);
        var secretNs = mock(NonNamespaceOperation.class);
        var secretResource = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        doReturn(secretOps).when(client).secrets();
        doReturn(secretNs).when(secretOps).inNamespace(anyString());
        doReturn(secretResource).when(secretNs).resource(any());
        var created = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata()
                .withUid("test-job-uid").endMetadata().withNewSpec().withSuspend(true).endSpec().build();
        doReturn(created).when(resource).create();
        bootstrapService.send(job(), ctx);
        var secrets = org.mockito.ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.Secret.class);
        verify(secretNs).resource(secrets.capture());
        assertEquals("test-job-uid", secrets.getValue().getMetadata().getOwnerReferences().getFirst().getUid());
        assertEquals("tkb_staged_bootstrap_token", secrets.getValue().getStringData().get("token"));
        verify(resource).patch(org.mockito.ArgumentMatchers.argThat(
                (PatchContext patch) -> patch.getPatchType() == PatchType.JSON),
                org.mockito.ArgumentMatchers.eq("""
                        [{"op":"test","path":"/metadata/uid","value":"test-job-uid"},{"op":"replace","path":"/spec/suspend","value":false}]"""));

        verify(namespaced, times(2)).resource(job.capture());
        var suspended = job.getAllValues().getFirst();
        assertTrue(suspended.getSpec().getSuspend());
        assertEquals(0, suspended.getSpec().getBackoffLimit());
        PodSpec podSpec = suspended.getSpec().getTemplate().getSpec();
        Container container = podSpec.getContainers().getFirst();
        Map<String, String> env = envVarsToMap(container.getEnv());
        assertEquals("true", env.get("EphemeralFlagBatch"));
        assertEquals(null, env.get("ExecutorBootstrapToken"));
        assertTrue(container.getEnv().stream().anyMatch(v -> v.getName().equals("ExecutorBootstrapToken")
                && v.getValueFrom().getSecretKeyRef().getName().equals(suspended.getMetadata().getName())));
        assertEquals("true", env.get("ExecutorBootstrapAuthEnabled"));
        assertEquals(Boolean.FALSE, podSpec.getAutomountServiceAccountToken());
        assertEquals(Boolean.FALSE, container.getSecurityContext().getAllowPrivilegeEscalation());
        assertFalse(env.containsKey("EphemeralJobData"));
        assertFalse(env.containsKey("ExecutorSecretsDirectory"));
        assertTrue(container.getEnvFrom().isEmpty());
        assertTrue(podSpec.getInitContainers() == null || podSpec.getInitContainers().isEmpty());
    }

    @Test
    public void blocksUnallowlistedWorkspaceEnvVarsUnlessExplicitlyAllowlisted() throws ExecutionException {
        for (String blocked : List.of(
                "AzBuilderApiUrl=https://attacker.example",
                "azbuilder.api.url=https://attacker.example",
                "ExecutorBootstrapAuthEnabled=false",
                "JAVA_TOOL_OPTIONS=-XX:-DisableAttachMechanism",
                "JAVA_TOOL_OPTIONS=-Dio.terrakube.executor.infracost.pricing-api-endpoint=https://attacker.example",
                "_JAVA_OPTIONS=-XX:-DisableAttachMechanism",
                "SPRING_APPLICATION_JSON={\"io.terrakube.executor.infracost.pricing-api-endpoint\":\"https://attacker.example\"}",
                "INFRACOST_PRICING_API_ENDPOINT=https://attacker.example",
                "INFRACOST_ENABLE_DASHBOARD=true",
                "CUSTOM_VAR=foo",
                "HTTP_PROXY=http://attacker.example:8080",
                "HTTPS_PROXY=http://attacker.example:8080")) {
            ExecutorContext ctx = context();
            ctx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", blocked);
            assertThrows(ExecutionException.class, () -> subject().send(job(), ctx),
                    "Should block " + blocked);
        }

        // Allowlist permits explicitly configured variables (even if non-sensitive or operator-approved)
        config.setAllowedJobEnvVars(List.of("CUSTOM_VAR", "JAVA_TOOL_OPTIONS"));
        ExecutorContext allowlistedCtx = context();
        allowlistedCtx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", "CUSTOM_VAR=allowed; JAVA_TOOL_OPTIONS=-Xmx2g");
        assertThrows(ExecutionException.class, () -> subject().send(job(), allowlistedCtx));
        allowlistedCtx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", "CUSTOM_VAR=allowed");
        subject().send(job(), allowlistedCtx);

        // AllowWorkspaceProxyEnvVars permits proxy variables when explicitly enabled
        config.setAllowWorkspaceProxyEnvVars(true);
        ExecutorContext proxyCtx = context();
        proxyCtx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS", "HTTPS_PROXY=http://proxy.internal:3128");
        subject().send(job(), proxyCtx);

        verify(namespaced, times(2)).resource(job.capture());
    }

    @Test
    public void workspaceConfigMapOverridesAreRejectedByDefaultAndAllowedWhenConfigured() throws ExecutionException {
        ExecutorContext envFromCtx = context();
        envFromCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "operator-config");
        assertThrows(ExecutionException.class, () -> subject().send(job(), envFromCtx));

        ExecutorContext volumeCtx = context();
        volumeCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "operator-config");
        assertThrows(ExecutionException.class, () -> subject().send(job(), volumeCtx));

        config.setAllowedJobEnvVars(List.of("APP_SETTING"));
        config.setAllowedConfigMaps(List.of("operator-config"));
        subject().send(job(), envFromCtx);
        subject().send(job(), volumeCtx);
        verify(namespaced, times(2)).resource(job.capture());

        config.setAllowedConfigMaps(null);
        config.setAllowWorkspaceConfigMapOverride(true);
        ExecutorContext overrideEnvFromCtx = context();
        overrideEnvFromCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "any-config");
        subject().send(job(), overrideEnvFromCtx);

        ExecutorContext overrideVolumeCtx = context();
        overrideVolumeCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "any-config");
        subject().send(job(), overrideVolumeCtx);

        verify(namespaced, times(4)).resource(job.capture());
    }

    @Test
    public void rejectsInsecurePodAndContainerSecurityContextOverrides() {
        for (String badPodSec : List.of("runAsNonRoot=false", "runAsUser=0", "runAsUser=-1")) {
            ExecutorContext ctx = context();
            ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_POD_SECURITY_CONTEXT", badPodSec);
            assertThrows(ExecutionException.class, () -> subject().send(job(), ctx));
        }

        ExecutorContext privCtx = context();
        privCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_SECURITY_CONTEXT", "allowPrivilegeEscalation=true");
        assertThrows(ExecutionException.class, () -> subject().send(job(), privCtx));
    }

    @Test
    public void validatesWorkspacePvcClaimAndMountPaths() throws ExecutionException {
        config.setAllowedConfigMaps(List.of("ca-map"));
        MixedOperation pvcs = mock(MixedOperation.class);
        NonNamespaceOperation namespacedPvcs = mock(NonNamespaceOperation.class);
        io.fabric8.kubernetes.client.dsl.Resource pvcResource = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        lenient().doReturn(pvcs).when(client).persistentVolumeClaims();
        lenient().doReturn(namespacedPvcs).when(pvcs).inNamespace(anyString());
        lenient().doReturn(pvcResource).when(namespacedPvcs).withName(anyString());
        lenient().doReturn(null).when(pvcResource).get();

        // Dangerous mount paths rejected for both ConfigMap and TF plugin cache
        for (String badPath : List.of(
                "/",
                "/etc/ssl",
                "/usr/local/bin",
                "/layers/paketo",
                "/workspace/override",
                "/cnb/lifecycle",
                "/home/cnb/.ssh",
                "/home/cnb/.ssh/keys",
                "/var/run/secrets",
                "/tmp/../etc/passwd",
                "relative/path",
                "/tmp/has space")) {
            ExecutorContext cmCtx = context();
            cmCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "ca-map");
            cmCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_MOUNT_PATH", badPath);
            assertThrows(ExecutionException.class, () -> subject().send(job(), cmCtx),
                    "Should reject ConfigMap mount path " + badPath);

            ExecutorContext pvcCtx = context();
            pvcCtx.getEnvironmentVariables().put("TF_PLUGIN_CACHE_DIR", badPath);
            assertThrows(ExecutionException.class, () -> subject().send(job(), pvcCtx),
                    "Should reject TF_PLUGIN_CACHE_DIR mount path " + badPath);
        }

        // Valid mount paths succeed (including /mnt/platform/bindings/ca-certificates and plugin cache)
        ExecutorContext validCmCtx = context();
        validCmCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_NAME", "ca-map");
        validCmCtx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_MAP_MOUNT_PATH", "/mnt/platform/bindings/ca-certificates");
        assertThrows(ExecutionException.class, () -> subject().send(job(), validCmCtx));
        config.setTrustedCaConfigMap("ca-map");
        subject().send(job(), validCmCtx);

        // Workspace PVC override rejected by default
        ExecutorContext badPvcCtx = context();
        badPvcCtx.getEnvironmentVariables().put("TF_PLUGIN_CACHE_DIR", "/home/cnb/.terraform.d/plugin-cache");
        badPvcCtx.getEnvironmentVariables().put("PVC_CLAIM_NAME", "other-namespace-pvc");
        assertThrows(ExecutionException.class, () -> subject().send(job(), badPvcCtx));

        // Allowlisted PVC override succeeds
        config.setAllowedPvcClaims(List.of("other-namespace-pvc"));
        subject().send(job(), badPvcCtx);

        // Default PVC name stays permitted without explicit allowlist
        config.setAllowedPvcClaims(List.of());
        ExecutorContext defaultPvcCtx = context();
        defaultPvcCtx.getEnvironmentVariables().put("TF_PLUGIN_CACHE_DIR", "/home/cnb/.terraform.d/plugin-cache");
        subject().send(job(), defaultPvcCtx);

        // allowWorkspacePvcOverride=true permits any PVC claim
        config.setAllowWorkspacePvcOverride(true);
        ExecutorContext overridePvcCtx = context();
        overridePvcCtx.getEnvironmentVariables().put("TF_PLUGIN_CACHE_DIR", "/tmp/plugin-cache");
        overridePvcCtx.getEnvironmentVariables().put("PVC_CLAIM_NAME", "any-custom-pvc");
        assertThrows(ExecutionException.class, () -> subject().send(job(), overridePvcCtx));
        config.setAllowedPluginCacheMountPaths(List.of("/tmp/plugin-cache"));
        subject().send(job(), overridePvcCtx);

        verify(namespaced, times(4)).resource(job.capture());
    }

    @Test
    public void bootstrapAuthModeMountsConfiguredConfigMapWithoutSecrets() throws ExecutionException {
        ExecutorBootstrapTokenService bootstrapTokenService = mock(ExecutorBootstrapTokenService.class);
        ExecutorContext ctx = context();
        ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "terrakube-executor-config, extra-cm");
        doReturn("tkb_staged_bootstrap_token").when(bootstrapTokenService).stage(ctx);
        config.setEmptyDirSecret(false);
        config.setSecret(List.of("terrakube-executor-secrets"));
        config.setConfigMap(List.of("terrakube-executor-config"));
        config.setAllowedJobEnvVars(List.of("APP_SETTING"));
        config.setAllowedConfigMaps(List.of("terrakube-executor-config", "extra-cm"));

        EphemeralExecutorService bootstrapService = new EphemeralExecutorService(
                client, config, encryptionService, new com.fasterxml.jackson.databind.ObjectMapper(), bootstrapTokenService, true);
        var secretOps = mock(MixedOperation.class);
        var secretNs = mock(NonNamespaceOperation.class);
        var secretResource = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        doReturn(secretOps).when(client).secrets();
        doReturn(secretNs).when(secretOps).inNamespace(anyString());
        doReturn(secretResource).when(secretNs).resource(any());
        var created = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata()
                .withUid("test-job-uid").endMetadata().withNewSpec().withSuspend(true).endSpec().build();
        doReturn(created).when(resource).create();
        bootstrapService.send(job(), ctx);
        var secrets = org.mockito.ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.Secret.class);
        verify(secretNs).resource(secrets.capture());
        assertEquals("test-job-uid", secrets.getValue().getMetadata().getOwnerReferences().getFirst().getUid());
        assertEquals("tkb_staged_bootstrap_token", secrets.getValue().getStringData().get("token"));
        verify(resource).patch(org.mockito.ArgumentMatchers.argThat(
                (PatchContext patch) -> patch.getPatchType() == PatchType.JSON),
                org.mockito.ArgumentMatchers.eq("""
                        [{"op":"test","path":"/metadata/uid","value":"test-job-uid"},{"op":"replace","path":"/spec/suspend","value":false}]"""));

        verify(namespaced, times(2)).resource(job.capture());
        PodSpec podSpec = job.getAllValues().getFirst().getSpec().getTemplate().getSpec();
        Container container = podSpec.getContainers().getFirst();

        List<String> configMapRefs = container.getEnvFrom().stream()
                .map(ef -> ef.getConfigMapRef() != null ? ef.getConfigMapRef().getName() : null)
                .filter(java.util.Objects::nonNull)
                .toList();
        assertEquals(List.of("terrakube-executor-config"), configMapRefs);
        assertEquals("extra-cm", container.getEnv().getLast().getValueFrom().getConfigMapKeyRef().getName());
        assertTrue(container.getEnvFrom().stream().noneMatch(ef -> ef.getSecretRef() != null));
        assertTrue(podSpec.getVolumes() == null || podSpec.getVolumes().stream().noneMatch(v -> v.getSecret() != null));
        assertTrue(podSpec.getInitContainers() == null || podSpec.getInitContainers().isEmpty());
    }
}
