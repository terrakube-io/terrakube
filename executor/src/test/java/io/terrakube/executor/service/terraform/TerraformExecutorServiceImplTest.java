package io.terrakube.executor.service.terraform;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.executor.configuration.ExecutorFlagsProperties;
import io.terrakube.executor.configuration.StructuredOutputProperties;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.service.artifact.ArtifactPackagingService;
import io.terrakube.executor.service.artifact.ArtifactRestoreService;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.executor.ExecutorJobResult;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.ProcessLogs;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.scripts.ScriptEngineService;
import io.terrakube.executor.service.terraform.cache.BinaryArchiveLocator;
import io.terrakube.executor.service.terraform.cache.BinaryCacheRecoveryException;
import io.terrakube.executor.service.terraform.cache.BinaryCacheRecoveryService;
import io.terrakube.executor.service.terraform.structured.StructuredOutputPersistenceQueue;
import io.terrakube.terraform.TerraformClient;
import io.terrakube.terraform.TerraformDownloader;
import io.terrakube.terraform.TerraformProcessData;
import io.terrakube.executor.service.logs.ExecutorLogsProperties;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerraformExecutorServiceImplTest {

    @TempDir
    Path tempDir;

    private final TerraformClient terraformClient = Mockito.mock(TerraformClient.class);
    private final TerraformState terraformState = Mockito.mock(TerraformState.class);
    private final ScriptEngineService scriptEngineService = Mockito.mock(ScriptEngineService.class);
    private final ProcessLogs logsService = Mockito.mock(ProcessLogs.class);
    private final PlanStructuredOutputService planStructuredOutputService = Mockito.mock(PlanStructuredOutputService.class);
    private final ApplyStructuredOutputService applyStructuredOutputService = Mockito.mock(ApplyStructuredOutputService.class);
    private final TerraformOutputsService terraformOutputsService = Mockito.mock(TerraformOutputsService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final StructuredOutputPersistenceQueue structuredOutputPersistenceQueue = Mockito.mock(StructuredOutputPersistenceQueue.class);
    private final ExecutorFlagsProperties executorFlagsProperties = new ExecutorFlagsProperties();
    private final StructuredOutputProperties structuredOutputProperties = new StructuredOutputProperties();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final BinaryCacheRecoveryService binaryCacheRecoveryService = Mockito.mock(BinaryCacheRecoveryService.class);

    private TerraformExecutorServiceImpl subject() {
        when(terraformState.getBackendStateFile(anyString(), anyString(), any(File.class), anyString())).thenReturn("backend.tfvars");
        when(terraformState.getBackendStateFile(anyString(), anyString(), any(), any(), any(File.class), anyString())).thenCallRealMethod();
        when(structuredOutputPersistenceQueue.awaitDrain(any())).thenReturn(true);
        when(planStructuredOutputService.publishFinalPlanSynchronous(any(), any(), any(), any())).thenReturn("ACKED");
        when(planStructuredOutputService.publishFinalPlanSynchronous(any(), any(), anyLong(), any(), any())).thenReturn("ACKED");
        when(planStructuredOutputService.publishFinalPlanSnapshotSynchronous(any(), any(), any(), any(), any())).thenReturn("ACKED");
        when(planStructuredOutputService.publishFinalPlanSnapshotSynchronous(any(), any(), any(), anyLong(), any(), any())).thenReturn("ACKED");
        when(applyStructuredOutputService.publishFinalApplySynchronous(any(), any(), any(), any(), any())).thenReturn("ACKED");
        when(applyStructuredOutputService.publishFinalApplySynchronous(any(), any(), any(), anyLong(), any(), any())).thenReturn("ACKED");
        structuredOutputProperties.setDrainTimeoutMs(1000);
        Mockito.doCallRealMethod().when(applyStructuredOutputService).finalizeResourceStatuses(any(), anyBoolean(), anyBoolean());

        return new TerraformExecutorServiceImpl(
                terraformClient,
                terraformState,
                scriptEngineService,
                logsService,
                planStructuredOutputService,
                applyStructuredOutputService,
                terraformOutputsService,
                objectMapper,
                false,
                1,
                structuredOutputPersistenceQueue,
                executorFlagsProperties,
                structuredOutputProperties,
                meterRegistry,
                binaryCacheRecoveryService);
    }

    private TerraformExecutorServiceImpl subjectSpy() {
        TerraformExecutorServiceImpl spied = spy(subject());
        TerraformClient defaultJsonApplyClient = mock(TerraformClient.class);
        try {
            when(defaultJsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                    .thenAnswer(invocation -> terraformClient.apply(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        doReturn(defaultJsonApplyClient).when(spied).buildJsonEnabledApplyClient();
        return spied;
    }

    private TerraformJob createJob() {
        TerraformJob terraformJob = new TerraformJob();
        terraformJob.setJobId("42");
        terraformJob.setStepId("1");
        terraformJob.setOrganizationId("org");
        terraformJob.setWorkspaceId("workspace");
        terraformJob.setTerraformVersion("1.9.0");
        terraformJob.setBranch("remote-content");
        terraformJob.setFolder("/");
        terraformJob.setVcsType("GIT");
        terraformJob.setShowHeader(true);
        terraformJob.setEnvironmentVariables(new HashMap<>());
        terraformJob.setVariables(new HashMap<>());
        return terraformJob;
    }

    @Test
    void disabledDynamicCredentialsPreserveExistingCredentialPaths() {
        var job = createJob();
        job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_AWS", "false");
        job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_GCP", " FALSE ");
        job.getEnvironmentVariables().put("AWS_WEB_IDENTITY_TOKEN_FILE", "/existing/aws-token");
        job.getEnvironmentVariables().put("GOOGLE_APPLICATION_CREDENTIALS", "/existing/gcp-credentials");
        var result = subject().loadTempEnvironmentVariables(tempDir.toFile(), tempDir.toFile(), job);
        assertEquals("/existing/aws-token", result.get("AWS_WEB_IDENTITY_TOKEN_FILE"));
        assertEquals("/existing/gcp-credentials", result.get("GOOGLE_APPLICATION_CREDENTIALS"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"true", " TRUE ", "1", "", "yes", "0"})
    void enabledDynamicCredentialsUseTheWorkspaceCredentialFiles(String value) {
        var job = createJob();
        job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_AWS", value);
        job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_GCP", value);
        var result = subject().loadTempEnvironmentVariables(tempDir.toFile(), tempDir.toFile(), job);
        assertEquals(tempDir.resolve("terrakube_config_dynamic_credentials_aws.txt").toString(),
                result.get("AWS_WEB_IDENTITY_TOKEN_FILE"));
        assertEquals(tempDir.resolve("terrakube_config_dynamic_credentials.json").toString(),
                result.get("GOOGLE_APPLICATION_CREDENTIALS"));
    }

    @Test
    void planStopsWhenTerraformInitFails() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(
                any(TerraformProcessData.class),
                any(Consumer.class),
                any())).thenReturn(CompletableFuture.completedFuture(false));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        org.junit.jupiter.api.Assertions.assertNull(terraformJob.getExecutionDurationMs());
        verify(terraformClient, never()).planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any());
    }

    @Test
    void sshPrivateKeyExistsOnlyForInitAndNotPlan() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();
        terraformJob.stageInitSshPrivateKey("module-private-key");
        AtomicReference<Path> keyPath = new AtomicReference<>();

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        when(binaryCacheRecoveryService.resolve("1.9.0", false)).thenReturn(
                new BinaryCacheRecoveryService.Resolution(new File(tempDir.toFile(), "terraform"), true, "local"));
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    File key = invocation.<TerraformProcessData>getArgument(0).getSshFile();
                    assertNotNull(key);
                    keyPath.set(key.toPath());
                    assertFalse(key.toPath().startsWith(tempDir));
                    assertEquals("module-private-key\n", Files.readString(key.toPath()));
                    return CompletableFuture.completedFuture(true);
                });
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    assertNull(invocation.<TerraformProcessData>getArgument(0).getSshFile());
                    return CompletableFuture.completedFuture(0);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertNotNull(keyPath.get());
        assertFalse(Files.exists(keyPath.get()));
        assertNull(terraformJob.takeInitSshPrivateKey());
    }

    @Test
    void planInjectsBackendEnvironmentVariablesIntoProcessDataAndJob() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        Map<String, String> backendEnv = Map.of(
                "TF_HTTP_USERNAME", "terraform",
                "TF_HTTP_PASSWORD", "secret-scoped-token"
        );
        when(terraformState.getBackendEnvironmentVariables(
                terraformJob.getOrganizationId(),
                terraformJob.getWorkspaceId(),
                terraformJob.getJobId(),
                terraformJob.getStepId())).thenReturn(backendEnv);

        when(terraformClient.init(
                any(TerraformProcessData.class),
                any(Consumer.class),
                any())).thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals("terraform", terraformJob.getEnvironmentVariables().get("TF_HTTP_USERNAME"));
        assertEquals("secret-scoped-token", terraformJob.getEnvironmentVariables().get("TF_HTTP_PASSWORD"));
        verify(terraformClient).init(
                argThat(data -> "terraform".equals(data.getTerraformEnvironmentVariables().get("TF_HTTP_USERNAME"))
                        && "secret-scoped-token".equals(data.getTerraformEnvironmentVariables().get("TF_HTTP_PASSWORD"))),
                any(), any());
    }

    @Test
    void planLeavesOutBackendConfigArgumentsWhenTheBackendRejectsThem() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        when(terraformState.rejectsBackendConfigArguments()).thenReturn(true);
        String original = "-upgrade -backend-config=cfg.hcl -backend-config=role_arn=arn:secret";
        terraformJob.getEnvironmentVariables().put("TF_CLI_ARGS_init", original);
        terraformJob.getEnvironmentVariables().put("TF_CLI_ARGS_plan", "-backend-config=kept-on-plan");

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(terraformClient).init(
                argThat(data -> "-upgrade".equals(data.getTerraformEnvironmentVariables().get("TF_CLI_ARGS_init"))
                        && "-backend-config=kept-on-plan".equals(data.getTerraformEnvironmentVariables().get("TF_CLI_ARGS_plan"))),
                any(), any());
        // the job keeps what the user set
        assertEquals(original, terraformJob.getEnvironmentVariables().get("TF_CLI_ARGS_init"));
    }

    @Test
    void planDropsTheInitArgumentsVariableWhenOnlyBackendConfigWasInIt() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        when(terraformState.rejectsBackendConfigArguments()).thenReturn(true);
        terraformJob.getEnvironmentVariables().put("TF_CLI_ARGS_init", "-backend-config=cfg.hcl");

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(terraformClient).init(
                argThat(data -> !data.getTerraformEnvironmentVariables().containsKey("TF_CLI_ARGS_init")),
                any(), any());
    }

    @Test
    void planKeepsBackendConfigArgumentsWhenTheBackendAcceptsThem() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        String original = "-upgrade -backend-config=cfg.hcl";
        terraformJob.getEnvironmentVariables().put("TF_CLI_ARGS_init", original);

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(terraformClient).init(
                argThat(data -> original.equals(data.getTerraformEnvironmentVariables().get("TF_CLI_ARGS_init"))),
                any(), any());
    }

    @Test
    void planResolvesVersionConstraintBeforeBuildingTerraformProcesses() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTerraformVersion(" >= 1.3.0 ");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion(" >= 1.3.0 ")).thenReturn("1.16.4");
        when(terraformClient.init(
                any(TerraformProcessData.class),
                any(Consumer.class),
                any())).thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        // terraform-client gates -json on this exact string; a constraint compares below 0.15.2
        assertEquals("1.16.4", terraformJob.getTerraformVersion());
        verify(terraformClient).init(
                argThat(processData -> "1.16.4".equals(processData.getTerraformVersion())),
                any(Consumer.class),
                any());
        verify(terraformState).getBackendStateFile(anyString(), anyString(), any(File.class), eq("1.16.4"));
    }

    @Test
    void resolvesTofuVersionConstraintWithTheTofuReleaseList() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);
        terraformJob.setTerraformVersion("~> 1.9");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTofuVersion("~> 1.9")).thenReturn("1.10.6");

        subject.resolveTerraformVersion(terraformJob);

        assertEquals("1.10.6", terraformJob.getTerraformVersion());
        verify(downloader, never()).resolveTerraformVersion(anyString());
    }

    @Test
    void anExactTofuVersionStaysAsItIsWhenTheReleaseListPrefixesIt() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        JobVersionPinner pinner = Mockito.mock(JobVersionPinner.class);
        subject.setJobVersionPinner(pinner);
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);
        terraformJob.setTerraformVersion("1.12.5");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        // The OpenTofu release list names versions with a "v" prefix
        when(downloader.resolveTofuVersion("1.12.5")).thenReturn("v1.12.5");

        subject.resolveTerraformVersion(terraformJob);

        // BashEngine would otherwise put tofu/vv1.12.5 on the PATH of scripts
        assertEquals("1.12.5", terraformJob.getTerraformVersion());
        verify(pinner, never()).pin(anyString(), anyString(), anyString());
    }

    @Test
    void pinsATofuConstraintAsAPlainVersionNumber() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        JobVersionPinner pinner = Mockito.mock(JobVersionPinner.class);
        subject.setJobVersionPinner(pinner);
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);
        terraformJob.setTerraformVersion("~> 1.12");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        // The OpenTofu release list names versions with a "v" prefix
        when(downloader.resolveTofuVersion("~> 1.12")).thenReturn("v1.12.5");

        subject.resolveTerraformVersion(terraformJob);

        // The API answers 400 to anything but a plain version number
        assertEquals("1.12.5", terraformJob.getTerraformVersion());
        verify(pinner).pin("org", "42", "1.12.5");
    }

    @Test
    void pinsTheVersionAConstraintResolvedToOnTheJob() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        JobVersionPinner pinner = Mockito.mock(JobVersionPinner.class);
        subject.setJobVersionPinner(pinner);
        TerraformJob terraformJob = createJob();
        terraformJob.setTerraformVersion(">= 1.3.0");
        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion(">= 1.3.0")).thenReturn("1.16.5");

        subject.resolveTerraformVersion(terraformJob);

        verify(pinner).pin("org", "42", "1.16.5");
    }

    @Test
    void doesNotPinAnExactVersionOrOneThatCouldNotBeResolved() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        JobVersionPinner pinner = Mockito.mock(JobVersionPinner.class);
        subject.setJobVersionPinner(pinner);
        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);

        TerraformJob exact = createJob();
        exact.setTerraformVersion("1.9.0");
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        subject.resolveTerraformVersion(exact);

        TerraformJob unresolvable = createJob();
        unresolvable.setTerraformVersion(">= 99.0.0");
        when(downloader.resolveTerraformVersion(">= 99.0.0")).thenThrow(new IllegalArgumentException("no match"));
        subject.resolveTerraformVersion(unresolvable);

        verify(pinner, never()).pin(anyString(), anyString(), anyString());
    }

    /**
     * Plan resolves ">= 1.3.0" while 1.16.5 is the newest release; a newer release then appears and the
     * job is approved. The apply step is dispatched by the API with the pinned version, so it never asks the
     * release list to resolve the constraint again and cannot land on 1.16.6.
     */
    @Test
    void aJobKeepsItsOriginalVersionAcrossStepsWhenANewerReleaseAppearsBetweenThem() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        String[] newestRelease = {"1.16.5"};
        when(downloader.resolveTerraformVersion(anyString())).thenAnswer(invocation -> {
            String requested = invocation.getArgument(0);
            return requested.startsWith(">=") ? newestRelease[0] : requested;
        });
        // Stands in for the API: the first pin is kept, and it is what later steps are dispatched with.
        String[] pinnedOnJob = {null};
        JobVersionPinner api = new JobVersionPinner(null, null, "http://api.invalid") {
            @Override
            public boolean pin(String organizationId, String jobId, String version) {
                if (pinnedOnJob[0] == null) {
                    pinnedOnJob[0] = version;
                }
                return true;
            }
        };
        subject.setJobVersionPinner(api);

        TerraformJob planStep = createJob();
        planStep.setTerraformVersion(">= 1.3.0");
        subject.resolveTerraformVersion(planStep);
        assertEquals("1.16.5", planStep.getTerraformVersion());

        newestRelease[0] = "1.16.6"; // a new release lands while the job awaits approval

        TerraformJob applyStep = createJob();
        applyStep.setTerraformVersion(pinnedOnJob[0] != null ? pinnedOnJob[0] : ">= 1.3.0");
        subject.resolveTerraformVersion(applyStep);

        assertEquals("1.16.5", applyStep.getTerraformVersion());

        // A new job on the same workspace picks up the newer release.
        TerraformJob nextJob = createJob();
        nextJob.setTerraformVersion(">= 1.3.0");
        subject.resolveTerraformVersion(nextJob);
        assertEquals("1.16.6", nextJob.getTerraformVersion());
    }

    @Test
    void keepsTheRequestedVersionWhenResolutionFails() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTerraformVersion(">= 99.0.0");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion(">= 99.0.0")).thenThrow(new IllegalArgumentException("no match"));

        subject.resolveTerraformVersion(terraformJob);

        assertEquals(">= 99.0.0", terraformJob.getTerraformVersion());
    }

    @Test
    void planFailsWithAnActionableMessageWhenTheTofuReleaseListCannotBeFetched() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);

        // What terraform-client's TerraformDownloader constructor throws after a failed (e.g. 403) fetch.
        when(terraformClient.createTerraformDownloader()).thenThrow(
                new NullPointerException("Cannot invoke \"java.util.List.size()\" because \"this.tofuReleases\" is null"));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        assertTrue(outputOf(result).contains("Could not fetch the OpenTofu releases list from "
                + TerraformDownloader.TOFU_RELEASES_URL), outputOf(result));
        assertTrue(outputOf(result).contains("GitHub may be rate limiting"), outputOf(result));
        assertTrue(outputOf(result).contains("CustomTofuReleasesUrl"), outputOf(result));
        verify(terraformClient, never()).init(any(TerraformProcessData.class), any(Consumer.class), any());
    }

    @Test
    void jsonClientsKeepTheConfiguredReleasesUrlsAndDownloadTimeouts() {
        TerraformExecutorServiceImpl subject = subject();
        when(terraformClient.getTerraformReleasesUrl()).thenReturn("https://mirror.example/terraform/index.json");
        when(terraformClient.getTofuReleasesUrl()).thenReturn("https://mirror.example/tofu/index.json");
        when(terraformClient.getDownloadResponseTimeout()).thenReturn(Duration.ofSeconds(30));
        when(terraformClient.getReleasesDownloadTimeout()).thenReturn(Duration.ofMinutes(1));
        when(terraformClient.getBinaryDownloadTimeout()).thenReturn(Duration.ofMinutes(5));

        for (TerraformClient client : List.of(subject.buildJsonEnabledPlanClient(),
                subject.buildJsonEnabledApplyClient(), subject.buildJsonEnabledDestroyClient())) {
            assertEquals("https://mirror.example/terraform/index.json", client.getTerraformReleasesUrl());
            assertEquals("https://mirror.example/tofu/index.json", client.getTofuReleasesUrl());
            assertEquals(Duration.ofSeconds(30), client.getDownloadResponseTimeout());
            assertEquals(Duration.ofMinutes(1), client.getReleasesDownloadTimeout());
            assertEquals(Duration.ofMinutes(5), client.getBinaryDownloadTimeout());
        }
    }

    @Test
    void namesTheConfiguredTerraformReleasesUrlWhenThatListCannotBeFetched() {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);

        // A failed Terraform list fetch breaks OpenTofu jobs too - the downloader fetches both.
        when(terraformClient.getTerraformReleasesUrl()).thenReturn("https://mirror.example/terraform/index.json");

        NullPointerException libraryError = new NullPointerException(
                "Cannot invoke \"io.terrakube.terraform.TerraformResponse.getVersions()\" because \"this.terraformReleases\" is null");
        when(terraformClient.createTerraformDownloader()).thenThrow(libraryError);

        IOException error = assertThrows(IOException.class, () -> subject.resolveTerraformVersion(terraformJob));

        assertTrue(error.getMessage().contains(
                "Could not fetch the Terraform releases list from https://mirror.example/terraform/index.json"), error.getMessage());
        assertTrue(error.getMessage().contains("CustomTerraformReleasesUrl"), error.getMessage());
        assertFalse(error.getMessage().contains("GitHub"), error.getMessage());
        assertSame(libraryError, error.getCause());
        assertEquals("1.9.0", terraformJob.getTerraformVersion());
    }

    @Test
    void failsWithTheSameErrorWhenTheJobHasNoVersion() {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTerraformVersion("");
        when(terraformClient.createTerraformDownloader()).thenThrow(
                new NullPointerException("Cannot invoke \"java.util.List.size()\" because \"this.tofuReleases\" is null"));

        IOException error = assertThrows(IOException.class, () -> subject.resolveTerraformVersion(terraformJob));

        assertTrue(error.getMessage().contains("Could not fetch the OpenTofu releases list"), error.getMessage());
    }

    @Test
    void rethrowsAnUnrelatedNullPointerExceptionUnchanged() {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        NullPointerException unrelated = new NullPointerException("Cannot invoke \"String.length()\" because \"path\" is null");
        when(terraformClient.createTerraformDownloader()).thenThrow(unrelated);

        NullPointerException error = assertThrows(NullPointerException.class, () -> subject.resolveTerraformVersion(terraformJob));

        assertSame(unrelated, error);
    }

    @Test
    void skipsUploadingToCloudStorageWhenTheRecoveryServiceReportsTheBinaryAlreadyAvailable() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        when(binaryCacheRecoveryService.resolve("1.9.0", false)).thenReturn(
                new BinaryCacheRecoveryService.Resolution(new File(tempDir.toFile(), "terraform"), true, "s3"));
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        // Without this, the real JSON plan client fetches the live release lists over the network.
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(0));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        // A binary the recovery service already validated (existing-local or a restored S3 copy)
        // was never freshly downloaded by the library, so there is nothing new to upload.
        verify(terraformState, never()).saveTerraformBinary(anyString(), anyBoolean(), anyString(), anyString(), any(File.class));
    }

    @Test
    void uploadsAFreshlyDownloadedBinaryToCloudStorageUnderThisExecutorsOsAndArchitecture() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();
        File binaryFile = new File(tempDir.toFile(), "terraform");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        when(downloader.getTerraformBinaryPath("1.9.0", false)).thenReturn(binaryFile.getAbsolutePath());
        when(binaryCacheRecoveryService.resolve("1.9.0", false)).thenReturn(
                new BinaryCacheRecoveryService.Resolution(binaryFile, false, "local-download"));
        when(binaryCacheRecoveryService.isValidExecutable(binaryFile)).thenReturn(true);
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        // Without this, the real JSON plan client fetches the live release lists over the network.
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(0));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        // Executors of another architecture can share the same storage, so the binary must only
        // ever be restored by executors that can run it.
        verify(terraformState).saveTerraformBinary("1.9.0", false, BinaryArchiveLocator.os(), BinaryArchiveLocator.arch(), binaryFile);
    }

    @Test
    void aBinaryCacheRecoveryFailureFailsTheJobBeforeRunningTerraformInit() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        when(binaryCacheRecoveryService.resolve("1.9.0", false))
                .thenThrow(new BinaryCacheRecoveryException("Could not remove the invalid terraform 1.9.0 archive cache"));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        // A cache that is known to be broken must never reach the shell invocation that produces
        // the opaque "No such file or directory" failure the whole feature exists to avoid.
        verify(terraformClient, never()).init(any(TerraformProcessData.class), any(Consumer.class), any());
    }

    @Test
    void installBinaryDownloadsTheJobsTerraformVersionAndCachesIt() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        File binaryFile = new File(tempDir.toFile(), "terraform");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTerraformVersion("1.9.0")).thenReturn("1.9.0");
        when(downloader.getTerraformBinaryPath("1.9.0", false)).thenReturn(binaryFile.getAbsolutePath());
        when(downloader.downloadTerraformVersion("1.9.0")).thenReturn(binaryFile.getAbsolutePath());
        when(binaryCacheRecoveryService.resolve("1.9.0", false)).thenReturn(
                new BinaryCacheRecoveryService.Resolution(binaryFile, false, "local-download"));
        when(binaryCacheRecoveryService.isValidExecutable(binaryFile)).thenReturn(true);

        subject.installBinary(terraformJob);

        verify(downloader).downloadTerraformVersion("1.9.0");
        verify(downloader, never()).downloadTofuVersion(anyString());
        // Same as after init: a freshly downloaded binary is cached for the next executor.
        verify(terraformState).saveTerraformBinary("1.9.0", false, BinaryArchiveLocator.os(), BinaryArchiveLocator.arch(), binaryFile);
    }

    @Test
    void installBinaryDownloadsTheResolvedTofuVersion() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(true);
        terraformJob.setTerraformVersion("~> 1.10");
        File binaryFile = new File(tempDir.toFile(), "tofu");

        TerraformDownloader downloader = Mockito.mock(TerraformDownloader.class);
        when(terraformClient.createTerraformDownloader()).thenReturn(downloader);
        when(downloader.resolveTofuVersion("~> 1.10")).thenReturn("v1.10.6");
        when(downloader.resolveTofuVersion("1.10.6")).thenReturn("v1.10.6");
        when(downloader.downloadTofuVersion("1.10.6")).thenReturn(binaryFile.getAbsolutePath());
        when(binaryCacheRecoveryService.resolve("v1.10.6", true)).thenReturn(
                new BinaryCacheRecoveryService.Resolution(binaryFile, true, "s3"));

        subject.installBinary(terraformJob);

        // Scripts get the concrete version, which is also the directory BashEngine puts on their PATH.
        assertEquals("1.10.6", terraformJob.getTerraformVersion());
        verify(downloader).downloadTofuVersion("1.10.6");
        verify(downloader, never()).downloadTerraformVersion(anyString());
        // Restored from cloud storage, so there is nothing new to upload.
        verify(terraformState, never()).saveTerraformBinary(anyString(), anyBoolean(), anyString(), anyString(), any(File.class));
    }

    @Test
    void installBinaryDoesNothingWhenTheJobHasNoVersion() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.setTerraformVersion(null);

        subject.installBinary(terraformJob);

        verify(terraformClient, never()).createTerraformDownloader();
        verify(terraformState, never()).saveTerraformBinary(anyString(), anyBoolean(), anyString(), anyString(), any(File.class));
    }

    @Test
    void planPublishesTerraformInitStderrToJobOutput() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(
                any(TerraformProcessData.class),
                any(Consumer.class),
                any())).thenAnswer(invocation -> {
                    Consumer<String> errorOutput = invocation.getArgument(2);
                    errorOutput.accept("init stderr");
                    return CompletableFuture.completedFuture(false);
                });

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(outputOf(result).contains("init stderr"));
    }

    @Test
    void publishesSeededApplyStatusBeforeRunningApply() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "aws_instance.example");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        TerraformClient jsonApplyClient = Mockito.mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        subject.apply(terraformJob, tempDir.toFile());

        verify(applyStructuredOutputService, Mockito.atLeastOnce()).publishApplyProgress(
                eq("org"), eq("42"), eq("1"), eq(List.of(seededChange)), any());
        verify(jsonApplyClient).close();
    }

    // apply -json's event stream only ever forwards terse per-resource one-liners plus the final
    // change-summary line - unlike plan(), which appends the rendered diff to
    // the console, apply had nothing resembling a `terraform show`/CLI-style closing readout.
    // appendHumanReadableOutputs should append an Outputs: section mirroring what the real CLI
    // prints after a successful apply.
    @Test
    void appendsHumanReadableOutputsAfterSuccessfulApply() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.output(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(invocation -> {
                    Consumer<String> outputConsumer = invocation.getArgument(1);
                    outputConsumer.accept("{\"foo\":{\"value\":\"bar\",\"type\":\"string\",\"sensitive\":false}}");
                    return CompletableFuture.completedFuture(true);
                });

        Map<String, Object> outputEntry = new HashMap<>();
        outputEntry.put("name", "foo");
        outputEntry.put("value", "bar");
        outputEntry.put("sensitive", false);
        when(terraformOutputsService.buildOutputsFromJson(anyString())).thenReturn(List.of(outputEntry));

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("Outputs:"));
        assertTrue(outputOf(result).contains("foo = \"bar\""));
    }

    @Test
    void handleTerraformStateChangePreservesBackendCredentialsForShowAndStatePull() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();
        Map<String, String> backendEnv = Map.of(
                "TF_HTTP_USERNAME", "terraform",
                "TF_HTTP_PASSWORD", "secret-scoped-token"
        );
        when(terraformState.getBackendEnvironmentVariables(
                terraformJob.getOrganizationId(),
                terraformJob.getWorkspaceId(),
                terraformJob.getJobId(),
                terraformJob.getStepId())).thenReturn(backendEnv);

        HashMap<String, String> jobEnv = new HashMap<>(backendEnv);
        jobEnv.put("CUSTOM_WORKSPACE_VAR", "sensitive-value");
        terraformJob.setEnvironmentVariables(jobEnv);

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        ArgumentCaptor<TerraformProcessData> showCaptor = ArgumentCaptor.forClass(TerraformProcessData.class);
        ArgumentCaptor<TerraformProcessData> statePullCaptor = ArgumentCaptor.forClass(TerraformProcessData.class);
        when(terraformClient.show(showCaptor.capture(), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(statePullCaptor.capture(), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));

        subject.apply(terraformJob, tempDir.toFile());

        TerraformProcessData showData = showCaptor.getValue();
        assertNotNull(showData);
        assertEquals("terraform", showData.getTerraformEnvironmentVariables().get("TF_HTTP_USERNAME"));
        assertEquals("secret-scoped-token", showData.getTerraformEnvironmentVariables().get("TF_HTTP_PASSWORD"));
        assertNull(showData.getTerraformEnvironmentVariables().get("CUSTOM_WORKSPACE_VAR"));

        TerraformProcessData statePullData = statePullCaptor.getValue();
        assertNotNull(statePullData);
        assertEquals("terraform", statePullData.getTerraformEnvironmentVariables().get("TF_HTTP_USERNAME"));
        assertEquals("secret-scoped-token", statePullData.getTerraformEnvironmentVariables().get("TF_HTTP_PASSWORD"));
        assertNull(statePullData.getTerraformEnvironmentVariables().get("CUSTOM_WORKSPACE_VAR"));
    }

    @Test
    void handleTerraformStateChangePreservesCloudBackendCredentialsForShowAndStatePull() throws Exception {
        TerraformJob terraformJob = createJob();
        terraformJob.setEnvironmentVariables(new HashMap<>(Map.of(
                "ENABLE_DYNAMIC_CREDENTIALS_AWS", "true",
                "AWS_ROLE_ARN", "arn:aws:iam::111111111111:role/state",
                "ARM_CLIENT_ID", "azure-client",
                "GOOGLE_CREDENTIALS", "gcp-credentials",
                "TF_CLI_ARGS", "-lock=false",
                "TF_LOG", "TRACE",
                "CUSTOM_WORKSPACE_VAR", "custom-value"
        )));
        stubSuccessfulApply();
        ArgumentCaptor<TerraformProcessData> showCaptor = ArgumentCaptor.forClass(TerraformProcessData.class);
        ArgumentCaptor<TerraformProcessData> statePullCaptor = ArgumentCaptor.forClass(TerraformProcessData.class);
        when(terraformClient.show(showCaptor.capture(), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(statePullCaptor.capture(), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));

        subjectSpy().apply(terraformJob, tempDir.toFile());

        for (TerraformProcessData data : List.of(showCaptor.getValue(), statePullCaptor.getValue())) {
            Map<String, String> environment = data.getTerraformEnvironmentVariables();
            assertEquals("arn:aws:iam::111111111111:role/state", environment.get("AWS_ROLE_ARN"));
            assertEquals(tempDir.toFile().getAbsolutePath() + "/terrakube_config_dynamic_credentials_aws.txt",
                    environment.get("AWS_WEB_IDENTITY_TOKEN_FILE"));
            assertEquals("azure-client", environment.get("ARM_CLIENT_ID"));
            assertEquals("gcp-credentials", environment.get("GOOGLE_CREDENTIALS"));
            assertNull(environment.get("TF_CLI_ARGS"));
            assertNull(environment.get("TF_LOG"));
            assertNull(environment.get("CUSTOM_WORKSPACE_VAR"));
        }
    }

    // #3671 follow-up: the live Terraform state is already durably written by Terraform/OpenTofu's
    // own native backend as part of the apply that just ran - saveStateJson only persists a
    // secondary history/audit copy. A storage hiccup on that copy must not make a successful
    // apply look like it failed, which would risk an unnecessary re-apply.
    @Test
    void reportsSuccessWithAWarningWhenTheStateHistorySnapshotFailsToSaveAfterASuccessfulApply() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        stubSuccessfulApply();
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.output(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        doThrow(new TerraformStateUnavailableException("S3 write failed", new RuntimeException("boom")))
                .when(terraformState).saveStateJson(eq(terraformJob), anyString(), anyString());

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution(), "a storage hiccup on the audit copy must not fail an apply that already succeeded");
        assertTrue(outputOf(result).contains("WARNING"), "the degraded history snapshot must be visible in the job's own output");
        assertTrue(outputOf(result).contains("storage unavailable"));
    }

    @Test
    void keepsStateAndOutputsOutOfTheExecutorLog() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();
        String secretLine = "{\"password\":\"secret-marker-7f3a\"," + "x".repeat(10_000) + "}";

        stubSuccessfulApply();
        Answer<CompletableFuture<Boolean>> emitsSecrets = invocation -> {
            Consumer<String> consumer = invocation.getArgument(1);
            for (int i = 0; i < 1_000; i++) {
                consumer.accept(secretLine);
            }
            return CompletableFuture.completedFuture(true);
        };
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(emitsSecrets);
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(emitsSecrets);
        when(terraformClient.output(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(emitsSecrets);

        List<ILoggingEvent> events = applyCapturingLogs(subject, terraformJob);

        assertTrue(events.stream().noneMatch(event -> event.getFormattedMessage().contains("secret-marker-7f3a")));
        int loggedChars = events.stream().mapToInt(event -> event.getFormattedMessage().length()).sum();
        assertTrue(loggedChars < 10_000, "logged " + loggedChars + " chars");
        verify(terraformState).saveStateJson(eq(terraformJob),
                argThat(json -> json.length() > 10_000_000), argThat(raw -> raw.length() > 10_000_000));
    }

    @Test
    void logsOnlyStderrWhenShowAndStatePullFail() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        stubSuccessfulApply();
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(failsWith("Error: show failed"));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(failsWith("Error: state pull failed"));

        List<ILoggingEvent> events = applyCapturingLogs(subject, terraformJob);

        assertTrue(hasWarn(events, "Terraform show failed for job 42: Error: show failed"));
        assertTrue(hasWarn(events, "Terraform state pull failed for job 42: Error: state pull failed"));
        assertTrue(events.stream().noneMatch(event -> event.getFormattedMessage().contains("secret-marker-7f3a")));
        verify(terraformState, never()).saveStateJson(any(), anyString(), anyString());
    }

    @Test
    void logsOnlyStderrWhenOutputFails() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        stubSuccessfulApply();
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.output(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(failsWith("Error: output failed"));

        List<ILoggingEvent> events = applyCapturingLogs(subject, terraformJob);

        assertTrue(hasWarn(events, "Terraform output failed for job 42: Error: output failed"));
        assertTrue(events.stream().noneMatch(event -> event.getFormattedMessage().contains("secret-marker-7f3a")));
        verify(terraformOutputsService, never()).publishOutputs(any(), any(), any(), any());
    }

    private void stubSuccessfulApply() throws Exception {
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
    }

    @ParameterizedTest
    @CsvSource({
            "false, missing",
            "false, nonempty",
            "true, missing",
            "true, empty",
            "true, directory"
    })
    void requiredSavedPlanStopsApplyWhenArtifactIsUnavailable(boolean downloaded, String artifact) throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob job = createJob();
        job.setRequireSavedPlan(true);
        job.setIgnoreError(true);
        job.getVariables().put("message", "new-value");
        Path savedPlan = tempDir.resolve("terraformLibrary.tfPlan");
        switch (artifact) {
            case "nonempty" -> Files.writeString(savedPlan, "left over from an earlier download");
            case "empty" -> Files.createFile(savedPlan);
            case "directory" -> Files.createDirectory(savedPlan);
        }
        when(terraformClient.init(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));
        when(terraformState.downloadTerraformPlan("org", "workspace", "42", "1", tempDir.toFile()))
                .thenReturn(downloaded);

        ExecutorJobResult result = subject.apply(job, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        assertTrue(outputOf(result).contains("requireSavedPlan is enabled"));
        verify(terraformClient, never()).apply(any(), any(), any());
        verify(terraformClient, never()).planDetailExitCode(any(), any(), any());
        verify(terraformState, never()).saveStateJson(any(), anyString(), anyString());
        verify(applyStructuredOutputService, never()).seedFromPlan(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requiredSavedPlanUsesSavedInputsAndDoesNotRetryFailedApply(boolean applySucceeds) throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob job = createJob();
        job.setRequireSavedPlan(true);
        job.getVariables().put("message", "new-value");
        Files.writeString(tempDir.resolve("terraformLibrary.tfPlan"), "downloaded plan");
        stubSuccessfulApply();
        when(terraformState.downloadTerraformPlan("org", "workspace", "42", "1", tempDir.toFile()))
                .thenReturn(true);
        when(terraformClient.apply(any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(applySucceeds));
        when(terraformClient.show(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.output(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));

        ExecutorJobResult result = subject.apply(job, tempDir.toFile());

        assertEquals(applySucceeds, result.isSuccessfulExecution());
        // An empty variables map makes terraform-client apply terraformLibrary.tfPlan.
        verify(terraformClient).apply(argThat(data -> data.getTerraformVariables().isEmpty()), any(), any());
        verify(terraformClient, never()).planDetailExitCode(any(), any(), any());
        verify(terraformState).saveStateJson(eq(job), anyString(), anyString());
        verify(terraformOutputsService).publishOutputs(eq("org"), eq("42"), eq("1"), anyString());
    }

    @Test
    void optionalSavedPlanPreservesStandaloneApplyWithWorkspaceVariables() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob job = createJob();
        job.getVariables().put("message", "current-value");
        stubSuccessfulApply();
        when(terraformState.downloadTerraformPlan("org", "workspace", "42", "1", tempDir.toFile()))
                .thenReturn(false);
        when(terraformClient.show(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(false));

        ExecutorJobResult result = subject.apply(job, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        verify(terraformClient).apply(argThat(data -> data.getTerraformVariables().equals(job.getVariables())), any(), any());
    }

    // A command that printed part of the state to stdout before failing with an error on stderr.
    private Answer<CompletableFuture<Boolean>> failsWith(String error) {
        return invocation -> {
            Consumer<String> stdout = invocation.getArgument(1);
            Consumer<String> stderr = invocation.getArgument(2);
            stdout.accept("{\"password\":\"secret-marker-7f3a\"");
            stderr.accept(error);
            return CompletableFuture.completedFuture(false);
        };
    }

    private List<ILoggingEvent> applyCapturingLogs(TerraformExecutorServiceImpl subject, TerraformJob terraformJob) {
        Logger logger = (Logger) LoggerFactory.getLogger(TerraformExecutorServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            subject.apply(terraformJob, tempDir.toFile());
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }

    private boolean hasWarn(List<ILoggingEvent> events, String message) {
        return events.stream().anyMatch(event ->
                event.getLevel() == Level.WARN && event.getFormattedMessage().strip().equals(message));
    }

    // In a plan-then-apply workflow, the plan step already rendered the HCL diff before the user
    // approved execution. Apply must not re-stream the plan diff or emit "version" / "planned_change"
    // preamble messages, starting directly with live resource creation lines.
    @Test
    void doesNotRenderPlanDiffWhenApplyingFromDownloadedPlanFile() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());
        when(terraformState.downloadTerraformPlan(eq("org"), eq("workspace"), eq("42"), eq("1"), any(File.class)))
                .thenReturn(true);

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("{\"@message\":\"Terraform 1.16.1\",\"type\":\"version\"}");
                    lineConsumer.accept("{\"@message\":\"null_resource.previous: Plan to create\",\"change\":{\"resource\":{\"addr\":\"null_resource.previous\"},\"action\":\"create\"},\"type\":\"planned_change\"}");
                    lineConsumer.accept("{\"@message\":\"null_resource.previous: Creating...\",\"hook\":{\"resource\":{\"addr\":\"null_resource.previous\"},\"action\":\"create\"},\"type\":\"apply_start\"}");
                    lineConsumer.accept("{\"@message\":\"null_resource.previous: Creation complete after 0s [id=123]\",\"hook\":{\"resource\":{\"addr\":\"null_resource.previous\"},\"action\":\"create\",\"id_key\":\"id\",\"id_value\":\"123\",\"elapsed_seconds\":0},\"type\":\"apply_complete\"}");
                    lineConsumer.accept("{\"@message\":\"Apply complete! Resources: 1 added, 0 changed, 0 destroyed.\",\"type\":\"change_summary\"}");
                    return CompletableFuture.completedFuture(true);
                });
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        verify(planStructuredOutputService, never()).streamPlanAsHumanText(any(), any(), any());
        assertFalse(outputOf(result).contains("Terraform 1.16.1"), outputOf(result));
        assertFalse(outputOf(result).contains("Plan to create"), outputOf(result));
        assertTrue(outputOf(result).contains("null_resource.previous: Creating..."), outputOf(result));
        assertTrue(outputOf(result).contains("null_resource.previous: Creation complete after 0s [id=123]"), outputOf(result));
        assertTrue(outputOf(result).contains("Apply complete! Resources: 1 added, 0 changed, 0 destroyed."), outputOf(result));
    }

    // No plan file means apply ran directly against HCL (e.g. a Destroy-workflow-style apply with
    // no prior plan step) - there's no saved plan for streamPlanAsHumanText to render, so it must not
    // be called at all rather than rendering stale/empty content.
    @Test
    void doesNotRenderPlanDiffWhenNoPlanFileWasDownloaded() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());
        when(terraformState.downloadTerraformPlan(eq("org"), eq("workspace"), eq("42"), eq("1"), any(File.class)))
                .thenReturn(false);

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        subject.apply(terraformJob, tempDir.toFile());

        verify(planStructuredOutputService, never()).streamPlanAsHumanText(any(), any(), any());
    }

    @Test
    void doesNotAppendOutputsToConsoleWhenApplyItselfFailed() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.output(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(invocation -> {
                    Consumer<String> outputConsumer = invocation.getArgument(1);
                    outputConsumer.accept("{\"foo\":{\"value\":\"bar\",\"type\":\"string\",\"sensitive\":false}}");
                    return CompletableFuture.completedFuture(true);
                });

        Map<String, Object> outputEntry = new HashMap<>();
        outputEntry.put("name", "foo");
        outputEntry.put("value", "bar");
        outputEntry.put("sensitive", false);
        when(terraformOutputsService.buildOutputsFromJson(anyString())).thenReturn(List.of(outputEntry));

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        assertFalse(outputOf(result).contains("Outputs:"));
    }

    @Test
    void jsonApplyClientMergesErrorStream() {
        TerraformClient jsonApplyClient = subject().buildJsonEnabledApplyClient();

        assertTrue(jsonApplyClient.isJsonOutput());
        assertTrue(jsonApplyClient.isRedirectErrorStream());
    }

    @Test
    void jsonPlanClientMergesErrorStream() {
        TerraformClient jsonPlanClient = subject().buildJsonEnabledPlanClient();

        assertTrue(jsonPlanClient.isJsonOutput());
        assertTrue(jsonPlanClient.isRedirectErrorStream());
    }

    @Test
    void runsJsonApplyEvenWhenThereIsNoSeedDataAndCapturesDiagnostics() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        String diagnosticLine = "{\"@message\":\"Error: Resource creation failed\",\"type\":\"diagnostic\","
                + "\"diagnostic\":{\"severity\":\"error\",\"summary\":\"Resource creation failed\"}}";
        String applyStartLine = "{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.new\"},\"action\":\"create\"}}";

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(applyStartLine);
                    lineConsumer.accept(diagnosticLine);
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1
                        && "aws_instance.new".equals(changes.get(0).get("address"))
                        && "errored".equals(changes.get(0).get("status"))),
                argThat(diagnostics -> diagnostics.size() == 1
                        && "Resource creation failed".equals(diagnostics.get(0).get("summary"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applyWithExecutionExceptionPublishesFinalSnapshotWithErroredStatusBeforeQueueDrain(boolean tofu) throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(tofu);

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "aws_instance.failed");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String applyStartLine = "{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.failed\"},\"action\":\"create\"}}";

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(applyStartLine);
                    CompletableFuture<Boolean> future = new CompletableFuture<>();
                    future.completeExceptionally(new ExecutionException(new RuntimeException("worker terminated")));
                    return future;
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        assertNotNull(terraformJob.getExecutionDurationMs());
        assertEquals("apply", terraformJob.getExecutionPhase());
        verify(applyStructuredOutputService).finalizeResourceStatuses(any(), eq(false), eq(false));
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1 && "errored".equals(changes.get(0).get("status"))),
                any());
        verify(structuredOutputPersistenceQueue).awaitDrain(any());
    }

    @Test
    void applyWithInterruptedExceptionPublishesFinalSnapshotWithInterruptedStatusAndAwaitsDrain() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "aws_instance.interrupted");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String applyStartLine = "{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.interrupted\"},\"action\":\"create\"}}";

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        CompletableFuture<Boolean> future = mock(CompletableFuture.class);
        when(future.get()).thenThrow(new InterruptedException("job cancelled"));
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(applyStartLine);
                    return future;
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        org.junit.jupiter.api.Assertions.assertNull(terraformJob.getExecutionDurationMs());
        verify(applyStructuredOutputService).finalizeResourceStatuses(any(), eq(false), eq(true));
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1 && "interrupted".equals(changes.get(0).get("status"))),
                any());
        verify(structuredOutputPersistenceQueue).awaitDrain(any());
        assertTrue(Thread.interrupted());
    }

    @Test
    void applyWithShuttingDownFlagPublishesFinalSnapshotWithInterruptedStatus() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "aws_instance.interrupted_by_shutdown");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String applyStartLine = "{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.interrupted_by_shutdown\"},\"action\":\"create\"}}";

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(applyStartLine);
                    // Simulate pod SIGTERM eviction happening while in-flight
                    subject.closeLiveJsonClients();
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        verify(applyStructuredOutputService).finalizeResourceStatuses(any(), eq(false), eq(true));
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1 && "interrupted".equals(changes.get(0).get("status"))),
                any());
        verify(structuredOutputPersistenceQueue).awaitDrain(any());
        verify(applyStructuredOutputService, never()).resolveFinalValues(any(), any());
    }

    @Test
    void applyWhenExecutionSucceedsBeforeShutdownDoesNotSkipStateResolution() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "aws_instance.succeeded");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenAnswer(invocation -> {
                    Consumer<String> output = invocation.getArgument(1);
                    output.accept("{\"values\":{}}");
                    return CompletableFuture.completedFuture(true);
                });
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.output(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    // Apply succeeded right before shutdown
                    subject.closeLiveJsonClients();
                    return CompletableFuture.completedFuture(true);
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        verify(applyStructuredOutputService).finalizeResourceStatuses(any(), eq(true), eq(false));
        verify(applyStructuredOutputService).resolveFinalValues(any(), eq("{\"values\":{}}"));
    }

    @Test
    void destroyWithShuttingDownFlagPublishesFinalSnapshotWithInterruptedStatus() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        String plannedChangeLine = "{\"type\":\"planned_change\",\"change\":{\"resource\":{\"addr\":\"aws_instance.shutdown\"},\"action\":\"delete\"}}";
        String applyStartLine = "{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.shutdown\"},\"action\":\"delete\"}}";

        TerraformClient jsonDestroyClient = mock(TerraformClient.class);
        when(jsonDestroyClient.destroy(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(plannedChangeLine);
                    lineConsumer.accept(applyStartLine);
                    subject.closeLiveJsonClients();
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonDestroyClient).when(subject).buildJsonEnabledDestroyClient();

        ExecutorJobResult result = subject.destroy(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        verify(applyStructuredOutputService).finalizeResourceStatuses(any(), eq(false), eq(true));
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1 && "interrupted".equals(changes.get(0).get("status"))),
                any());
    }

    @Test
    void multiResourceApplyFailurePreservesAppliedAndMarksInFlightAsErrored() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> c1 = new HashMap<>();
        c1.put("address", "aws_instance.applied");
        c1.put("status", "pending");
        Map<String, Object> c2 = new HashMap<>();
        c2.put("address", "aws_instance.errored");
        c2.put("status", "pending");
        Map<String, Object> c3 = new HashMap<>();
        c3.put("address", "aws_instance.in_flight");
        c3.put("status", "pending");
        Map<String, Object> c4 = new HashMap<>();
        c4.put("address", "aws_instance.never_started");
        c4.put("status", "pending");

        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(c1, c2, c3, c4));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    // c1 completes
                    lineConsumer.accept("{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.applied\"},\"action\":\"create\"}}");
                    lineConsumer.accept("{\"type\":\"apply_complete\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.applied\"},\"elapsed_seconds\":1}}");
                    // c2 errors
                    lineConsumer.accept("{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.errored\"},\"action\":\"create\"}}");
                    lineConsumer.accept("{\"type\":\"apply_errored\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.errored\"},\"elapsed_seconds\":1}}");
                    // c3 in flight
                    lineConsumer.accept("{\"type\":\"apply_start\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.in_flight\"},\"action\":\"create\"}}");
                    // c4 never started (remains pending)
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        verify(applyStructuredOutputService).publishFinalApplySnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 4
                        && "applied".equals(changes.get(0).get("status"))
                        && "errored".equals(changes.get(1).get("status"))
                        && "errored".equals(changes.get(2).get("status"))
                        && "not-started".equals(changes.get(3).get("status"))),
                any());
    }

    // destroy() previously ran a plain (non-JSON) terraform destroy with none of the structured
    // per-resource status view plan()/apply() get. It now goes through the same JSON event
    // parser and publishes under the same "apply" phase/key the UI's applyMode rendering already
    // understands, starting from an empty change list (there's no prior plan step to seed from).
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void destroyPublishesStructuredOutputFromJsonEvents(boolean tofu) throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(tofu);

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        String plannedChangeLine = "{\"type\":\"planned_change\",\"change\":{\"resource\":{\"addr\":\"aws_instance.example\"},\"action\":\"delete\"}}";
        String applyCompleteLine = "{\"type\":\"apply_complete\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.example\"},\"elapsed_seconds\":2}}";

        TerraformClient jsonDestroyClient = Mockito.mock(TerraformClient.class);
        when(jsonDestroyClient.destroy(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(plannedChangeLine);
                    lineConsumer.accept(applyCompleteLine);
                    return CompletableFuture.completedFuture(true);
                });
        doReturn(jsonDestroyClient).when(subject).buildJsonEnabledDestroyClient();

        ExecutorJobResult result = subject.destroy(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        assertNotNull(terraformJob.getExecutionDurationMs());
        assertEquals("apply", terraformJob.getExecutionPhase());
        verify(applyStructuredOutputService, Mockito.atLeastOnce()).publishApplyProgress(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1
                        && "aws_instance.example".equals(changes.get(0).get("address"))
                        && "delete".equals(changes.get(0).get("action"))
                        && "applied".equals(changes.get(0).get("status"))),
                any());
    }

    // The per-call JSON clients are not Spring beans: nothing but this class can close them, and
    // a client left open past its operation is one closeLiveJsonClients() would re-terminate on
    // shutdown for no reason.
    @Test
    void closesJsonDestroyClientWhenTheOperationFinishes() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        TerraformClient jsonDestroyClient = Mockito.mock(TerraformClient.class);
        when(jsonDestroyClient.destroy(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("terraform died")));
        doReturn(jsonDestroyClient).when(subject).buildJsonEnabledDestroyClient();

        subject.destroy(terraformJob, tempDir.toFile());

        verify(jsonDestroyClient).close();
        subject.closeLiveJsonClients();
        verify(jsonDestroyClient, Mockito.times(1)).close();
    }

    // The scenario @PreDestroy exists for: a job thread never reached its finally (still running,
    // or interrupted before release() ran), so the client is still tracked when shutdown happens.
    @Test
    void closeLiveJsonClientsClosesAnInFlightClientNoJobThreadEverReleased() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformClient inFlightClient = Mockito.mock(TerraformClient.class);

        subject.track(inFlightClient);
        assertFalse(subject.isShuttingDown());
        subject.closeLiveJsonClients();

        verify(inFlightClient).close();
        assertTrue(subject.isShuttingDown());

        // Removed after closing, so a second shutdown pass (or a racing job-thread release())
        // doesn't close it again.
        subject.closeLiveJsonClients();
        verify(inFlightClient, Mockito.times(1)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesJsonPlanClientWhenTheOperationFinishes(boolean tofu) throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();
        terraformJob.setTofu(tofu);

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(0));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(jsonPlanClient).close();
        assertEquals("plan", terraformJob.getExecutionPhase());
        assertNotNull(terraformJob.getExecutionDurationMs());
    }

    @Test
    void jsonDestroyClientMergesErrorStream() {
        TerraformClient jsonDestroyClient = subject().buildJsonEnabledDestroyClient();

        assertTrue(jsonDestroyClient.isJsonOutput());
        assertTrue(jsonDestroyClient.isRedirectErrorStream());
    }

    // Regression test for a real UX gap: the structured panel stayed on console-only for a
    // plan/apply step's *entire* duration whenever it finished faster than the 2s (now 1s)
    // progress-flush interval, since lastFlush used to start at "now" instead of 0 - only the
    // very last, unconditional flush after the client returned would ever populate it, so a fast
    // plan flashed from console straight to "done" with no visible in-between structured state.
    @Test
    void plansFirstJsonLineFlushesStructuredOutputImmediately() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String plannedChangeLine = "{\"type\":\"planned_change\",\"change\":{\"resource\":{\"addr\":\"aws_instance.example\"},\"action\":\"create\"}}";

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(plannedChangeLine);
                    return CompletableFuture.completedFuture(0);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(planStructuredOutputService, Mockito.atLeastOnce()).publishPlanProgress(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.size() == 1
                        && "aws_instance.example".equals(changes.get(0).get("address"))),
                any());
    }

    // Regression test for a real bug: a fast plan (all json lines emitted well within the 2s
    // progress-flush throttle) that then fails never got a single live structured-output push,
    // live or final - unlike apply's runJsonApply, plan() had no unconditional "flush once more"
    // call after the client returned. That left stale/empty progress data (or nothing at all) in
    // the context, which the UI rendered as a false-positive "no changes needed" instead of
    // surfacing the failure.
    @Test
    void planPublishesFinalStructuredUpdateEvenWhenPlanFails() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String diagnosticLine = "{\"@level\":\"error\",\"@message\":\"Error: No value for required variable\","
                + "\"type\":\"diagnostic\",\"diagnostic\":{\"severity\":\"error\",\"summary\":\"No value for required variable\"}}";

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(diagnosticLine);
                    return CompletableFuture.completedFuture(1);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        // Exit code 1: the final snapshot must not be allowed to claim a no-change plan.
        verify(planStructuredOutputService, Mockito.atLeastOnce()).publishFinalPlanSnapshot(
                eq("org"), eq("42"), eq("1"), any(), any(), eq(false));
        assertFalse(terraformJob.isPlanSucceededWithNoChanges());
        assertEquals("plan", terraformJob.getExecutionPhase());
        assertNotNull(terraformJob.getExecutionDurationMs());
    }

    @Test
    void successfulEmptyPlanMarksTheFinalSnapshotAsNoChange() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("{\"type\":\"change_summary\",\"@message\":\"Plan: 0 to add, 0 to change, 0 to destroy.\","
                            + "\"changes\":{\"add\":0,\"change\":0,\"remove\":0,\"operation\":\"plan\"}}");
                    return CompletableFuture.completedFuture(0);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(terraformJob.isPlanSucceededWithNoChanges());
        verify(planStructuredOutputService).publishFinalPlanSnapshot(
                eq("org"), eq("42"), eq("1"), any(), any(), eq(true));
    }

    // The stream ends mid-refresh: no later non-refresh event closes the streak, so the executor
    // must flush the refresh summary itself, and an unknown result never claims no changes.
    @Test
    void interruptedRefreshFlushesTheRefreshSummaryAndNeverClaimsNoChanges() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("{\"type\":\"refresh_start\",\"@message\":\"null_resource.a: Refreshing state...\","
                            + "\"hook\":{\"resource\":{\"addr\":\"null_resource.a\"}}}");
                    lineConsumer.accept("{\"type\":\"refresh_complete\",\"@message\":\"null_resource.a: Refresh complete\","
                            + "\"hook\":{\"resource\":{\"addr\":\"null_resource.a\"}}}");
                    lineConsumer.accept("{\"type\":\"refresh_start\",\"@message\":\"null_resource.b: Refreshing state...\","
                            + "\"hook\":{\"resource\":{\"addr\":\"null_resource.b\"}}}");
                    return CompletableFuture.completedFuture(1);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        try {
            assertTrue(outputOf(result).contains("Refreshed 1 resource."), outputOf(result));
        } finally {
            result.getOutputBuffer().close();
        }
        assertFalse(terraformJob.isPlanSucceededWithNoChanges());
        verify(planStructuredOutputService).publishFinalPlanSnapshot(
                eq("org"), eq("42"), eq("1"),
                argThat(changes -> changes.stream().anyMatch(c -> "refreshing".equals(c.get("status")))),
                any(), eq(false));
    }

    // Regression test for #3602: when the plan never streamed -json (e.g. a version constraint made
    // terraform-client drop the flag, #3601) the live lists stay empty. Persisting them - and the
    // noChangePlan marker with them - rendered "no changes needed" for a plan that had changes
    // whenever the later show -json summary write failed. Only the summary may publish here, and it
    // must be published before the queue drain so its write is retried while the job still runs.
    @Test
    void planWithoutJsonEventsPublishesOnlyTheSummaryAndBeforeTheDrain() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("Terraform will perform the following actions:");
                    lineConsumer.accept("  # aws_instance.example will be updated in-place");
                    lineConsumer.accept("Plan: 0 to add, 1 to change, 0 to destroy.");
                    return CompletableFuture.completedFuture(2);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(planStructuredOutputService, never()).publishPlanProgress(any(), any(), any(), any(), any());
        verify(planStructuredOutputService, never()).publishFinalPlanSnapshot(any(), any(), any(), any(), any());
        verify(planStructuredOutputService, never()).publishFinalPlanSnapshot(any(), any(), any(), any(), any(), anyBoolean());

        InOrder inOrder = Mockito.inOrder(planStructuredOutputService, structuredOutputPersistenceQueue);
        inOrder.verify(structuredOutputPersistenceQueue).awaitDrain(any());
        inOrder.verify(planStructuredOutputService).publishFinalPlanSynchronous(eq(terraformJob), any(File.class), any(), any());
    }

    // Regression test for the reported bug: running `tofu plan` from the CLI showed only a bare
    // "Error: Unsupported attribute" header with no file, line or explanation. Under `-json` the
    // diagnostic's detail lives in the structured event, not in @message - the executor must
    // reconstruct the full rendering into the console stream the CLI reads.
    // The console keeps the whole rendered diff while the copy published for the pull request comment is
    // bounded, says it was cut, and still ends with the plan's own summary line.
    @Test
    void planKeepsTheWholeDiffInTheConsoleAndPublishesABoundedCopy() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        ExecutorLogsProperties logsProperties = new ExecutorLogsProperties();
        logsProperties.setRenderedPlanContextMaxBytes(200);
        subject.setLogsProperties(logsProperties);
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(2));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        when(planStructuredOutputService.streamPlanAsHumanText(eq(terraformJob), any(File.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lines = invocation.getArgument(2);
                    for (int i = 1; i <= 100; i++) {
                        lines.accept("  + attribute_" + i + " = \"value\"");
                    }
                    lines.accept("Plan: 100 to add, 0 to change, 0 to destroy.");
                    return true;
                });

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        try {
            assertTrue(outputOf(result).contains("attribute_100"), "the console keeps the whole diff");
            assertTrue(outputOf(result).contains("Plan: 100 to add"), outputOf(result));
        } finally {
            result.getOutputBuffer().close();
        }
        ArgumentCaptor<String> published = ArgumentCaptor.forClass(String.class);
        verify(planStructuredOutputService).publishRenderedPlanText(any(), any(), any(), published.capture());
        assertTrue(published.getValue().contains("attribute_1 "), published.getValue());
        assertFalse(published.getValue().contains("attribute_100"), published.getValue());
        assertTrue(published.getValue().contains("of the plan are not shown here"), published.getValue());
        assertTrue(published.getValue().trim().endsWith("Plan: 100 to add, 0 to change, 0 to destroy."), published.getValue());
    }

    @Test
    void planForwardsTheFullDiagnosticRenderingToTheConsoleStream() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String diagnosticLine = "{\"@message\":\"Error: Unsupported attribute\",\"type\":\"diagnostic\","
                + "\"diagnostic\":{\"severity\":\"error\",\"summary\":\"Unsupported attribute\","
                + "\"detail\":\"This object has no argument, nested block, or exported attribute named \\\"identifier\\\".\","
                + "\"range\":{\"filename\":\"main.tf\",\"start\":{\"line\":12,\"column\":12}}}}";

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(diagnosticLine);
                    return CompletableFuture.completedFuture(1);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        subject.plan(terraformJob, tempDir.toFile(), false);

        verify(logsService, Mockito.atLeastOnce()).sendLogs(eq(42), eq("1"), anyInt(),
                argThat(line -> line != null && line.contains("no argument, nested block")));
        verify(logsService, Mockito.atLeastOnce()).sendLogs(eq(42), eq("1"), anyInt(),
                argThat(line -> line != null && line.contains("on main.tf line 12")));
    }

    // Same regression as the plan case, on the apply path: apply -json's diagnostic events must
    // land in the console stream with their detail and location, not just the "Error:" header.
    @Test
    void applyForwardsTheFullDiagnosticRenderingToTheConsoleStream() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        Map<String, Object> seededChange = new HashMap<>();
        seededChange.put("address", "null_resource.fails");
        seededChange.put("status", "pending");
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of(seededChange));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        String diagnosticLine = "{\"@message\":\"Error: Missing required argument\",\"type\":\"diagnostic\","
                + "\"diagnostic\":{\"severity\":\"error\",\"summary\":\"Missing required argument\","
                + "\"detail\":\"The argument \\\"triggers\\\" is required, but no definition was found.\","
                + "\"range\":{\"filename\":\"main.tf\",\"start\":{\"line\":5,\"column\":1}}}}";

        TerraformClient jsonApplyClient = Mockito.mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(diagnosticLine);
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();

        ExecutorJobResult result = subject.apply(terraformJob, tempDir.toFile());

        assertTrue(outputOf(result).contains("The argument \"triggers\" is required, but no definition was found."),
                outputOf(result));
        assertTrue(outputOf(result).contains("on main.tf line 5"), outputOf(result));
    }

    // Same regression on the destroy path.
    @Test
    void destroyForwardsTheFullDiagnosticRenderingToTheConsoleStream() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));

        String diagnosticLine = "{\"@message\":\"Error: Provider configuration not present\",\"type\":\"diagnostic\","
                + "\"diagnostic\":{\"severity\":\"error\",\"summary\":\"Provider configuration not present\","
                + "\"detail\":\"To work with null_resource.fails its original provider configuration is required.\"}}";

        TerraformClient jsonDestroyClient = Mockito.mock(TerraformClient.class);
        when(jsonDestroyClient.destroy(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(diagnosticLine);
                    return CompletableFuture.completedFuture(false);
                });
        doReturn(jsonDestroyClient).when(subject).buildJsonEnabledDestroyClient();

        ExecutorJobResult result = subject.destroy(terraformJob, tempDir.toFile());

        assertTrue(outputOf(result).contains(
                "To work with null_resource.fails its original provider configuration is required."),
                outputOf(result));
    }

    // Regression test for the reported bug: a plan that fails late (a data source erroring after
    // the diff was already streamed) surfaced in the UI/CLI as a bare
    // "java.lang.RuntimeException: Failed to capture process output stream" - the executor's
    // catch block replaced every line Terraform had already printed with just the exception
    // message. The console output that was already collected must be preserved.
    @Test
    void planKeepsAlreadyStreamedOutputWhenTheClientFutureFails() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        String plannedChangeLine = "{\"type\":\"planned_change\",\"change\":{\"resource\":"
                + "{\"addr\":\"aws_instance.example\"},\"action\":\"create\"},"
                + "\"@message\":\"aws_instance.example: Plan to create\"}";

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(plannedChangeLine);
                    return CompletableFuture.failedFuture(
                            new RuntimeException("Failed to capture process output stream"));
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertEquals(1, result.getExitCode());
        assertTrue(outputOf(result).contains("aws_instance.example: Plan to create"), outputOf(result));
        assertTrue(outputOf(result).contains("Failed to capture process output stream"), outputOf(result));
        assertTrue(result.getOutputErrorLog().contains("Failed to capture process output stream"));
    }

    // The step output may already be a file on the scratch disk when something unchecked is thrown. The
    // result never existed, so nobody else could close the buffer.
    @Test
    void planClosesTheSpilledOutputWhenAnUncheckedExceptionEscapes() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        io.terrakube.executor.service.logs.ExecutorLogsProperties logsProperties = new io.terrakube.executor.service.logs.ExecutorLogsProperties();
        logsProperties.setStepOutputMemoryBytes(1);
        subject.setLogsProperties(logsProperties);
        TerraformJob terraformJob = createJob();
        java.io.File workingDirectory = java.nio.file.Files.createDirectory(tempDir.resolve("work")).toFile();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("a line that is more than one byte");
                    return CompletableFuture.completedFuture(true);
                });
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenThrow(new IllegalStateException("not an IOException"));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        try {
            subject.plan(terraformJob, workingDirectory, false);
        } catch (RuntimeException expected) {
            // either it escapes or it is turned into a result, the file must be gone in both cases
        }

        assertEquals(0, spooledOutputFiles(), "a step output file was left on the scratch disk");
    }

    // The spill goes next to the working directory (the executor's scratch disk), and the file lives as
    // long as the result that carries it.
    @Test
    void theOutputOfALargeStepSpillsNextToTheWorkingDirectoryAndIsDeletedWhenClosed() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        io.terrakube.executor.service.logs.ExecutorLogsProperties logsProperties = new io.terrakube.executor.service.logs.ExecutorLogsProperties();
        logsProperties.setStepOutputMemoryBytes(1);
        subject.setLogsProperties(logsProperties);
        TerraformJob terraformJob = createJob();
        java.io.File workingDirectory = java.nio.file.Files.createDirectory(tempDir.resolve("work")).toFile();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("init output line");
                    return CompletableFuture.completedFuture(true);
                });
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(0));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        ExecutorJobResult result = subject.plan(terraformJob, workingDirectory, false);

        try {
            assertEquals(1, spooledOutputFiles());
            assertTrue(outputOf(result).contains("init output line"), outputOf(result));
        } finally {
            result.getOutputBuffer().close();
        }
        assertEquals(0, spooledOutputFiles());
    }

    private long spooledOutputFiles() throws java.io.IOException {
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(tempDir)) {
            return files.filter(path -> path.getFileName().toString().startsWith("step-output-")).count();
        }
    }

    // A failure inside the -json line consumer (here: the live structured-update push blowing up)
    // must not propagate into terraform-spring-boot's process-output reader loop - that kills the
    // reader and fails the whole run with "Failed to capture process output stream", losing the
    // console output that had already been read.
    @Test
    void planSurvivesAFailureRaisedFromInsideTheJsonLineConsumer() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        Mockito.doThrow(new RuntimeException("redis is unreachable"))
                .when(planStructuredOutputService).publishPlanProgress(anyString(), anyString(), anyString(), any(), any());

        String plannedChangeLine = "{\"type\":\"planned_change\",\"change\":{\"resource\":"
                + "{\"addr\":\"aws_instance.example\"},\"action\":\"create\"},"
                + "\"@message\":\"aws_instance.example: Plan to create\"}";

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept(plannedChangeLine);
                    return CompletableFuture.completedFuture(2);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals(2, result.getExitCode());
        assertTrue(outputOf(result).contains("aws_instance.example: Plan to create"), outputOf(result));
    }

    @Test
    void aFailureBeforeAnyOutputExistedStillProducesAResult() {
        ExecutorJobResult result = subject().setError(new IllegalStateException("boom"), null);

        assertFalse(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("boom"), outputOf(result));
    }

    @Test
    void streamDrainFailureKeepsTheTerraformDiagnosticPrimaryAndCountsIt() {
        TerraformExecutorServiceImpl subject = subject();
        String realDiagnostic = "Error: Reference to undeclared input variable\n\n  on main.tf line 3\n";

        StepOutputBuffer partial = new StepOutputBuffer();
        partial.appendln(realDiagnostic.stripTrailing());
        ExecutorJobResult result = subject.setError(
                new RuntimeException("Failed to capture process output stream"), partial);

        int diagnosticIndex = outputOf(result).indexOf("undeclared input variable");
        int captureIndex = outputOf(result).indexOf("Failed to capture process output stream");
        assertTrue(diagnosticIndex >= 0, outputOf(result));
        assertTrue(captureIndex > diagnosticIndex, "real diagnostic must precede the capture note: " + outputOf(result));
        assertTrue(outputOf(result).contains("The Terraform/OpenTofu diagnostic above is the primary error."));
        assertEquals(1.0, meterRegistry.get("terrakube.executor.process.stream.drain.timeouts").counter().count());
    }

    // Each step used to pad itself with fixed sleeps (init, banner, state read, then polling the
    // log stream until it looked quiet) - over 10s of a plan and 15s of an apply doing nothing.
    // The only real requirement was that every line is out before the step reports finished,
    // which flush() now signals directly.
    @Test
    void planAndApplyFlushTheirLogsOnceAtTheEndWithoutSleeping() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        List<String> logCalls = new ArrayList<>();
        doAnswer(invocation -> logCalls.add("line")).when(logsService).sendLogs(any(), any(), anyInt(), any());
        doAnswer(invocation -> logCalls.add("flush")).when(logsService).flush();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    invocation.<Consumer<String>>getArgument(1).accept("Apply complete!");
                    return CompletableFuture.completedFuture(true);
                });
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    invocation.<Consumer<String>>getArgument(1).accept("{\"@message\":\"Plan: 0 to add\",\"type\":\"change_summary\"}");
                    return CompletableFuture.completedFuture(0);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();

        long planStart = System.nanoTime();
        ExecutorJobResult plan = subject.plan(createJob(), tempDir.toFile(), false);
        long planMs = (System.nanoTime() - planStart) / 1_000_000;
        assertEquals(0, plan.getExitCode(), outputOf(plan));
        assertTrue(planMs < 5000, "plan took " + planMs + " ms");
        assertEquals(List.of("flush"), logCalls.subList(logCalls.indexOf("flush"), logCalls.size()));

        logCalls.clear();
        long applyStart = System.nanoTime();
        ExecutorJobResult apply = subject.apply(createJob(), tempDir.toFile());
        long applyMs = (System.nanoTime() - applyStart) / 1_000_000;
        assertTrue(apply.isSuccessfulExecution(), outputOf(apply));
        assertTrue(applyMs < 5000, "apply took " + applyMs + " ms");
        assertEquals(List.of("flush"), logCalls.subList(logCalls.indexOf("flush"), logCalls.size()));
        assertTrue(logCalls.size() > 1, "apply sent no log lines");
    }

    @Test
    void planFailure_SynchronouslyDeliversDiagnostics() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("{\"type\":\"diagnostic\",\"diagnostic\":{\"severity\":\"error\",\"summary\":\"Configuration error\"}}");
                    return CompletableFuture.completedFuture(1);
                });
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        when(planStructuredOutputService.publishFinalPlanSnapshotSynchronous(any(), any(), any(), anyLong(), any(), any()))
                .thenReturn("ACKED");

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals(1, result.getExitCode());
        assertEquals("ACKED", result.getDeliveryState());
        assertNotNull(result.getDeliveryRevision());
        assertNotNull(result.getDeliveryTimestamp());
        verify(planStructuredOutputService).publishFinalPlanSnapshotSynchronous(
                eq(terraformJob.getOrganizationId()), eq(terraformJob.getJobId()), eq(terraformJob.getStepId()),
                anyLong(), any(), any());
    }

    @Test
    void destroy_SynchronouslyDeliversAndSetsState() throws Exception {
        TerraformExecutorServiceImpl subject = subjectSpy();
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));

        TerraformClient jsonDestroyClient = Mockito.mock(TerraformClient.class);
        when(jsonDestroyClient.destroy(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> lineConsumer = invocation.getArgument(1);
                    lineConsumer.accept("{\"type\":\"change_summary\",\"changes\":{\"deleted\":1}}");
                    return CompletableFuture.completedFuture(true);
                });
        doReturn(jsonDestroyClient).when(subject).buildJsonEnabledDestroyClient();
        when(applyStructuredOutputService.publishFinalApplySynchronous(any(), any(), any(), anyLong(), any(), any()))
                .thenReturn("ACKED");

        ExecutorJobResult result = subject.destroy(terraformJob, tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        assertEquals("ACKED", result.getDeliveryState());
        assertNotNull(result.getDeliveryRevision());
        assertNotNull(result.getDeliveryTimestamp());
        verify(applyStructuredOutputService).publishFinalApplySynchronous(
                eq(terraformJob.getOrganizationId()), eq(terraformJob.getJobId()), eq(terraformJob.getStepId()),
                anyLong(), any(), any());
    }

    // ----- plan artifacts (the files a plan step hands to its apply step)

    private final ArtifactPackagingService artifactPackagingService = Mockito.mock(ArtifactPackagingService.class);
    private final ArtifactRestoreService artifactRestoreService = Mockito.mock(ArtifactRestoreService.class);

    private TerraformExecutorServiceImpl artifactSubject(int planExitCode, boolean destroy) throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        subject.setArtifactServices(artifactPackagingService, artifactRestoreService);
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = Mockito.mock(TerraformClient.class);
        if (destroy) {
            when(jsonPlanClient.planDestroyDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(planExitCode));
        } else {
            when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(planExitCode));
        }
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        return subject;
    }

    private TerraformJob artifactJob(boolean multiStep) {
        TerraformJob terraformJob = createJob();
        terraformJob.setArtifactPatterns(List.of("build/**"));
        terraformJob.setMultiStepJob(multiStep);
        return terraformJob;
    }

    private ArtifactPackagingService.Result packaged() {
        return new ArtifactPackagingService.Result(ArtifactPackagingService.Status.PACKAGED, List.of("build/**"),
                new File("bundle.tar.gz"), "deadbeef", 2048, 3, List.of(), List.of("build/a.zip", "build/b.zip", "build/c.zip"));
    }

    @Test
    void aPlanWithChangesPackagesStoresAndRecordsTheArtifactsForTheApplyStep() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class))).thenReturn(packaged());
        when(terraformState.saveArtifacts(eq("org"), eq("workspace"), eq("42"), eq("1"), any(File.class)))
                .thenReturn("https://bucket/plan-artifacts/org/workspace/42/1/plan-artifacts.tar.gz");

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        assertEquals("https://bucket/plan-artifacts/org/workspace/42/1/plan-artifacts.tar.gz", terraformJob.getArtifactsUrl());
        assertEquals("deadbeef", terraformJob.getArtifactsChecksum());
        // the audit trail: how many files, how big, which checksum, which files
        assertTrue(outputOf(result).contains("Saved 3 plan artifact file(s)"));
        verify(terraformState).saveTerraformPlan(any(), any(), any(), any(), any());
        assertTrue(outputOf(result).contains("sha256 deadbeef"));
        assertTrue(outputOf(result).contains("build/a.zip, build/b.zip, build/c.zip"));
    }

    @Test
    void aLongListOfSavedFilesIsShortenedInTheOutput() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            names.add("build/f" + i);
        }
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenReturn(new ArtifactPackagingService.Result(ArtifactPackagingService.Status.PACKAGED, List.of("build/**"),
                        new File("b.tar.gz"), "deadbeef", 10, 14, List.of(), names));
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class))).thenReturn("location");

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(outputOf(result).contains("build/f9 and 4 more"));
        assertFalse(outputOf(result).contains("build/f10"));
    }

    @Test
    void theBundleIsBuiltOutsideTheCloneAndRemovedAfterwards() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        List<File> bundles = new ArrayList<>();
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class))).thenAnswer(invocation -> {
            File clone = invocation.getArgument(1);
            File bundle = invocation.getArgument(2);
            bundles.add(bundle);
            assertFalse(bundle.toPath().toAbsolutePath().startsWith(clone.toPath().toAbsolutePath()), "bundle must not sit inside the clone");
            Files.writeString(bundle.toPath(), "x");
            return packaged();
        });
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class))).thenReturn("location");

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals(1, bundles.size());
        assertFalse(bundles.get(0).exists(), "the temporary bundle is deleted once stored");
    }

    @Test
    void aPlanWithNoChangesDoesNotPackageArtifacts() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(0, false);

        ExecutorJobResult result = subject.plan(artifactJob(true), tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        verify(artifactPackagingService, never()).packageArtifacts(any(), any(), any());
    }

    @Test
    void aDestroyPlanDoesNotPackageArtifactsEvenWithChanges() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, true);

        subject.plan(artifactJob(true), tempDir.toFile(), true);

        verify(artifactPackagingService, never()).packageArtifacts(any(), any(), any());
    }

    @Test
    void aPlanThatIsTheOnlyStepDoesNotPackageArtifacts() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);

        subject.plan(artifactJob(false), tempDir.toFile(), false);

        verify(artifactPackagingService, never()).packageArtifacts(any(), any(), any());
    }

    @Test
    void aPlanWithoutArtifactPatternsDoesNotPackageAnything() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = createJob();
        terraformJob.setMultiStepJob(true);

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        verify(artifactPackagingService, never()).packageArtifacts(any(), any(), any());
        verify(terraformState, never()).saveArtifacts(any(), any(), any(), any(), any());
    }

    @Test
    void aPlanWhoseArtifactsCannotBeStoredFailsRatherThanLeavingAnApplyThatCannotRun() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class))).thenReturn(packaged());
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class)))
                .thenThrow(new TerraformStateUnavailableException("aws artifacts-write failed after 3 attempts", new RuntimeException("503")));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("could not save the plan artifacts"));
        assertEquals(null, terraformJob.getArtifactsUrl());
        // the plan can never be applied, so its file is not uploaded either
        verify(terraformState, never()).saveTerraformPlan(any(), any(), any(), any(), any());
    }

    @Test
    void aPlanFailsWhenTheStorageBackendCannotStoreArtifactsAtAll() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class))).thenReturn(packaged());
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class))).thenReturn(null);

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("cannot store plan artifacts"));
    }

    @Test
    void aPlanWhoseArtifactsExceedTheLimitsFailsWithTheReasonInTheOutput() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenThrow(new IOException("Plan artifacts are larger than the limit of 10 bytes (io.terrakube.executor.artifacts.max-bytes)."));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("max-bytes"));
        verify(terraformState, never()).saveArtifacts(any(), any(), any(), any(), any());
    }

    @Test
    void aBadArtifactPatternFailsThePlanWithAClearMessage() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenThrow(new IllegalArgumentException("Artifact pattern \"/etc/**\" must be relative to the working directory"));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertFalse(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("/etc/**"));
    }

    @Test
    void optionalPatternsThatMatchNothingWarnButDoNotFailThePlan() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenReturn(new ArtifactPackagingService.Result(ArtifactPackagingService.Status.NO_FILES_MATCHED,
                        List.of("optional:build/**"), null, null, 0, 0, List.of(), List.of()));

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("matched no files"));
        verify(terraformState, never()).saveArtifacts(any(), any(), any(), any(), any());
        assertEquals(null, terraformJob.getArtifactsUrl());
    }

    @Test
    void matchedSymbolicLinksAreReportedInThePlanOutput() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenReturn(new ArtifactPackagingService.Result(ArtifactPackagingService.Status.PACKAGED, List.of("build/**"),
                        new File("b.tar.gz"), "deadbeef", 10, 1, List.of("build/link.zip"), List.of("build/a.zip")));
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class))).thenReturn("location");

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(outputOf(result).contains("build/link.zip"));
    }

    private void stubArtifactApplyCollaborators() throws Exception {
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(applyStructuredOutputService.seedFromPlan("org", "42")).thenReturn(List.of());
        when(terraformClient.show(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.statePull(any(TerraformProcessData.class), any(Consumer.class), any(Consumer.class)))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(terraformClient.output(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(true));
    }

    private TerraformExecutorServiceImpl applySubject(boolean applySucceeds) throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        subject.setArtifactServices(artifactPackagingService, artifactRestoreService);
        stubArtifactApplyCollaborators();
        TerraformClient jsonApplyClient = mock(TerraformClient.class);
        when(jsonApplyClient.apply(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(applySucceeds));
        doReturn(jsonApplyClient).when(subject).buildJsonEnabledApplyClient();
        return subject;
    }

    @Test
    void anApplyRestoresThePlansArtifactsBeforeInitAndDeletesThemAfterASuccessfulApply() throws Exception {
        TerraformExecutorServiceImpl subject = applySubject(true);
        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenReturn(new ArtifactRestoreService.Result(true, 3, "deadbeef"));

        ExecutorJobResult result = subject.apply(createJob(), tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        assertTrue(outputOf(result).contains("Restored 3 plan artifact file(s) before apply (sha256 deadbeef)"));
        InOrder order = Mockito.inOrder(artifactRestoreService, terraformClient, terraformState);
        order.verify(artifactRestoreService).restore(any(TerraformJob.class), any(File.class), any(File.class));
        order.verify(terraformClient).init(any(TerraformProcessData.class), any(Consumer.class), any());
        order.verify(terraformState).deleteArtifacts("org", "workspace", "42");
    }

    @Test
    void aFailedApplyKeepsTheArtifactsSoTheStepCanBeDispatchedAgain() throws Exception {
        TerraformExecutorServiceImpl subject = applySubject(false);
        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenReturn(new ArtifactRestoreService.Result(true, 3, "deadbeef"));

        ExecutorJobResult result = subject.apply(createJob(), tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        verify(terraformState, never()).deleteArtifacts(any(), any(), any());
    }

    @Test
    void anApplyWithNothingToRestoreRunsAsBeforeAndDeletesNothing() throws Exception {
        TerraformExecutorServiceImpl subject = applySubject(true);
        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenReturn(ArtifactRestoreService.Result.NOTHING);

        ExecutorJobResult result = subject.apply(createJob(), tempDir.toFile());

        assertTrue(result.isSuccessfulExecution());
        verify(terraformClient).init(any(TerraformProcessData.class), any(Consumer.class), any());
        verify(terraformState, never()).deleteArtifacts(any(), any(), any());
    }

    @Test
    void anApplyWhoseArtifactsFailVerificationFailsBeforeAnythingElseRuns() throws Exception {
        TerraformExecutorServiceImpl subject = applySubject(true);
        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenThrow(new ArtifactVerificationException("Plan artifacts checksum mismatch"));

        ExecutorJobResult result = subject.apply(createJob(), tempDir.toFile());

        assertFalse(result.isSuccessfulExecution());
        assertTrue(result.getOutputErrorLog().contains("Plan artifacts could not be restored"));
        assertTrue(result.getOutputErrorLog().contains("checksum mismatch"));
        verify(terraformClient, never()).init(any(TerraformProcessData.class), any(Consumer.class), any());
        verify(terraformState, never()).deleteArtifacts(any(), any(), any());
    }

    private double artifactCount(String outcome) {
        io.micrometer.core.instrument.Counter counter = meterRegistry.find("terrakube.executor.artifacts").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void savedArtifactsAreCountedAndTheirCompressedSizeRecorded() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class))).thenReturn(packaged());
        when(terraformState.saveArtifacts(anyString(), anyString(), anyString(), anyString(), any(File.class))).thenReturn("location");

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals(1, artifactCount("saved"));
        io.micrometer.core.instrument.DistributionSummary bytes = meterRegistry.find("terrakube.executor.artifacts.bytes").tag("outcome", "saved").summary();
        assertEquals(2048, bytes.totalAmount());
    }

    @Test
    void aFailureToSaveArtifactsIsCountedSeparately() throws Exception {
        TerraformExecutorServiceImpl subject = artifactSubject(2, false);
        TerraformJob terraformJob = artifactJob(true);
        when(artifactPackagingService.packageArtifacts(eq(terraformJob), any(File.class), any(File.class)))
                .thenThrow(new IOException("larger than the limit"));

        subject.plan(terraformJob, tempDir.toFile(), false);

        assertEquals(1, artifactCount("save_failed"));
        assertEquals(0, artifactCount("saved"));
    }

    @Test
    void restoresAndRestoreFailuresAreCounted() throws Exception {
        TerraformExecutorServiceImpl subject = applySubject(true);
        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenReturn(new ArtifactRestoreService.Result(true, 3, "deadbeef"));
        subject.apply(createJob(), tempDir.toFile());
        assertEquals(1, artifactCount("restored"));

        when(artifactRestoreService.restore(any(TerraformJob.class), any(File.class), any(File.class)))
                .thenThrow(new ArtifactVerificationException("checksum mismatch"));
        subject.apply(createJob(), tempDir.toFile());
        assertEquals(1, artifactCount("restore_failed"));
    }

    // Step output travels in a buffer that may have moved to a file.
    private static String outputOf(ExecutorJobResult result) {
        return result.getOutputBuffer().toString();
    }

    @Test
    void planWritesPlanJsonBeforeSaveTerraformPlanEvenWhenNoPoliciesAreAttached() throws Exception {
        TerraformExecutorServiceImpl subject = spy(subject());
        TerraformJob terraformJob = createJob();

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(2));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        when(planStructuredOutputService.getPlanAsJson(eq(terraformJob), any(File.class)))
                .thenReturn("{\"format_version\":\"1.2\",\"resource_changes\":[]}");

        List<String> capturedPlanJson = new ArrayList<>();
        when(terraformState.saveTerraformPlan(eq("org"), eq("workspace"), eq("42"), eq("1"), any(File.class)))
                .thenAnswer(invocation -> {
                    File workingDir = invocation.getArgument(4);
                    File planJson = new File(workingDir, "plan.json");
                    assertTrue(planJson.exists(), "plan.json must exist before saveTerraformPlan runs");
                    capturedPlanJson.add(Files.readString(planJson.toPath()));
                    return "https://storage.example/tfstate/org/workspace/42/1/terraformLibrary.tfPlan";
                });

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        assertEquals(List.of("{\"format_version\":\"1.2\",\"resource_changes\":[]}"), capturedPlanJson);
        assertEquals("https://storage.example/tfstate/org/workspace/42/1/terraformLibrary.tfPlan", result.getPlanFile());
    }

    @Test
    void planReusesWrittenPlanJsonForInlineOpaEvaluationWithoutRecomputing() throws Exception {
        io.terrakube.executor.service.opa.OpaExecutorService opaService = mock(io.terrakube.executor.service.opa.OpaExecutorService.class);
        TerraformExecutorServiceImpl subject = spy(subject());
        subject.opaExecutorService = opaService;
        TerraformJob terraformJob = createJob();
        io.terrakube.executor.service.mode.PolicyContext policy = new io.terrakube.executor.service.mode.PolicyContext();
        policy.setPolicyId("policy-1");
        terraformJob.setPolicyList(List.of(policy));

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(2));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        when(planStructuredOutputService.getPlanAsJson(eq(terraformJob), any(File.class)))
                .thenReturn("{\"format_version\":\"1.2\"}");
        when(opaService.evaluateAllPolicies(eq(terraformJob), any(File.class), any(File.class), Mockito.isNull(), any()))
                .thenReturn(List.of());

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        verify(planStructuredOutputService, Mockito.times(1)).getPlanAsJson(eq(terraformJob), any(File.class));
        verify(opaService).evaluateAllPolicies(eq(terraformJob), any(File.class),
                argThat(file -> file.exists() && "plan.json".equals(file.getName())), Mockito.isNull(), any());
    }

    @Test
    void planEvaluatesInfracostAndForwardsOpaDataFileToOpaEvaluation() throws Exception {
        io.terrakube.executor.service.opa.OpaExecutorService opaService = mock(io.terrakube.executor.service.opa.OpaExecutorService.class);
        io.terrakube.executor.service.infracost.InfracostExecutorService infracostService = mock(io.terrakube.executor.service.infracost.InfracostExecutorService.class);
        TerraformExecutorServiceImpl subject = spy(subject());
        subject.opaExecutorService = opaService;
        subject.setInfracostExecutorService(infracostService);
        TerraformJob terraformJob = createJob();
        io.terrakube.executor.service.mode.PolicyContext policy = new io.terrakube.executor.service.mode.PolicyContext();
        policy.setPolicyId("policy-1");
        terraformJob.setPolicyList(List.of(policy));

        File infracostOpaDataFile = Files.writeString(tempDir.resolve("infracost-opa-data.json"), "{\"infracost\":{\"totalMonthlyCost\":350.00}}").toFile();
        when(infracostService.evaluateCost(eq(terraformJob), any(File.class), any(File.class), any()))
                .thenReturn(io.terrakube.executor.service.infracost.InfracostResult.builder()
                        .status(io.terrakube.executor.service.infracost.InfracostResult.Status.SUCCESS)
                        .infracostOpaDataFile(infracostOpaDataFile)
                        .build());

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient jsonPlanClient = mock(TerraformClient.class);
        when(jsonPlanClient.planDetailExitCode(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(2));
        doReturn(jsonPlanClient).when(subject).buildJsonEnabledPlanClient();
        when(planStructuredOutputService.getPlanAsJson(eq(terraformJob), any(File.class)))
                .thenReturn("{\"format_version\":\"1.2\"}");
        when(opaService.evaluateAllPolicies(eq(terraformJob), any(File.class), any(File.class), eq(infracostOpaDataFile), any()))
                .thenReturn(List.of());

        ExecutorJobResult result = subject.plan(terraformJob, tempDir.toFile(), false);

        assertTrue(result.isSuccessfulExecution());
        verify(infracostService).evaluateCost(eq(terraformJob), any(File.class),
                argThat(file -> file.exists() && "plan.json".equals(file.getName())), any());
        verify(opaService).evaluateAllPolicies(eq(terraformJob), any(File.class),
                argThat(file -> file.exists() && "plan.json".equals(file.getName())),
                eq(infracostOpaDataFile), any());
    }

    @Test
    void planStripsPrivateExtensionRepoTokenFromTerraformEnvironmentWithoutMutatingJob() throws Exception {
        TerraformExecutorServiceImpl subject = subject();
        TerraformJob terraformJob = createJob();
        terraformJob.getEnvironmentVariables().put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", "secret-extension-token");
        terraformJob.getEnvironmentVariables().put("NORMAL_VAR", "visible-value");

        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(false));

        subject.plan(terraformJob, tempDir.toFile(), false);

        ArgumentCaptor<TerraformProcessData> dataCaptor = ArgumentCaptor.forClass(TerraformProcessData.class);
        verify(terraformClient).init(dataCaptor.capture(), any(), any());
        Map<String, String> tfEnv = dataCaptor.getValue().getTerraformEnvironmentVariables();
        assertTrue(tfEnv.containsKey("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN"));
        assertNull(tfEnv.get("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN"),
                "TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN must be mapped to null so ProcessLauncher unsets it");
        assertEquals("visible-value", tfEnv.get("NORMAL_VAR"));
        // Job's map stays intact during execution so post-operation (after/onFailure) script hooks can still clone toolsRepository
        assertEquals("secret-extension-token",
                terraformJob.getEnvironmentVariables().get("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void scopesRemoteStateConfigToPlanOrApply(boolean plan) throws Exception {
        var subject = spy(subject());
        var job = createJob();
        var security = Mockito.mock(io.terrakube.executor.service.workspace.security.WorkspaceSecurity.class);
        org.springframework.test.util.ReflectionTestUtils.setField(subject, "workspaceSecurity", security);
        Path config = Files.createTempFile(tempDir, "state", ".tfrc");
        when(security.remoteStateCredentials(job)).thenReturn(config);
        when(terraformClient.init(any(TerraformProcessData.class), any(Consumer.class), any()))
                .thenReturn(CompletableFuture.completedFuture(true));
        TerraformClient client = Mockito.mock(TerraformClient.class);
        var captured = new java.util.concurrent.atomic.AtomicReference<TerraformProcessData>();
        org.mockito.stubbing.Answer<Object> check = invocation -> {
            TerraformProcessData data = invocation.getArgument(0);
            captured.set(data);
            assertEquals(config.toString(), data.getTerraformEnvironmentVariables().get("TF_CLI_CONFIG_FILE"));
            assertTrue(Files.exists(config));
            return CompletableFuture.failedFuture(new java.io.IOException("test command failed"));
        };
        if (plan) {
            when(client.planDetailExitCode(any(), any(), any())).thenAnswer(check);
            doReturn(client).when(subject).buildJsonEnabledPlanClient();
            subject.plan(job, tempDir.toFile(), false);
        } else {
            when(client.apply(any(), any(), any())).thenAnswer(check);
            doReturn(client).when(subject).buildJsonEnabledApplyClient();
            subject.apply(job, tempDir.toFile());
        }
        assertNotNull(captured.get());
        assertNull(captured.get().getTerraformEnvironmentVariables().get("TF_CLI_CONFIG_FILE"));
        assertFalse(Files.exists(config));
    }
}
