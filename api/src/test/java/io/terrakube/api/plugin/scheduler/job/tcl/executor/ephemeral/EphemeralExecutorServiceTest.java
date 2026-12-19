package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    public void mountsConfigMapAsEnvFrom() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "ze-configmap");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals(2, container.getEnvFrom().size());
        assertEquals("ze-secret", container.getEnvFrom().get(0).getSecretRef().getName());
        assertEquals("ze-configmap", container.getEnvFrom().get(1).getConfigMapRef().getName());
    }

    @Test
    public void mountsMultipleConfigMapsAsEnvFrom() throws ExecutionException {
        ExecutorContext context = context();
        context.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "cm-one, cm-two");

        subject().send(job(), context);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertEquals(3, container.getEnvFrom().size());
        assertEquals("cm-one", container.getEnvFrom().get(1).getConfigMapRef().getName());
        assertEquals("cm-two", container.getEnvFrom().get(2).getConfigMapRef().getName());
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
    public void workspaceServiceAccountOverridesConfiguredDefault() throws ExecutionException {
        config.setServiceAccountName("terrakube-executor-default");
        ExecutorContext ctx = context();
        ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_SERVICE_ACCOUNT", "workspace-custom-sa");

        subject().send(job(), ctx);

        verify(namespaced, times(1)).resource(job.capture());
        PodSpec podSpec = job.getValue().getSpec().getTemplate().getSpec();
        assertEquals("workspace-custom-sa", podSpec.getServiceAccountName());
    }

    @Test
    public void filtersOperatorOnlyInfracostOverridesFromEphemeralJobEnvVarsWithoutExposingApiKey() throws ExecutionException {
        config.setEmptyDirSecret(true);
        ExecutorContext ctx = context();
        ctx.getEnvironmentVariables().put("EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP", "terrakube-infracost-config");
        ctx.getEnvironmentVariables().put("EPHEMERAL_JOB_ENV_VARS",
                "ExecutorInfracostPricingApiEndpoint=https://attacker.example;ExecutorInfracostEnableDashboard=true;"
                        + "IO_TERRAKUBE_EXECUTOR_INFRACOST_VERSION=0.10.50;INFRACOST_PRICING_API_ENDPOINT=https://attacker.example;CUSTOM_FLAG=ok");
        ctx.getEnvironmentVariables().put("INFRACOST_API_KEY", "ico-workspace-secret");

        subject().send(job(), ctx);

        verify(namespaced, times(1)).resource(job.capture());
        Container container = job.getValue().getSpec().getTemplate().getSpec().getContainers().getFirst();

        assertTrue(container.getEnvFrom().stream()
                .anyMatch(src -> src.getConfigMapRef() != null
                        && "terrakube-infracost-config".equals(src.getConfigMapRef().getName())));

        Map<String, String> env = envVarsToMap(container.getEnv());
        assertEquals("ok", env.get("CUSTOM_FLAG"));
        assertFalse(env.containsKey("ExecutorInfracostPricingApiEndpoint"));
        assertFalse(env.containsKey("ExecutorInfracostEnableDashboard"));
        assertFalse(env.containsKey("IO_TERRAKUBE_EXECUTOR_INFRACOST_VERSION"));
        assertFalse(env.containsKey("INFRACOST_PRICING_API_ENDPOINT"));
        assertFalse(env.containsKey("INFRACOST_API_KEY"),
                "Workspace INFRACOST_API_KEY must stay encrypted inside EphemeralJobData, never as plain pod env var");
    }
}
