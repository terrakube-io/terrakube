package io.terrakube.executor.service.executor;

import io.terrakube.common.credentials.AwsWebIdentity;
import io.terrakube.executor.configuration.ExecutorFlagsProperties;
import io.terrakube.executor.service.mode.Command;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.scripts.ScriptEngineService;
import io.terrakube.executor.service.scripts.ScriptType;
import io.terrakube.executor.service.shutdown.ShutdownServiceImpl;
import io.terrakube.executor.service.status.JobCancelledBeforeStartException;
import io.terrakube.executor.service.status.UpdateJobStatus;
import io.terrakube.executor.service.terraform.ContextRevision;
import io.terrakube.executor.service.terraform.TerraformExecutor;
import io.terrakube.executor.service.workspace.SetupWorkspace;
import io.terrakube.executor.service.workspace.WorkspaceException;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ExecutorJobImplTest {

    @TempDir
    Path tempDir;

    private final SetupWorkspace setupWorkspace = Mockito.mock(SetupWorkspace.class);
    private final TerraformExecutor terraformExecutor = Mockito.mock(TerraformExecutor.class);
    private final UpdateJobStatus updateJobStatus = Mockito.mock(UpdateJobStatus.class);
    private final ExecutorFlagsProperties executorFlagsProperties = new ExecutorFlagsProperties();
    private final ShutdownServiceImpl shutdownService = Mockito.mock(ShutdownServiceImpl.class);
    private final ScriptEngineService scriptEngineService = Mockito.mock(ScriptEngineService.class);
    private final JobExecutionWatchdog jobExecutionWatchdog = Mockito.mock(JobExecutionWatchdog.class);
    private final ExecutorCapacityGate executorCapacityGate = Mockito.mock(ExecutorCapacityGate.class);
    private final RedisTemplate<String, Object> redisTemplate = Mockito.mock(RedisTemplate.class);
    private final List<Object> publishedEvents = new ArrayList<>();
    private final ApplicationEventPublisher eventPublisher = publishedEvents::add;

    private ExecutorJobImpl subject(ApplicationEventPublisher publisher) {
        return new ExecutorJobImpl(setupWorkspace, terraformExecutor, updateJobStatus, executorFlagsProperties,
                shutdownService, scriptEngineService, publisher, jobExecutionWatchdog, executorCapacityGate, redisTemplate);
    }

    private TerraformJob createJob(String type) {
        TerraformJob job = new TerraformJob();
        job.setJobId("42");
        job.setStepId("1");
        job.setOrganizationId("org");
        job.setWorkspaceId("workspace");
        job.setType(type);
        // Skips commitHash.info lookup so the test doesn't need a real git working dir.
        job.setBranch("remote-content");
        job.setEnvironmentVariables(new HashMap<>());
        job.setVariables(new HashMap<>());
        return job;
    }

    @SuppressWarnings("unchecked")
    private ReadinessState stateAt(int index) {
        return ((AvailabilityChangeEvent<ReadinessState>) publishedEvents.get(index)).getState();
    }

    @Test
    void togglesReadinessWatchdogAndCapacityGateAroundASuccessfulJob() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        ExecutorJobResult result = new ExecutorJobResult();
        result.setSuccessfulExecution(true);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenReturn(result);

        subject(eventPublisher).createJob(job);

        assertEquals(1, publishedEvents.size());
        assertEquals(ReadinessState.ACCEPTING_TRAFFIC, stateAt(0));

        InOrder inOrder = inOrder(jobExecutionWatchdog, updateJobStatus, executorCapacityGate);
        inOrder.verify(jobExecutionWatchdog).markBusy(job);
        inOrder.verify(updateJobStatus).setCompletedStatus(eq(true), anyBoolean(), anyInt(), eq(job), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
        inOrder.verify(jobExecutionWatchdog).markFree();
        inOrder.verify(executorCapacityGate).release();
    }

    @Test
    void contextRevisionsCarryTheDispatchEpochOnlyWhileTheJobRuns() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.setJobId("revision-42");
        job.setExecutionEpoch(1_760_371_234_567L);
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        List<Long> duringRun = new ArrayList<>();
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenAnswer(invocation -> {
            duringRun.add(ContextRevision.next("revision-42"));
            return new ExecutorJobResult();
        });

        subject(eventPublisher).createJob(job);

        assertEquals(List.of(1_760_371_234_567L * ContextRevision.SCALE + 1), duringRun);
        // Ended: a later write falls back to this executor's clock instead of the finished execution.
        long floor = System.currentTimeMillis() * ContextRevision.SCALE;
        assertTrue(ContextRevision.next("revision-42") > floor);
        ContextRevision.end("revision-42", 0);
    }

    @Test
    void publishesTheExecutorAvailableDoorbellAfterASuccessfulJob() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        ExecutorJobResult result = new ExecutorJobResult();
        result.setSuccessfulExecution(true);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenReturn(result);

        ApplicationEventPublisher orderingPublisher = Mockito.mock(ApplicationEventPublisher.class);
        subject(orderingPublisher).createJob(job);

        InOrder inOrder = inOrder(orderingPublisher, executorCapacityGate, redisTemplate);
        inOrder.verify(orderingPublisher).publishEvent(any(AvailabilityChangeEvent.class));
        inOrder.verify(executorCapacityGate).release();
        inOrder.verify(redisTemplate).convertAndSend("terrakube:executor-available", "");
    }

    @Test
    void doesNotPublishTheDoorbellInEphemeralModeSinceThePodIsShuttingDownAnyway() throws Exception {
        executorFlagsProperties.setEphemeral(true);
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(terraformExecutor.plan(any(), any(), anyBoolean())).thenReturn(new ExecutorJobResult());

        subject(eventPublisher).createJob(job);

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void doesNotRestoreReadinessInEphemeralModeSinceThePodIsShuttingDownAnyway() throws Exception {
        executorFlagsProperties.setEphemeral(true);
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(terraformExecutor.plan(any(), any(), anyBoolean())).thenReturn(new ExecutorJobResult());

        subject(eventPublisher).createJob(job);

        assertTrue(publishedEvents.isEmpty());
        verify(jobExecutionWatchdog).markFree();
        verify(executorCapacityGate).release();
        verify(shutdownService).shutdownApplication();
    }

    @Test
    void aReadinessListenerThrowingNeverBlocksJobExecutionOrLeavesThePodMarkedBusy() throws Exception {
        ApplicationEventPublisher throwingPublisher = event -> {
            throw new RuntimeException("listener exploded");
        };
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        ExecutorJobResult result = new ExecutorJobResult();
        result.setSuccessfulExecution(true);
        when(terraformExecutor.plan(any(), any(), anyBoolean())).thenReturn(result);

        subject(throwingPublisher).createJob(job);

        verify(jobExecutionWatchdog).markBusy(job);
        verify(jobExecutionWatchdog).markFree();
        verify(executorCapacityGate).release();
        verify(updateJobStatus).setCompletedStatus(eq(true), anyBoolean(), anyInt(), eq(job), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
    }

    @Test
    void marksBusyBeforeWorkspaceSetupSoAFailureStillCountsAsBusyThenFreeThenGateReleased() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        when(setupWorkspace.prepareWorkspace(job)).thenThrow(new io.terrakube.executor.service.workspace.WorkspaceException(new RuntimeException("boom")));

        subject(eventPublisher).createJob(job);

        assertEquals(1, publishedEvents.size());
        assertEquals(ReadinessState.ACCEPTING_TRAFFIC, stateAt(0));
        InOrder inOrder = inOrder(jobExecutionWatchdog, updateJobStatus, executorCapacityGate);
        inOrder.verify(jobExecutionWatchdog).markBusy(job);
        inOrder.verify(updateJobStatus).setCompletedStatus(eq(false), eq(false), eq(-1), eq(job), any(io.terrakube.executor.service.logs.StepOutputBuffer.class), any(), any(), any());
        inOrder.verify(jobExecutionWatchdog).markFree();
        inOrder.verify(executorCapacityGate).release();
        verifyNoMoreInteractions(terraformExecutor);
    }

    @Test
    void marksJobFailedAndReleasesGateWhenTerraformExecutorThrowsUnexpectedly() throws Exception {
        // Regression test: an unexpected exception from deep inside the terraform executor (e.g.
        // the terraform/tofu binary download failing) used to propagate out of this @Async method
        // uncaught - Spring's SimpleAsyncUncaughtExceptionHandler just logs it, and the job was
        // left stuck "running" forever with nothing to retry it, and (before this capacity gate
        // existed) the pod would also have stayed permanently unable to accept new work.
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(terraformExecutor.plan(any(), any(), anyBoolean()))
                .thenThrow(new RuntimeException("406 Not Acceptable from GET https://releases.hashicorp.com/terraform/index.json"));

        subject(eventPublisher).createJob(job);

        assertEquals(1, publishedEvents.size());
        assertEquals(ReadinessState.ACCEPTING_TRAFFIC, stateAt(0));

        InOrder inOrder = inOrder(jobExecutionWatchdog, updateJobStatus, executorCapacityGate);
        inOrder.verify(jobExecutionWatchdog).markBusy(job);
        inOrder.verify(updateJobStatus).setCompletedStatus(eq(false), eq(false), eq(-1), eq(job), any(io.terrakube.executor.service.logs.StepOutputBuffer.class), any(), any(), any());
        inOrder.verify(jobExecutionWatchdog).markFree();
        inOrder.verify(executorCapacityGate).release();
    }

    @Test
    void skipsAJobCancelledBeforeItStartsWithoutRunningOrReportingIt() throws Exception {
        TerraformJob job = createJob("terraformApply");
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(tempDir.toFile());
        doThrow(new JobCancelledBeforeStartException("42")).when(updateJobStatus).setRunningStatus(eq(job), any());

        subject(eventPublisher).createJob(job);

        verifyNoInteractions(terraformExecutor);
        verify(updateJobStatus, never()).setCompletedStatus(anyBoolean(), anyBoolean(), anyInt(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any());
        verify(jobExecutionWatchdog).markFree();
        verify(executorCapacityGate).release();
    }

    @Test
    void streamsCustomScriptsOutputThroughLogsService() throws Exception {
        TerraformJob job = createJob("customScripts");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);

        io.terrakube.executor.service.logs.ProcessLogs mockProcessLogs = Mockito.mock(io.terrakube.executor.service.logs.ProcessLogs.class);
        ExecutorJobImpl subjectWithLogs = new ExecutorJobImpl(
                setupWorkspace, terraformExecutor, updateJobStatus, executorFlagsProperties,
                shutdownService, scriptEngineService, eventPublisher, jobExecutionWatchdog,
                executorCapacityGate, redisTemplate, null, mockProcessLogs);

        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenAnswer(invocation -> {
            java.util.function.Consumer<String> consumer = invocation.getArgument(3);
            consumer.accept("line 1 of script");
            consumer.accept("line 2 of script");
            return true;
        });

        java.util.concurrent.atomic.AtomicReference<String> savedOutput = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<io.terrakube.executor.service.logs.StepOutputBuffer> savedBuffer = new java.util.concurrent.atomic.AtomicReference<>();
        Mockito.doAnswer(invocation -> {
            io.terrakube.executor.service.logs.StepOutputBuffer buffer = invocation.getArgument(4);
            savedBuffer.set(buffer);
            savedOutput.set(buffer.toString());
            return null;
        }).when(updateJobStatus).setCompletedStatus(
                eq(true), eq(false), eq(0), eq(job),
                any(io.terrakube.executor.service.logs.StepOutputBuffer.class), any(), any(), any(), anyBoolean(), any(), any(), any());

        subjectWithLogs.createJob(job);

        verify(mockProcessLogs).sendLogs(eq(42), eq("1"), eq(1), eq("line 1 of script"));
        verify(mockProcessLogs).sendLogs(eq(42), eq("1"), eq(2), eq("line 2 of script"));
        assertEquals("line 1 of script\nline 2 of script\n", savedOutput.get());
        // The buffer is released once the output has been saved.
        assertEquals("", savedBuffer.get().toString());
    }

    @Test
    void cleansTerraformCredentialsAfterSuccessfulJob() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        ExecutorJobResult result = new ExecutorJobResult();
        result.setSuccessfulExecution(true);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenReturn(result);

        WorkspaceSecurity mockSecurity = Mockito.mock(WorkspaceSecurity.class);
        ExecutorJobImpl subjectWithSecurity = new ExecutorJobImpl(
                setupWorkspace, terraformExecutor, updateJobStatus, executorFlagsProperties,
                shutdownService, scriptEngineService, eventPublisher, jobExecutionWatchdog,
                executorCapacityGate, redisTemplate, null, null, mockSecurity);

        subjectWithSecurity.createJob(job);

        verify(mockSecurity).cleanTerraformCredentials();
    }

    @Test
    void cleansTerraformCredentialsWhenJobExecutionFails() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false)))
                .thenThrow(new RuntimeException("Crash during plan"));

        WorkspaceSecurity mockSecurity = Mockito.mock(WorkspaceSecurity.class);
        ExecutorJobImpl subjectWithSecurity = new ExecutorJobImpl(
                setupWorkspace, terraformExecutor, updateJobStatus, executorFlagsProperties,
                shutdownService, scriptEngineService, eventPublisher, jobExecutionWatchdog,
                executorCapacityGate, redisTemplate, null, null, mockSecurity);

        subjectWithSecurity.createJob(job);

        verify(mockSecurity).cleanTerraformCredentials();
    }

    @Test
    void cleansTerraformCredentialsWhenWorkspacePreparationFails() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.setAwsProviderIdentities(Map.of("hub", new AwsWebIdentity("arn:aws:iam::111111111111:role/hub", "token")));
        when(setupWorkspace.prepareWorkspace(job)).thenThrow(new WorkspaceException(new RuntimeException("Cannot prepare")));

        WorkspaceSecurity mockSecurity = Mockito.mock(WorkspaceSecurity.class);
        ExecutorJobImpl subjectWithSecurity = new ExecutorJobImpl(
                setupWorkspace, terraformExecutor, updateJobStatus, executorFlagsProperties,
                shutdownService, scriptEngineService, eventPublisher, jobExecutionWatchdog,
                executorCapacityGate, redisTemplate, null, null, mockSecurity);

        subjectWithSecurity.createJob(job);

        assertNull(job.getAwsProviderIdentities());
        verify(mockSecurity).cleanTerraformCredentials();
    }

    private TerraformJob createScriptJob(String type) {
        TerraformJob job = createJob(type);
        job.setTerraformVersion("1.9.0");
        Command command = new Command();
        command.setRuntime(ScriptType.BASH);
        command.setScript("terraform version");
        command.setPriority(100);
        job.setCommandList(List.of(command));
        return job;
    }

    @Test
    void installsTheJobsTerraformVersionBeforeRunningCustomScripts() throws Exception {
        TerraformJob job = createScriptJob("customScripts");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenReturn(true);

        subject(eventPublisher).createJob(job);

        // On a fresh executor the binary is only on the scripts' PATH if it was installed first.
        InOrder inOrder = inOrder(terraformExecutor, scriptEngineService);
        inOrder.verify(terraformExecutor).installBinary(job);
        inOrder.verify(scriptEngineService).execute(eq(job), eq(job.getCommandList()), eq(workDir), any());
        verify(updateJobStatus).setCompletedStatus(eq(true), anyBoolean(), anyInt(), eq(job), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
    }

    @Test
    void installsTheJobsVersionBeforeRunningApprovalCommands() throws Exception {
        TerraformJob job = createScriptJob("approval");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenReturn(true);

        subject(eventPublisher).createJob(job);

        InOrder inOrder = inOrder(terraformExecutor, scriptEngineService);
        inOrder.verify(terraformExecutor).installBinary(job);
        inOrder.verify(scriptEngineService).execute(eq(job), any(), eq(workDir), any());
    }

    @Test
    void doesNotInstallAnythingForAStepWithNoCommands() throws Exception {
        TerraformJob job = createJob("approval");
        job.setTerraformVersion("1.9.0");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenReturn(true);

        subject(eventPublisher).createJob(job);

        verify(terraformExecutor, never()).installBinary(any());
    }

    @Test
    void stillRunsTheScriptsWhenTheBinaryCannotBeInstalled() throws Exception {
        TerraformJob job = createScriptJob("customScripts");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        doThrow(new IOException("Could not fetch the Terraform releases list")).when(terraformExecutor).installBinary(job);
        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenReturn(true);

        java.util.concurrent.atomic.AtomicReference<String> savedOutput = new java.util.concurrent.atomic.AtomicReference<>();
        Mockito.doAnswer(invocation -> {
            savedOutput.set(invocation.getArgument(4).toString());
            return null;
        }).when(updateJobStatus).setCompletedStatus(
                anyBoolean(), anyBoolean(), anyInt(), eq(job),
                any(io.terrakube.executor.service.logs.StepOutputBuffer.class), any(), any(), any(), anyBoolean(), any(), any(), any());

        subject(eventPublisher).createJob(job);

        // A script that doesn't call terraform must not fail because the binary couldn't be fetched,
        // but the step output says why terraform may be missing.
        verify(scriptEngineService).execute(eq(job), any(), eq(workDir), any());
        verify(updateJobStatus).setCompletedStatus(eq(true), anyBoolean(), anyInt(), eq(job), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
        assertTrue(savedOutput.get().contains("Unable to install Terraform 1.9.0"), savedOutput.get());
    }

    @Test
    void ignoresWorkspaceOptInEnvVarAndClearsAccessTokenAfterWorkspacePreparation() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.setAccessToken("sensitive-vcs-token");
        job.setVcsType("GITHUB");
        job.getEnvironmentVariables().put("TERRAKUBE_EXPOSE_VCS_TOKEN_TO_SCRIPTS", "true");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);

        AtomicReference<String> tokenSeenDuringExecution = new AtomicReference<>();
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenAnswer(invocation -> {
            tokenSeenDuringExecution.set(job.getAccessToken());
            return new ExecutorJobResult();
        });

        subject(eventPublisher).createJob(job);

        assertNull(tokenSeenDuringExecution.get(), "Workspace env var must not bypass accessToken scrubbing");
        assertNull(job.getAccessToken(), "AccessToken must remain null after job completion");
    }

    @Test
    void retainsAccessTokenDuringExecutionOnlyWhenPlatformOptInIsSet() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.setAccessToken("sensitive-vcs-token");
        job.setVcsType("GITHUB");
        job.setExposeVcsTokenToScripts(true);
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);

        AtomicReference<String> tokenSeenDuringExecution = new AtomicReference<>();
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenAnswer(invocation -> {
            tokenSeenDuringExecution.set(job.getAccessToken());
            return new ExecutorJobResult();
        });

        subject(eventPublisher).createJob(job);

        assertEquals("sensitive-vcs-token", tokenSeenDuringExecution.get(), "AccessToken should be retained when platform opt-in is set");
        assertNull(job.getAccessToken(), "AccessToken must be cleared in finally block after job completes");
    }

    @Test
    void clearsAccessTokenForSshEvenWhenPlatformOptInIsSet() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.setAccessToken("-----BEGIN OPENSSH PRIVATE KEY-----...");
        job.setVcsType("SSH~id_rsa");
        job.setExposeVcsTokenToScripts(true);
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);

        AtomicReference<String> tokenSeenDuringExecution = new AtomicReference<>();
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenAnswer(invocation -> {
            tokenSeenDuringExecution.set(job.getAccessToken());
            return new ExecutorJobResult();
        });

        subject(eventPublisher).createJob(job);

        assertNull(tokenSeenDuringExecution.get(), "SSH private key must never be exposed as accessToken");
        assertNull(job.getAccessToken());
    }

    @Test
    void scrubsPrivateExtensionRepoTokenInFinally() throws Exception {
        TerraformJob job = createJob("terraformPlan");
        job.getEnvironmentVariables().put("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", "extension-token");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenReturn(new ExecutorJobResult());

        subject(eventPublisher).createJob(job);

        assertFalse(job.getEnvironmentVariables().containsKey("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN"),
                "TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN must be scrubbed from job environment variables");
    }

    @Test
    void flushesLogsBeforeClearingTokenManagerInFinallyOnScriptExecution() throws Exception {
        io.terrakube.executor.service.logs.ProcessLogs logsService =
                Mockito.mock(io.terrakube.executor.service.logs.ProcessLogs.class);
        io.terrakube.executor.service.workspace.security.ExecutorTokenManager tokenManager =
                Mockito.mock(io.terrakube.executor.service.workspace.security.ExecutorTokenManager.class);

        ExecutorJobImpl subject = new ExecutorJobImpl(setupWorkspace, terraformExecutor, updateJobStatus,
                executorFlagsProperties, shutdownService, scriptEngineService, eventPublisher,
                jobExecutionWatchdog, executorCapacityGate, redisTemplate, null, logsService);
        subject.setExecutorTokenManager(tokenManager);

        TerraformJob job = createJob("customScripts");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        when(scriptEngineService.execute(eq(job), any(), eq(workDir), any())).thenReturn(true);

        subject.createJob(job);

        InOrder inOrder = inOrder(logsService, jobExecutionWatchdog, tokenManager);
        inOrder.verify(logsService).flush();
        inOrder.verify(jobExecutionWatchdog).markFree();
        inOrder.verify(tokenManager).clear();
    }

    @Test
    void marksWatchdogFreeBeforeClearingTokenManagerInFinally() throws Exception {
        io.terrakube.executor.service.workspace.security.ExecutorTokenManager tokenManager =
                Mockito.mock(io.terrakube.executor.service.workspace.security.ExecutorTokenManager.class);

        ExecutorJobImpl subject = subject(eventPublisher);
        subject.setExecutorTokenManager(tokenManager);

        TerraformJob job = createJob("terraformPlan");
        File workDir = tempDir.toFile();
        when(setupWorkspace.prepareWorkspace(job)).thenReturn(workDir);
        ExecutorJobResult result = new ExecutorJobResult();
        result.setSuccessfulExecution(true);
        when(terraformExecutor.plan(eq(job), eq(workDir), eq(false))).thenReturn(result);

        subject.createJob(job);

        InOrder inOrder = inOrder(jobExecutionWatchdog, tokenManager, executorCapacityGate);
        inOrder.verify(jobExecutionWatchdog).markBusy(job);
        inOrder.verify(jobExecutionWatchdog).markFree();
        inOrder.verify(tokenManager).clear();
        inOrder.verify(executorCapacityGate).release();
    }
}
