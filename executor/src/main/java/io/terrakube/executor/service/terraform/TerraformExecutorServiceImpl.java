package io.terrakube.executor.service.terraform;

import io.terrakube.executor.service.workspace.AwsProviderConfigFiles;
import com.diogonunes.jcolor.AnsiFormat;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.executor.configuration.ExecutorFlagsProperties;
import io.terrakube.executor.configuration.StructuredOutputProperties;
import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.service.artifact.ArtifactPackagingService;
import io.terrakube.executor.service.artifact.ArtifactRestoreService;
import io.terrakube.executor.service.infracost.InfracostExecutorService;
import io.terrakube.executor.service.infracost.InfracostResult;
import io.terrakube.executor.service.executor.ExecutorJobResult;
import io.terrakube.executor.service.logs.ExecutorLogsProperties;
import io.terrakube.executor.service.logs.LogsConsumer;
import io.terrakube.executor.service.logs.ProcessLogs;
import io.terrakube.executor.service.logs.StepOutputArchiveService;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.scripts.ScriptEngineService;
import io.terrakube.executor.service.terraform.cache.BinaryArchiveLocator;
import io.terrakube.executor.service.terraform.cache.BinaryCacheRecoveryException;
import io.terrakube.executor.service.terraform.cache.BinaryCacheRecoveryService;
import io.terrakube.executor.service.terraform.structured.StructuredOutputPersistenceQueue;
import io.terrakube.terraform.TerraformClient;
import io.terrakube.terraform.TerraformDownloader;
import io.terrakube.terraform.TerraformProcessData;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.executor.service.opa.OpaExecutorService;
import io.terrakube.executor.service.opa.model.OpaEvaluationResult;
import io.terrakube.executor.service.mode.PolicyContext;
import org.apache.commons.io.FileUtils;
import org.apache.commons.text.TextStringBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import io.terrakube.common.credentials.DynamicCredentialFlags;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.diogonunes.jcolor.Ansi.colorize;
import static com.diogonunes.jcolor.Attribute.*;
import static io.terrakube.executor.service.workspace.SetupWorkspaceImpl.SSH_DIRECTORY;
import static io.terrakube.executor.service.workspace.SetupWorkspaceImpl.SSH_DIRECTORY_MODULE;

@Slf4j
@Service
public class TerraformExecutorServiceImpl implements TerraformExecutor {

    private static final String STEP_SEPARATOR = "***************************************";
    // Variables the HTTP, S3, azurerm and gcs backends read their credentials from.
    private static final List<String> BACKEND_CREDENTIAL_PREFIXES = List.of("TF_HTTP_", "AWS_", "ARM_", "GOOGLE_");
    // Was 2000ms: the structured panel could sit on stale (or, worse, entirely empty - see
    // lastFlush below) data for up to 2s at a time while resources were actively transitioning,
    // which reads as sluggish for anything that completes faster than that. Halved rather than
    // dropped further since each flush is a full HTTP round trip to /context/v1 (GET-merge-POST)
    // per plan/apply/destroy step - this is a rate-limiting ceiling, not a per-event push.
    private static final long APPLY_PROGRESS_FLUSH_INTERVAL_MS = 1000;

    TerraformClient terraformClient;
    TerraformState terraformState;
    ScriptEngineService scriptEngineService;
    boolean enableColorOutput;
    ProcessLogs logsService;
    int redisTimeout;
    PlanStructuredOutputService planStructuredOutputService;
    ApplyStructuredOutputService applyStructuredOutputService;

    // Optional and set by setter so the existing constructors are unchanged; absent in unit tests that do not pin.
    private JobVersionPinner jobVersionPinner;

    @Autowired(required = false)
    void setJobVersionPinner(JobVersionPinner jobVersionPinner) {
        this.jobVersionPinner = jobVersionPinner;
    }

    // Plan artifacts (the files a plan step hands to its apply step). Set by setter for the same
    // reason: the constructors stay as they are, and unit tests that do not use artifacts skip them.
    private ArtifactPackagingService artifactPackagingService;
    private ArtifactRestoreService artifactRestoreService;

    @Autowired(required = false)
    void setArtifactServices(ArtifactPackagingService artifactPackagingService, ArtifactRestoreService artifactRestoreService) {
        this.artifactPackagingService = artifactPackagingService;
        this.artifactRestoreService = artifactRestoreService;
    }
    // Console output of a step stays in memory up to this size, then moves to a temporary file.
    private long stepOutputMemoryBytes = StepOutputBuffer.DEFAULT_MEMORY_LIMIT_BYTES;
    private boolean echoToServiceLog = false;
    // Most bytes of the rendered plan published to the job context (the PR comment copy).
    private long renderedPlanContextMaxBytes = new ExecutorLogsProperties().getRenderedPlanContextMaxBytes();

    private StepOutputArchiveService stepOutputArchiveService;

    @Autowired(required = false)
    void setStepOutputArchiveService(StepOutputArchiveService stepOutputArchiveService) {
        this.stepOutputArchiveService = stepOutputArchiveService;
    }

    @Autowired(required = false)
    void setLogsProperties(ExecutorLogsProperties logsProperties) {
        this.renderedPlanContextMaxBytes = logsProperties.getRenderedPlanContextMaxBytes();
        this.stepOutputMemoryBytes = logsProperties.getStepOutputMemoryBytes();
        this.echoToServiceLog = logsProperties.isEchoToServiceLog();
    }
    TerraformOutputsService terraformOutputsService;
    ObjectMapper objectMapper;
    StructuredOutputPersistenceQueue structuredOutputPersistenceQueue;
    ExecutorFlagsProperties executorFlagsProperties;
    StructuredOutputProperties structuredOutputProperties;
    MeterRegistry meterRegistry;
    OpaExecutorService opaExecutorService;
    InfracostExecutorService infracostExecutorService;
    BinaryCacheRecoveryService binaryCacheRecoveryService;

    @Autowired(required = false)
    void setInfracostExecutorService(InfracostExecutorService infracostExecutorService) {
        this.infracostExecutorService = infracostExecutorService;
    }
    // The per-call JSON clients below are not Spring beans, so on SIGTERM Spring only closes the
    // shared terraformClient - which has no live process at that point. Tracked here so
    // closeLiveJsonClients() can terminate the running terraform (letting it release its state
    // lock) inside terminationGracePeriodSeconds, instead of the JVM exiting out from under it.
    private final Set<TerraformClient> liveJsonClients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    public TerraformExecutorServiceImpl(TerraformClient terraformClient, TerraformState terraformState, ScriptEngineService scriptEngineService, ProcessLogs logsService, PlanStructuredOutputService planStructuredOutputService, ApplyStructuredOutputService applyStructuredOutputService, TerraformOutputsService terraformOutputsService, ObjectMapper objectMapper, @Value("${io.terrakube.terraform.flags.enableColor}") boolean enableColorOutput, @Value("${io.terrakube.executor.redis.timeout}") int redisTimeout, StructuredOutputPersistenceQueue structuredOutputPersistenceQueue, ExecutorFlagsProperties executorFlagsProperties, StructuredOutputProperties structuredOutputProperties, MeterRegistry meterRegistry, BinaryCacheRecoveryService binaryCacheRecoveryService) {
        this(terraformClient, terraformState, scriptEngineService, logsService, planStructuredOutputService, applyStructuredOutputService, terraformOutputsService, objectMapper, enableColorOutput, redisTimeout, structuredOutputPersistenceQueue, executorFlagsProperties, structuredOutputProperties, meterRegistry, binaryCacheRecoveryService, null);
    }

    @Autowired
    public TerraformExecutorServiceImpl(TerraformClient terraformClient, TerraformState terraformState, ScriptEngineService scriptEngineService, ProcessLogs logsService, PlanStructuredOutputService planStructuredOutputService, ApplyStructuredOutputService applyStructuredOutputService, TerraformOutputsService terraformOutputsService, ObjectMapper objectMapper, @Value("${io.terrakube.terraform.flags.enableColor}") boolean enableColorOutput, @Value("${io.terrakube.executor.redis.timeout}") int redisTimeout, StructuredOutputPersistenceQueue structuredOutputPersistenceQueue, ExecutorFlagsProperties executorFlagsProperties, StructuredOutputProperties structuredOutputProperties, MeterRegistry meterRegistry, BinaryCacheRecoveryService binaryCacheRecoveryService, @Autowired(required = false) OpaExecutorService opaExecutorService) {
        this.terraformClient = terraformClient;
        this.terraformState = terraformState;
        this.scriptEngineService = scriptEngineService;
        this.logsService = logsService;
        this.planStructuredOutputService = planStructuredOutputService;
        this.applyStructuredOutputService = applyStructuredOutputService;
        this.terraformOutputsService = terraformOutputsService;
        this.objectMapper = objectMapper;
        this.enableColorOutput = enableColorOutput;
        this.redisTimeout = redisTimeout;
        this.structuredOutputPersistenceQueue = structuredOutputPersistenceQueue;
        this.executorFlagsProperties = executorFlagsProperties;
        this.structuredOutputProperties = structuredOutputProperties;
        this.meterRegistry = meterRegistry;
        this.binaryCacheRecoveryService = binaryCacheRecoveryService;
        this.opaExecutorService = opaExecutorService;
    }


    public File getTerraformWorkingDir(TerraformJob terraformJob, File workingDirectory) throws IOException {
        File terraformWorkingDir = workingDirectory;
        try {
            String folder = terraformJob.firstFolder();
            if (!terraformJob.getBranch().equals("remote-content") || !folder.equals("/")) {
                terraformWorkingDir = new File(Path.of(workingDirectory.getCanonicalPath(), folder).toString());
                if (!terraformWorkingDir.getCanonicalPath().startsWith(workingDirectory.getCanonicalPath())) {
                    throw new IOException(String.format("Invalid workspace folder path traversal attempt: %s", terraformJob.getFolder()));
                }
                if (!terraformWorkingDir.isDirectory()) {
                    throw new IOException(String.format("Terraform Working Directory does not exist: %s", terraformWorkingDir.getCanonicalPath()));
                }
            }
        } catch (IOException e) {
            log.error(e.getMessage());
            throw e;
        }
        log.info("Terraform Working Directory: {}", terraformWorkingDir.getCanonicalPath());
        return terraformWorkingDir;
    }

    @Override
    public ExecutorJobResult plan(TerraformJob terraformJob, File executorTempDirectory, boolean isDestroy) {
        return withStepOutput(terraformJob, executorTempDirectory, jobOutput -> plan(terraformJob, executorTempDirectory, isDestroy, jobOutput));
    }

    private ExecutorJobResult plan(TerraformJob terraformJob, File executorTempDirectory, boolean isDestroy, StepOutputBuffer jobOutput) {
        logsService.setupConsumerGroups(terraformJob.getJobId());
        ExecutorJobResult result;

        TextStringBuilder jobErrorOutput = new TextStringBuilder();
        // Method-scoped so a mid-stream failure (see the catch below) can still publish a final
        // structured snapshot carrying whatever changes/diagnostics were parsed before it broke.
        List<Map<String, Object>> liveChanges = new ArrayList<>();
        List<Map<String, Object>> jobDiagnostics = new ArrayList<>();
        TerraformJsonEventParser eventParser = TerraformJsonEventParser.forPlan(objectMapper);
        boolean planCommandExecuted = false;
        try {
            File terraformWorkingDir = getTerraformWorkingDir(terraformJob, executorTempDirectory);
            boolean executionPlan = false;
            int exitCode = 0;
            boolean hasSoftViolations = false;
            String overrideTeam = null;
            boolean scriptAfterSuccessPlan;

            Consumer<String> planOutput = LogsConsumer.builder()
                    .jobId(Integer.valueOf(terraformJob.getJobId()))
                    .terraformOutput(jobOutput)
                    .stepId(terraformJob.getStepId())
                    .processLogs(logsService)
                    .lineNumber(new AtomicInteger(0))
                    .build();

            boolean initSuccessful = prepareTerraformOperation(terraformJob, executorTempDirectory, terraformWorkingDir, planOutput);

            if (initSuccessful) {
                boolean scriptBeforeSuccessPlan = executePreOperationScripts(terraformJob, terraformWorkingDir, planOutput);

                showTerraformMessage(terraformJob, "PLAN", planOutput);

                if (scriptBeforeSuccessPlan) {
                    planCommandExecuted = true;
                    // Starting at 0 (not now()) guarantees the very first json line always
                    // passes the "now - lastFlush > interval" check below and flushes
                    // immediately - otherwise the structured panel stayed on console-only for
                    // this step's *entire* duration whenever the whole plan finished in under
                    // APPLY_PROGRESS_FLUSH_INTERVAL_MS (common for small/fast plans), only
                    // flipping to Structured after the step had already completed.
                    AtomicLong lastFlush = new AtomicLong(0);

                    Consumer<String> jsonLineConsumer = (line) -> {
                        String humanMessage = eventParser.parseLine(line, liveChanges, jobDiagnostics);
                        if (humanMessage != null) {
                            acceptConsoleLines(planOutput, humanMessage);
                        }

                        // Cheap pre-filter only: the persistence queue coalesces per step, so this
                        // just bounds how often we build a snapshot copy on the reader thread. The
                        // GET/merge/POST and the SSE push happen on the queue worker, never here.
                        // Until a real -json event arrives the (empty) lists say nothing, and
                        // persisting them would render as "no changes" once the step finishes.
                        long now = System.currentTimeMillis();
                        if (eventParser.hasSeenTerraformEvents() && now - lastFlush.get() > APPLY_PROGRESS_FLUSH_INTERVAL_MS) {
                            lastFlush.set(now);
                            planStructuredOutputService.publishPlanProgress(
                                    terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), liveChanges, jobDiagnostics);
                        }
                    };

                    TerraformProcessData planProcessData = getTerraformProcessData(terraformJob, terraformWorkingDir, executorTempDirectory);
                    TerraformClient jsonPlanClient = track(buildJsonEnabledPlanClient());
                    Consumer<String> guardedJsonLineConsumer = guardConsumer(jsonLineConsumer);

                    try (var ignored = remoteStateConfig(terraformJob, planProcessData)) {
                        if (isDestroy) {
                            log.warn("Executor running a plan to destroy resources...");
                            exitCode = CommandExecutionTiming.execute(terraformJob, "plan", () -> jsonPlanClient.planDestroyDetailExitCode(
                                    planProcessData,
                                    guardedJsonLineConsumer,
                                    null));
                        } else {
                            exitCode = CommandExecutionTiming.execute(terraformJob, "plan", () -> jsonPlanClient.planDetailExitCode(
                                    planProcessData,
                                    guardedJsonLineConsumer,
                                    null));
                        }
                    } finally {
                        release(jsonPlanClient);
                        // parseLine only closes a refresh streak on the next non-refresh event, so a
                        // stream that ends mid-refresh would otherwise never print its summary.
                        String pendingRefreshSummary = eventParser.closeRefreshStreak();
                        if (pendingRefreshSummary != null) {
                            acceptConsoleLines(planOutput, pendingRefreshSummary);
                        }
                    }

                    // -detailed-exitcode 0 is the only proof of a successful plan with no changes.
                    terraformJob.setPlanSucceededWithNoChanges(exitCode == 0);

                    // Unconditional final snapshot - the periodic flush above only fires when a json
                    // line arrives more than APPLY_PROGRESS_FLUSH_INTERVAL_MS after the last one, so
                    // a plan whose lines all land in a single burst (typical for small/fast plans)
                    // would otherwise exit having enqueued nothing. Attempted even when the plan
                    // failed, so a diagnostic (e.g. an unset required variable) is the last word on
                    // this step rather than stale/empty progress data. Skipped when the command never
                    // streamed -json (e.g. #3601): an empty snapshot plus the noChangePlan marker
                    // would claim "no changes" for a plan we never saw; the show -json summary
                    // below is then the only structured result for this step.
                    publishFinalPlanSnapshotIfStreamed(terraformJob, eventParser, liveChanges, jobDiagnostics);

                    terraformJob.setLiveChanges(liveChanges);
                    terraformJob.setJobDiagnostics(jobDiagnostics);
                } else {
                    exitCode = 1;
                    executeOnFailureOperationScripts(terraformJob, terraformWorkingDir, planOutput);
                }
            } else {
                exitCode = 1;
                executeOnFailureOperationScripts(terraformJob, terraformWorkingDir, planOutput);
            }

            if (planCommandExecuted && (exitCode != 1 || terraformJob.isIgnoreError())) {
                executionPlan = true;
            } else if (planCommandExecuted) {
                executeOnFailureOperationScripts(terraformJob, terraformWorkingDir, planOutput);
            }

            if (executionPlan) {
                // The live -json stream only ever produced terse one-line-per-resource messages
                // (structured data goes to the panel above, not the console) - render the
                // classic human-readable diff from the plan file and append it to console, so
                // anything reading this step's console output (raw-log download,
                // PrCommentService's PR/MR comment) still gets a real diff, not just those
                // lines. Must run before logsService.flush() below - the step is reported finished
                // right after it, and anything appended afterwards arrives too late for whatever
                // reads the stream at that signal.
                // The console gets every line as terraform prints it. A second copy, bounded in size, is
                // published to the job context so PrCommentService can show one authoritative diff
                // instead of the full console stream (init/hook output, live progress lines, and this
                // diff all mixed together).
                RenderedPlanText renderedForComment = new RenderedPlanText(renderedPlanContextMaxBytes);
                boolean rendered = planStructuredOutputService.streamPlanAsHumanText(terraformJob, terraformWorkingDir,
                        line -> {
                            planOutput.accept(line);
                            renderedForComment.accept(line);
                        });
                if (rendered && !renderedForComment.isBlank()) {
                    planStructuredOutputService.publishRenderedPlanText(
                            terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), renderedForComment.text());
                }

                File planJsonFile = new File(terraformWorkingDir, "plan.json");
                if (!planJsonFile.exists() && planStructuredOutputService != null) {
                    String planJson = planStructuredOutputService.getPlanAsJson(terraformJob, terraformWorkingDir);
                    if (planJson != null && !planJson.isBlank()) {
                        FileUtils.writeStringToFile(planJsonFile, planJson, StandardCharsets.UTF_8);
                    }
                }

                File infracostOpaDataFile = null;
                if (infracostExecutorService != null && planJsonFile.exists()) {
                    InfracostResult infracostResult = infracostExecutorService.evaluateCost(
                            terraformJob, terraformWorkingDir, planJsonFile, planOutput);
                    if (infracostResult != null) {
                        infracostOpaDataFile = infracostResult.getInfracostOpaDataFile();
                    }
                }

                if (opaExecutorService != null && terraformJob.getPolicyList() != null && !terraformJob.getPolicyList().isEmpty()) {
                    if (planJsonFile.exists()) {
                        List<OpaEvaluationResult> opaResults = opaExecutorService.evaluateAllPolicies(
                                terraformJob, terraformWorkingDir, planJsonFile, infracostOpaDataFile, planOutput);
                        boolean hasHardViolations = opaResults.stream().anyMatch(r -> r.getHardMandatoryViolations() > 0);
                        hasSoftViolations = opaResults.stream().anyMatch(r -> r.getSoftMandatoryViolations() > 0);
                        if (hasSoftViolations && terraformJob.getPolicyList() != null) {
                            for (OpaEvaluationResult opaRes : opaResults) {
                                if (opaRes.getSoftMandatoryViolations() > 0) {
                                    for (PolicyContext pc : terraformJob.getPolicyList()) {
                                        if (pc.getPolicyId() != null && pc.getPolicyId().equals(opaRes.getPolicySetId())) {
                                            if (pc.getOverrideTeam() != null && !pc.getOverrideTeam().isBlank()) {
                                                overrideTeam = pc.getOverrideTeam();
                                                break;
                                            }
                                        }
                                    }
                                }
                                if (overrideTeam != null) break;
                            }
                        }
                        if (hasHardViolations) {
                            executionPlan = false;
                            exitCode = 1;
                        }
                    }
                }
            }


            log.warn("Terraform plan Executed: {} Exit Code: {}", executionPlan, exitCode);

            scriptAfterSuccessPlan = executePostOperationScripts(terraformJob, terraformWorkingDir, planOutput, executionPlan);

            // Hand the files this plan built to the apply step. Failing here fails the plan: a plan
            // that cannot be applied is worse than one that says so now.
            boolean artifactsSaved = !executionPlan
                    || savePlanArtifacts(terraformJob, terraformWorkingDir, executorTempDirectory, planOutput, isDestroy, exitCode);

            logsService.flush();
            drainStructuredOutputQueue(terraformJob.getJobId());

            long planRevision = ContextRevision.next(terraformJob.getJobId());
            terraformJob.setDeliveryRevision(planRevision);
            // Synchronous authoritative final snapshot delivery with explicit ACK from the API.
            String planDeliveryState = "NOT_DURABLE";
            if (executionPlan) {
                planDeliveryState = planStructuredOutputService.publishFinalPlanSynchronous(terraformJob, terraformWorkingDir, terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
            } else if (planCommandExecuted || (terraformJob.getJobDiagnostics() != null && !terraformJob.getJobDiagnostics().isEmpty())) {
                planDeliveryState = planStructuredOutputService.publishFinalPlanSnapshotSynchronous(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), planRevision,
                        terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
            }
            result = generateJobResult(scriptAfterSuccessPlan && artifactsSaved, jobOutput, jobErrorOutput.toString());
            result.setDeliveryState(planDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(planRevision);
            // A plan that failed because its artifacts could not be saved can never be applied, so its file is not uploaded.
            result.setPlanFile(executionPlan && artifactsSaved ? terraformState.saveTerraformPlan(terraformJob.getOrganizationId(),
                    terraformJob.getWorkspaceId(), terraformJob.getJobId(), terraformJob.getStepId(), terraformWorkingDir)
                    : "");
            result.setPlan(true);
            result.setExitCode(exitCode);
            result.setHasSoftMandatoryViolations(executionPlan && hasSoftViolations);
            result.setApprovalTeam(overrideTeam);
        } catch (IOException | ExecutionException | InterruptedException exception) {
            // A stream-drain failure or late exception must not swallow the plan diagnostics the
            // UI needs - publish what was parsed before it broke, then let it drain.
            logsService.flush();
            String failureDeliveryState = "NOT_DURABLE";
            long failureRevision = ContextRevision.next(terraformJob.getJobId());
            try {
                drainStructuredOutputQueue(terraformJob.getJobId());
                if (planCommandExecuted || (jobDiagnostics != null && !jobDiagnostics.isEmpty()) || (liveChanges != null && !liveChanges.isEmpty())) {
                    failureDeliveryState = planStructuredOutputService.publishFinalPlanSnapshotSynchronous(
                            terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), failureRevision,
                            liveChanges, jobDiagnostics);
                }
            } catch (Exception e) {
                log.warn("Unable to publish final plan snapshot after failure for job {}", terraformJob.getJobId(), e);
            }
            result = setError(exception, jobOutput);
            result.setDeliveryState(failureDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(failureRevision);
            result.setPlan(true);
            result.setExitCode(1);
        }
        return result;
    }

    /**
     * Packages the files matching the template's or workspace's artifact globs and stores them for the
     * apply step, which unpacks them into its own fresh clone before applying the saved plan.
     *
     * <p>Only a plan with changes that is followed by another step is packaged: a plan with no changes
     * completes the job, a destroy plan is applied by destroy() (which never reads artifacts back), and
     * a plan that is a job's only step has no apply to consume them.
     *
     * @return false when artifacts were asked for but could not be saved (the reason is in the plan output).
     */
    private boolean savePlanArtifacts(TerraformJob terraformJob, File terraformWorkingDir, File executorTempDirectory,
                                      Consumer<String> planOutput, boolean isDestroy, int exitCode) {
        if (artifactPackagingService == null || isDestroy || exitCode != 2 || !terraformJob.isMultiStepJob()
                || !ArtifactPackagingService.isConfigured(terraformJob)) {
            return true;
        }
        File bundle = null;
        try {
            // Outside the clone, so the bundle can never match its own globs.
            bundle = Files.createTempFile(scratchDirectory(executorTempDirectory), "plan-artifacts-", ".tar.gz").toFile();
            ArtifactPackagingService.Result packaged = artifactPackagingService.packageArtifacts(terraformJob, terraformWorkingDir, bundle);
            if (!packaged.skippedLinks().isEmpty()) {
                planOutput.accept("WARNING: " + packaged.skippedLinks().size() + " symbolic link(s) matched the plan artifacts patterns and were not saved: " + packaged.skippedLinks());
            }
            switch (packaged.status()) {
                case NO_PATTERNS_RESOLVED -> planOutput.accept("WARNING: the plan artifacts patterns reference variables that are not set, so no artifacts were saved for the apply step.");
                case NO_FILES_MATCHED -> planOutput.accept("WARNING: the plan artifacts patterns " + packaged.patterns() + " matched no files, so no artifacts were saved for the apply step.");
                case PACKAGED -> {
                    String location = terraformState.saveArtifacts(terraformJob.getOrganizationId(), terraformJob.getWorkspaceId(),
                            terraformJob.getJobId(), terraformJob.getStepId(), packaged.bundle());
                    if (location == null) {
                        planOutput.accept("ERROR: the storage backend in use cannot store plan artifacts, so the apply step would not have the files this plan built.");
                        return false;
                    }
                    terraformJob.setArtifactsUrl(location);
                    terraformJob.setArtifactsChecksum(packaged.sha256());
                    recordArtifactMetrics("saved", packaged.bytes());
                    planOutput.accept("Saved " + packaged.files() + " plan artifact file(s) for the apply step ("
                            + packaged.bytes() + " bytes compressed, sha256 " + packaged.sha256() + "): "
                            + describeFiles(packaged.fileNames()));
                }
                default -> { }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            log.error("Failed to save plan artifacts for job {} step {}", terraformJob.getJobId(), terraformJob.getStepId(), e);
            planOutput.accept("ERROR: could not save the plan artifacts for the apply step: " + e.getMessage());
            recordArtifactMetrics("save_failed", 0);
            return false;
        } finally {
            if (bundle != null && !bundle.delete() && bundle.exists()) {
                log.warn("Could not remove the temporary plan artifacts bundle {}", bundle);
            }
        }
    }

    // How much the plan-artifacts/ prefix is being fed: a count and the compressed size of what was
    // stored (apply deletes it again after success; the API when the job ends).
    private void recordArtifactMetrics(String outcome, long bytes) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("terrakube.executor.artifacts", "outcome", outcome).increment();
        if (bytes > 0) {
            meterRegistry.summary("terrakube.executor.artifacts.bytes", "outcome", outcome).record(bytes);
        }
    }

    private static String describeFiles(List<String> names) {
        int shown = Math.min(names.size(), 10);
        String list = String.join(", ", names.subList(0, shown));
        return names.size() > shown ? list + " and " + (names.size() - shown) + " more" : list;
    }

    // Next to the clone rather than inside it, on the same disk as the rest of the executor's work.
    private static Path scratchDirectory(File executorTempDirectory) throws IOException {
        File parent = executorTempDirectory.getAbsoluteFile().getParentFile();
        Path scratch = parent != null ? parent.toPath() : Files.createTempDirectory("terrakube-artifacts");
        Files.createDirectories(scratch);
        return scratch;
    }

    private void publishFinalPlanSnapshotIfStreamed(TerraformJob terraformJob, TerraformJsonEventParser eventParser,
                                                    List<Map<String, Object>> liveChanges,
                                                    List<Map<String, Object>> jobDiagnostics) {
        if (!eventParser.hasSeenTerraformEvents()) {
            log.warn("Plan for job {} step {} produced no -json events; skipping the live structured snapshot",
                    terraformJob.getJobId(), terraformJob.getStepId());
            return;
        }
        planStructuredOutputService.publishFinalPlanSnapshot(
                terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(),
                liveChanges, jobDiagnostics, terraformJob.isPlanSucceededWithNoChanges());
    }

    // Give the async structured-output queue a bounded window to finish persisting before the job
    // result is finalised. A timeout is logged, never fatal - the run's outcome does not depend on
    // best-effort context writes.
    private void drainStructuredOutputQueue(String jobId) {
        if (structuredOutputPersistenceQueue == null || executorFlagsProperties == null
                || !executorFlagsProperties.isAsyncStructuredOutput()) {
            return;
        }
        long drainTimeoutMs = structuredOutputProperties != null ? structuredOutputProperties.getDrainTimeoutMs() : 30000L;
        boolean drained = structuredOutputPersistenceQueue.awaitDrain(java.time.Duration.ofMillis(drainTimeoutMs));
        if (!drained) {
            log.warn("Structured-output queue did not drain within {} ms for job {}", drainTimeoutMs, jobId);
        }
    }

    @Override
    public ExecutorJobResult apply(TerraformJob terraformJob, File executorTempDirectory) {
        return withStepOutput(terraformJob, executorTempDirectory, terraformOutput -> apply(terraformJob, executorTempDirectory, terraformOutput));
    }

    private ExecutorJobResult apply(TerraformJob terraformJob, File executorTempDirectory, StepOutputBuffer terraformOutput) {
        logsService.setupConsumerGroups(terraformJob.getJobId());
        ExecutorJobResult result;

        TextStringBuilder terraformErrorOutput = new TextStringBuilder();
        try {
            File terraformWorkingDir = getTerraformWorkingDir(terraformJob, executorTempDirectory);

            // Put back the files the plan step built (the saved plan refers to them, and nothing in
            // this fresh clone regenerates them) before anything else runs in the clone.
            ArtifactRestoreService.Result artifactsRestoration = ArtifactRestoreService.Result.NOTHING;
            if (artifactRestoreService != null) {
                try {
                    artifactsRestoration = artifactRestoreService.restore(terraformJob, terraformWorkingDir, scratchDirectory(executorTempDirectory).toFile());
                } catch (ArtifactVerificationException e) {
                    log.error("Plan artifacts could not be restored for job {} step {}: {}",
                            terraformJob.getJobId(), terraformJob.getStepId(), e.getMessage());
                    recordArtifactMetrics("restore_failed", 0);
                    return generateJobResult(false, terraformOutput, "Plan artifacts could not be restored: " + e.getMessage());
                }
            }

            Consumer<String> applyOutput = LogsConsumer.builder()
                    .jobId(Integer.valueOf(terraformJob.getJobId()))
                    .lineNumber(new AtomicInteger(0))
                    .terraformOutput(terraformOutput)
                    .stepId(terraformJob.getStepId())
                    .processLogs(logsService)
                    .build();

            if (artifactsRestoration.restored()) {
                recordArtifactMetrics("restored", 0);
                // The audit trail for "apply used exactly what its plan built": the same sha256 the plan step printed.
                applyOutput.accept("Restored " + artifactsRestoration.files() + " plan artifact file(s) before apply (sha256 "
                        + artifactsRestoration.sha256() + ").");
            }

            HashMap<String, String> terraformParameters = getWorkspaceParameters(argumentVariables(terraformJob));

            boolean execution = false;
            boolean scriptAfterSuccess;
            boolean initSuccessful = prepareTerraformOperation(terraformJob, executorTempDirectory, terraformWorkingDir, applyOutput);

            if (initSuccessful) {
                boolean scriptBeforeSuccess = executePreOperationScripts(terraformJob, terraformWorkingDir, applyOutput);

                showTerraformMessage(terraformJob, "APPLY", applyOutput);

                if (scriptBeforeSuccess) {
                    TerraformProcessData terraformProcessData = getTerraformProcessData(terraformJob, terraformWorkingDir, executorTempDirectory);
                    boolean planFileDownloaded = terraformState.downloadTerraformPlan(terraformJob.getOrganizationId(),
                            terraformJob.getWorkspaceId(), terraformJob.getJobId(), terraformJob.getStepId(),
                            terraformWorkingDir);
                    if (terraformJob.isRequireSavedPlan()) {
                        Path savedPlan = terraformWorkingDir.toPath().resolve("terraformLibrary.tfPlan");
                        if (!planFileDownloaded || !Files.isRegularFile(savedPlan) || Files.size(savedPlan) == 0) {
                            throw new IOException("requireSavedPlan is enabled, but the saved plan could not be downloaded "
                                    + "or terraformLibrary.tfPlan is missing, empty, or not a regular file. "
                                    + "Run a new plan before applying.");
                        }
                    }
                    terraformProcessData.setTerraformVariables(planFileDownloaded ? new HashMap<>() : terraformParameters);
                    if (!planFileDownloaded && hasRunVariablesFile(terraformJob)) {
                        // An apply without a saved plan takes the variables again. With a saved plan Terraform refuses them.
                        HashMap<String, String> applyEnvironment = new HashMap<>(terraformProcessData.getTerraformEnvironmentVariables());
                        applyEnvironment.put("TF_CLI_ARGS_apply", RunVariablesFile.addVarFile(applyEnvironment.get("TF_CLI_ARGS_apply"),
                                new File(executorTempDirectory, RunVariablesFile.FILE_NAME)));
                        terraformProcessData.setTerraformEnvironmentVariables(applyEnvironment);
                    }

                    try (var ignored = remoteStateConfig(terraformJob, terraformProcessData)) {
                        execution = runJsonApply(terraformJob, terraformProcessData, applyOutput);
                    }

                    handleTerraformStateChange(terraformJob, terraformWorkingDir, executorTempDirectory, applyOutput);

                    if (execution) {
                        appendHumanReadableOutputs(terraformJob, applyOutput);
                    }
                }
            }

            if (!execution) {
                executeOnFailureOperationScripts(terraformJob, terraformWorkingDir, applyOutput);
            }

            log.warn("Terraform apply Executed Successfully: {}", execution);
            scriptAfterSuccess = executePostOperationScripts(terraformJob, terraformWorkingDir, applyOutput, execution || terraformJob.isIgnoreError());

            logsService.flush();
            drainStructuredOutputQueue(terraformJob.getJobId());

            long applyRevision = ContextRevision.next(terraformJob.getJobId());
            String applyDeliveryState = "NOT_DURABLE";
            boolean hasApplyOutput = (terraformJob.getLiveChanges() != null && !terraformJob.getLiveChanges().isEmpty())
                    || (terraformJob.getJobDiagnostics() != null && !terraformJob.getJobDiagnostics().isEmpty());
            if (execution || hasApplyOutput) {
                applyDeliveryState = applyStructuredOutputService.publishFinalApplySynchronous(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), applyRevision,
                        terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
            }

            result = generateJobResult(scriptAfterSuccess, terraformOutput, terraformErrorOutput.toString());
            result.setDeliveryState(applyDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(applyRevision);
            if (execution && artifactsRestoration.restored()) {
                // The apply is done, so the bundle is no longer needed (a failed apply keeps it: the
                // step can be dispatched again and would need it). Best effort; the bucket's lifecycle
                // rule for plan-artifacts/ is the backstop.
                terraformState.deleteArtifacts(terraformJob.getOrganizationId(), terraformJob.getWorkspaceId(), terraformJob.getJobId());
            }
        } catch (IOException | ExecutionException | InterruptedException exception) {
            logsService.flush();
            String failureDeliveryState = "NOT_DURABLE";
            long failureRevision = ContextRevision.next(terraformJob.getJobId());
            try {
                drainStructuredOutputQueue(terraformJob.getJobId());
                if ((terraformJob.getJobDiagnostics() != null && !terraformJob.getJobDiagnostics().isEmpty()) || (terraformJob.getLiveChanges() != null && !terraformJob.getLiveChanges().isEmpty())) {
                    failureDeliveryState = applyStructuredOutputService.publishFinalApplySynchronous(
                            terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), failureRevision,
                            terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
                }
            } catch (Exception e) {
                log.warn("Unable to publish final apply snapshot after failure for job {}", terraformJob.getJobId(), e);
            }
            result = setError(exception, terraformOutput);
            result.setDeliveryState(failureDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(failureRevision);
            result.setExitCode(1);
        }
        return result;
    }

    private boolean runJsonApply(TerraformJob terraformJob, TerraformProcessData terraformProcessData, Consumer<String> applyOutput)
            throws IOException, ExecutionException, InterruptedException {
        // Appending -json applies even when there is no saved plan file (e.g. templates without
        // an earlier plan step, custom multi-step templates, or failed plan downloads) guarantees
        // that any error diagnostics and live execution progress events are captured uniformly
        // across all apply workflows, rather than dropping them into unparsed stdout.
        List<Map<String, Object>> changes = new ArrayList<>(applyStructuredOutputService.seedFromPlan(
                terraformJob.getOrganizationId(), terraformJob.getJobId()));
        List<Map<String, Object>> jobDiagnostics = new ArrayList<>();
        TerraformJsonEventParser eventParser = TerraformJsonEventParser.forApply(objectMapper);

        if (!changes.isEmpty()) {
            applyStructuredOutputService.publishApplyProgress(
                    terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), changes, jobDiagnostics);
        }

        // See the matching comment in plan(): starting at 0 flushes the first line immediately.
        // Apply already seeds the panel with pending rows before this point, so this mostly
        // matters for the first real status transition landing without a multi-second delay.
        AtomicLong lastFlush = new AtomicLong(0);

        Consumer<String> jsonLineConsumer = (line) -> {
            String humanMessage = eventParser.parseLine(line, changes, jobDiagnostics);
            if (humanMessage != null) {
                acceptConsoleLines(applyOutput, humanMessage);
            }

            long now = System.currentTimeMillis();
            if (now - lastFlush.get() > APPLY_PROGRESS_FLUSH_INTERVAL_MS) {
                lastFlush.set(now);
                applyStructuredOutputService.publishApplyProgress(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), changes, jobDiagnostics);
            }
        };

        TerraformClient jsonApplyClient = track(buildJsonEnabledApplyClient());

        boolean execution = false;
        boolean interrupted = false;
        try {
            execution = CommandExecutionTiming.execute(terraformJob, "apply",
                    () -> jsonApplyClient.apply(terraformProcessData, guardConsumer(jsonLineConsumer), null));
        } catch (InterruptedException e) {
            interrupted = true;
            throw e;
        } finally {
            release(jsonApplyClient);
            boolean wasInterrupted = interrupted || (!execution && shuttingDown.get());
            if (!wasInterrupted) {
                try {
                    String stateJson = getCurrentStateJson(terraformJob, terraformProcessData);
                    if (stateJson != null) {
                        applyStructuredOutputService.resolveFinalValues(changes, stateJson);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Interrupted while resolving state values after apply for job {}", terraformJob.getJobId(), e);
                } catch (Exception e) {
                    log.warn("Unable to resolve state values after apply for job {}", terraformJob.getJobId(), e);
                }
            }
            applyStructuredOutputService.finalizeResourceStatuses(changes, execution, wasInterrupted);
            terraformJob.setLiveChanges(changes);
            terraformJob.setJobDiagnostics(jobDiagnostics);
            publishFinalApplySnapshotIfStreamed(terraformJob, eventParser, changes, jobDiagnostics);
        }

        return execution;
    }

    // destroy() previously ran a plain (non-JSON) terraform destroy, so it never got the
    // structured per-resource status view plan()/apply() get - unlike apply(), there's no
    // separate prior plan step to seed rows from (a "Destroy" workflow can run destroy directly,
    // with no plan step at all), so this starts from an empty list and lets `destroy -json`'s own
    // planned_change/apply_* events populate it, exactly the way plan() populates its own
    // liveChanges from empty rather than seeding them.
    private boolean runJsonDestroy(TerraformJob terraformJob, TerraformProcessData terraformProcessData, Consumer<String> destroyOutput)
            throws IOException, ExecutionException, InterruptedException {
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> jobDiagnostics = new ArrayList<>();
        TerraformJsonEventParser eventParser = TerraformJsonEventParser.forPlan(objectMapper);
        AtomicLong lastFlush = new AtomicLong(0);

        Consumer<String> jsonLineConsumer = (line) -> {
            String humanMessage = eventParser.parseLine(line, changes, jobDiagnostics);
            if (humanMessage != null) {
                acceptConsoleLines(destroyOutput, humanMessage);
            }

            long now = System.currentTimeMillis();
            if (now - lastFlush.get() > APPLY_PROGRESS_FLUSH_INTERVAL_MS) {
                lastFlush.set(now);
                // Published under the same "apply" phase/key as runJsonApply - a destroy is
                // rendered by the UI as an apply of all-delete actions, reusing
                // applyStructuredOutput/StructuredPlanOutput's applyMode rather than adding a
                // third parallel structured-output shape for what's functionally the same view.
                applyStructuredOutputService.publishApplyProgress(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), changes, jobDiagnostics);
            }
        };

        TerraformClient jsonDestroyClient = track(buildJsonEnabledDestroyClient());

        boolean execution = false;
        boolean interrupted = false;
        try {
            execution = CommandExecutionTiming.execute(terraformJob, "apply",
                    () -> jsonDestroyClient.destroy(terraformProcessData, guardConsumer(jsonLineConsumer), null));
        } catch (InterruptedException e) {
            interrupted = true;
            throw e;
        } finally {
            release(jsonDestroyClient);
            boolean wasInterrupted = interrupted || (!execution && shuttingDown.get());
            applyStructuredOutputService.finalizeResourceStatuses(changes, execution, wasInterrupted);
            terraformJob.setLiveChanges(changes);
            terraformJob.setJobDiagnostics(jobDiagnostics);
            publishFinalApplySnapshotIfStreamed(terraformJob, eventParser, changes, jobDiagnostics);
        }

        return execution;
    }

    // The json event stream is one event per line, but a single diagnostic event renders as a
    // multi-line block (header, source snippet, explanatory detail). Split it so every line gets
    // its own log record and line number, instead of one record carrying embedded newlines.
    private static void acceptConsoleLines(Consumer<String> output, String message) {
        for (String line : message.split("\n", -1)) {
            output.accept(line);
        }
    }

    // Package-private (not private) so tests can exercise closeLiveJsonClients() against a client
    // that was never released by a job thread - the in-flight case @PreDestroy exists for.
    TerraformClient track(TerraformClient client) {
        liveJsonClients.add(client);
        return client;
    }

    private void release(TerraformClient client) {
        // close() before remove(): the job thread's @Async executor is destroyed by Spring before
        // this bean (creation-order reverse), so shutdownNow() can interrupt this thread and race
        // closeLiveJsonClients() on the shutdown-hook thread. Removing first would let that race
        // find an empty set and return without ever calling close() - i.e. the JVM could exit
        // while this thread is still inside close(). Closing first means whichever thread gets
        // here first blocks the other one on the same (idempotent) close() call instead.
        try {
            client.close();
        } catch (Exception e) {
            log.warn("Unable to close terraform client: {}", e.getMessage());
        } finally {
            liveJsonClients.remove(client);
        }
    }

    // Fires on SIGTERM via Spring Boot's shutdown hook, on the hook thread itself, so the JVM
    // stays up while close() signals terraform and waits for it to exit. Double-closing a client
    // whose job thread reaches release() concurrently is harmless.
    @PreDestroy
    void closeLiveJsonClients() {
        shuttingDown.set(true);
        for (TerraformClient client : liveJsonClients) {
            log.warn("Executor shutting down with a terraform process in flight, terminating it");
            release(client);
        }
    }

    void setShuttingDown(boolean shuttingDown) {
        this.shuttingDown.set(shuttingDown);
    }

    boolean isShuttingDown() {
        return this.shuttingDown.get();
    }

    // Package-private (not private) so tests can spy/stub this one seam instead of letting
    // runJsonApply construct a real TerraformClient that would launch an actual OS process.
    TerraformClient buildJsonEnabledApplyClient() {
        return TerraformClient.builder()
                .jsonOutput(true)
                .showColor(false)
                // The normal client merges stderr before every Terraform operation. Keep that
                // behaviour for the JSON client too: runJsonApply has no separate stderr
                // listener, so otherwise diagnostics are silently discarded.
                .redirectErrorStream(true)
                .terraformReleasesUrl(terraformClient.getTerraformReleasesUrl())
                .tofuReleasesUrl(terraformClient.getTofuReleasesUrl())
                .downloadResponseTimeout(terraformClient.getDownloadResponseTimeout())
                .releasesDownloadTimeout(terraformClient.getReleasesDownloadTimeout())
                .binaryDownloadTimeout(terraformClient.getBinaryDownloadTimeout())
                .build();
    }

    // Package-private (not private) so tests can spy/stub this one seam, same reasoning as
    // buildJsonEnabledApplyClient.
    TerraformClient buildJsonEnabledPlanClient() {
        return TerraformClient.builder()
                .jsonOutput(true)
                .showColor(false)
                .redirectErrorStream(true)
                .terraformReleasesUrl(terraformClient.getTerraformReleasesUrl())
                .tofuReleasesUrl(terraformClient.getTofuReleasesUrl())
                .downloadResponseTimeout(terraformClient.getDownloadResponseTimeout())
                .releasesDownloadTimeout(terraformClient.getReleasesDownloadTimeout())
                .binaryDownloadTimeout(terraformClient.getBinaryDownloadTimeout())
                .build();
    }

    // Package-private (not private) so tests can spy/stub this one seam, same reasoning as
    // buildJsonEnabledApplyClient.
    TerraformClient buildJsonEnabledDestroyClient() {
        return TerraformClient.builder()
                .jsonOutput(true)
                .showColor(false)
                .redirectErrorStream(true)
                .terraformReleasesUrl(terraformClient.getTerraformReleasesUrl())
                .tofuReleasesUrl(terraformClient.getTofuReleasesUrl())
                .downloadResponseTimeout(terraformClient.getDownloadResponseTimeout())
                .releasesDownloadTimeout(terraformClient.getReleasesDownloadTimeout())
                .binaryDownloadTimeout(terraformClient.getBinaryDownloadTimeout())
                .build();
    }

    private String getCurrentStateJson(TerraformJob terraformJob, TerraformProcessData terraformProcessData)
            throws IOException, ExecutionException, InterruptedException {
        TextStringBuilder stateOutput = new TextStringBuilder();
        TextStringBuilder stateErrorOutput = new TextStringBuilder();
        boolean success = terraformClient.show(terraformProcessData, stateOutput::append, stateErrorOutput::append).get();
        if (!success) {
            log.warn("Unable to read current state for job {} step {}. Error: {}", terraformJob.getJobId(),
                    terraformJob.getStepId(), stateErrorOutput);
            return null;
        }

        return stateOutput.toString();
    }

    @Override
    public ExecutorJobResult destroy(TerraformJob terraformJob, File executorTempDirectory) {
        return withStepOutput(terraformJob, executorTempDirectory, jobOutput -> destroy(terraformJob, executorTempDirectory, jobOutput));
    }

    private ExecutorJobResult destroy(TerraformJob terraformJob, File executorTempDirectory, StepOutputBuffer jobOutput) {
        logsService.setupConsumerGroups(terraformJob.getJobId());
        ExecutorJobResult result;

        TextStringBuilder jobErrorOutput = new TextStringBuilder();
        try {
            File terraformWorkingDir = getTerraformWorkingDir(terraformJob, executorTempDirectory);
            Consumer<String> outputDestroy = LogsConsumer.builder()
                    .jobId(Integer.valueOf(terraformJob.getJobId()))
                    .terraformOutput(jobOutput)
                    .stepId(terraformJob.getStepId())
                    .processLogs(logsService)
                    .lineNumber(new AtomicInteger(0))
                    .build();

            boolean execution = false;
            boolean scriptAfterSuccess;
            boolean initSuccessful = prepareTerraformOperation(terraformJob, executorTempDirectory, terraformWorkingDir, outputDestroy);

            if (initSuccessful) {
                boolean scriptBeforeSuccess = executePreOperationScripts(terraformJob, terraformWorkingDir, outputDestroy);

                showTerraformMessage(terraformJob, "DESTROY", outputDestroy);

                if (scriptBeforeSuccess) {
                    var destroyData = getTerraformProcessData(terraformJob, terraformWorkingDir, executorTempDirectory);
                    try (var ignored = remoteStateConfig(terraformJob, destroyData)) {
                        execution = runJsonDestroy(terraformJob, destroyData, outputDestroy);
                    }

                    handleTerraformStateChange(terraformJob, terraformWorkingDir, executorTempDirectory, outputDestroy);
                }
            }

            if (!execution) {
                executeOnFailureOperationScripts(terraformJob, terraformWorkingDir, outputDestroy);
            }

            log.warn("Terraform destroy Executed Successfully: {}", execution);
            scriptAfterSuccess = executePostOperationScripts(terraformJob, terraformWorkingDir, outputDestroy, execution);

            logsService.flush();
            drainStructuredOutputQueue(terraformJob.getJobId());

            long destroyRevision = ContextRevision.next(terraformJob.getJobId());
            String destroyDeliveryState = "NOT_DURABLE";
            boolean hasDestroyOutput = (terraformJob.getLiveChanges() != null && !terraformJob.getLiveChanges().isEmpty())
                    || (terraformJob.getJobDiagnostics() != null && !terraformJob.getJobDiagnostics().isEmpty());
            if (execution || hasDestroyOutput) {
                destroyDeliveryState = applyStructuredOutputService.publishFinalApplySynchronous(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), destroyRevision,
                        terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
            }

            result = generateJobResult(scriptAfterSuccess, jobOutput, jobErrorOutput.toString());
            result.setDeliveryState(destroyDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(destroyRevision);
        } catch (IOException | ExecutionException | InterruptedException exception) {
            logsService.flush();
            String failureDeliveryState = "NOT_DURABLE";
            long failureRevision = ContextRevision.next(terraformJob.getJobId());
            try {
                drainStructuredOutputQueue(terraformJob.getJobId());
                if ((terraformJob.getJobDiagnostics() != null && !terraformJob.getJobDiagnostics().isEmpty()) || (terraformJob.getLiveChanges() != null && !terraformJob.getLiveChanges().isEmpty())) {
                    failureDeliveryState = applyStructuredOutputService.publishFinalApplySynchronous(
                            terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), failureRevision,
                            terraformJob.getLiveChanges(), terraformJob.getJobDiagnostics());
                }
            } catch (Exception e) {
                log.warn("Unable to publish final apply snapshot after destroy failure for job {}", terraformJob.getJobId(), e);
            }
            result = setError(exception, jobOutput);
            result.setDeliveryState(failureDeliveryState);
            result.setDeliveryTimestamp(System.currentTimeMillis());
            result.setDeliveryRevision(failureRevision);
            result.setExitCode(1);
        }
        return result;
    }

    private void publishFinalApplySnapshotIfStreamed(TerraformJob terraformJob, TerraformJsonEventParser eventParser,
                                                     List<Map<String, Object>> changes,
                                                     List<Map<String, Object>> jobDiagnostics) {
        if (changes.isEmpty() && !eventParser.hasSeenTerraformEvents() && jobDiagnostics.isEmpty()) {
            log.warn("Operation for job {} step {} produced no -json events; skipping the live structured snapshot",
                    terraformJob.getJobId(), terraformJob.getStepId());
            return;
        }
        applyStructuredOutputService.publishFinalApplySnapshot(
                terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(),
                changes, jobDiagnostics);
    }

    private StepOutputBuffer newStepOutput(File workingDirectory) {
        return StepOutputBuffer.forStep(stepOutputMemoryBytes, workingDirectory);
    }

    // The buffer belongs to the result it was handed to. Anything else (an unchecked exception, an
    // error, an early return with a plain String) closes it here, so a spilled file is never left behind.
    private ExecutorJobResult withStepOutput(TerraformJob terraformJob, File workingDirectory, java.util.function.Function<StepOutputBuffer, ExecutorJobResult> step) {
        StepOutputBuffer output = newStepOutput(workingDirectory);
        if (stepOutputArchiveService != null) {
            stepOutputArchiveService.start(output, terraformJob);
        }
        ExecutorJobResult result = null;
        try {
            result = step.apply(output);
            return result;
        } finally {
            RunVariablesFile.delete(workingDirectory);
            if (result == null || result.getOutputBuffer() != output) {
                output.close();
            }
        }
    }

    // The buffer travels with the result and is closed by whoever saves it (ExecutorJobImpl), once the
    // output has been uploaded.
    private ExecutorJobResult generateJobResult(boolean scriptAfterSuccess, StepOutputBuffer jobOutput, String jobErrorOutput) {
        ExecutorJobResult jobResult = new ExecutorJobResult();
        jobResult.setSuccessfulExecution(scriptAfterSuccess);
        jobResult.setOutputBuffer(jobOutput);
        jobResult.setOutputErrorLog(jobErrorOutput);

        return jobResult;
    }

    private boolean executePreOperationScripts(TerraformJob terraformJob, File workingDirectory, Consumer<String> output) {
        boolean scriptBeforeSuccess;
        if (terraformJob.getCommandList() != null) {
            scriptBeforeSuccess = scriptEngineService.execute(
                    terraformJob,
                    terraformJob
                            .getCommandList()
                            .stream()
                            .filter(command -> command.isBefore() && !command.isBeforeInit())
                            .collect(Collectors.toCollection(LinkedList::new)),
                    workingDirectory,
                    output);
        } else {
            log.warn("No commands to run before terraform operation Job {}", terraformJob.getJobId());
            scriptBeforeSuccess = true;
        }
        return scriptBeforeSuccess;
    }

    private boolean executePreInitScripts(TerraformJob terraformJob, File workingDirectory, Consumer<String> output) {
        boolean scriptBeforeInitSuccess;
        if (terraformJob.getCommandList() != null) {
            scriptBeforeInitSuccess = scriptEngineService.execute(
                    terraformJob,
                    terraformJob
                            .getCommandList()
                            .stream()
                            .filter(command -> command.isBeforeInit())
                            .collect(Collectors.toCollection(LinkedList::new)),
                    workingDirectory,
                    output);
        } else {
            log.warn("No commands to run before terraform init Job {}", terraformJob.getJobId());
            scriptBeforeInitSuccess = true;
        }
        return scriptBeforeInitSuccess;
    }

    private boolean executePostOperationScripts(TerraformJob terraformJob, File workingDirectory, Consumer<String> output, boolean execution) {
        boolean scriptAfterSuccess;
        if (execution) {
            if (terraformJob.getCommandList() != null) {
                scriptAfterSuccess = scriptEngineService.execute(
                        terraformJob,
                        terraformJob
                                .getCommandList()
                                .stream()
                                .filter(command -> command.isAfter())
                                .collect(Collectors.toCollection(LinkedList::new)),
                        workingDirectory,
                        output);
            } else {
                scriptAfterSuccess = true;
            }
        } else {
            scriptAfterSuccess = false;
        }

        log.warn("No commands to run after terraform operation Job {}", scriptAfterSuccess);
        return scriptAfterSuccess;
    }

    private void executeOnFailureOperationScripts(TerraformJob terraformJob, File workingDirectory, Consumer<String> output) {
            log.warn("Terraform operation failed, running onFailure scripts");
            if (terraformJob.getOnFailureList() != null) {
                scriptEngineService.execute(
                        terraformJob,
                        new LinkedList<>(terraformJob
                                .getOnFailureList()),
                        workingDirectory,
                        output);
            }

        log.warn("Terraform operation failed, running onFailure scripts completed");
    }

    private void handleTerraformStateChange(TerraformJob terraformJob, File terraformWorkingDirectory, File executorTempDirectory,
                                            Consumer<String> outputConsumer)
            throws IOException, ExecutionException, InterruptedException {
        log.info("Running Terraform show");
        TextStringBuilder jsonState = new TextStringBuilder();
        TextStringBuilder rawTfState = new TextStringBuilder();
        TextStringBuilder showError = new TextStringBuilder();
        TextStringBuilder statePullError = new TextStringBuilder();
        TerraformProcessData terraformProcessData = getTerraformProcessData(terraformJob, terraformWorkingDirectory, executorTempDirectory);
        terraformProcessData.setTerraformVariables(new HashMap());
        HashMap<String, String> backendCredentials = new HashMap<>();
        if (terraformJob.getEnvironmentVariables() != null) {
            terraformJob.getEnvironmentVariables().forEach((key, value) -> {
                if (BACKEND_CREDENTIAL_PREFIXES.stream().anyMatch(key::startsWith)) {
                    backendCredentials.put(key, value);
                }
            });
        }
        terraformProcessData.setTerraformEnvironmentVariables(AwsProviderConfigFiles.terraformEnvironment(terraformJob, backendCredentials));
        Boolean showJsonState = terraformClient.show(terraformProcessData,
                getStringConsumer(jsonState), getStringConsumer(showError)).get();
        Boolean showRawState = terraformClient.statePull(terraformProcessData,
                getStringConsumer(rawTfState), getStringConsumer(statePullError)).get();

        log.info("Terraform show returned {} chars, state pull {} chars", jsonState.length(), rawTfState.length());
        // Only stderr is logged on failure: stdout may already hold part of the state.
        if (!Boolean.TRUE.equals(showJsonState)) {
            log.warn("Terraform show failed for job {}: {}", terraformJob.getJobId(), showError);
        }
        if (!Boolean.TRUE.equals(showRawState)) {
            log.warn("Terraform state pull failed for job {}: {}", terraformJob.getJobId(), statePullError);
        }

        if (Boolean.TRUE.equals(showJsonState)) {
            log.info("Uploading terraform state json");
            try {
                terraformState.saveStateJson(terraformJob, jsonState.toString(), rawTfState.toString());
            } catch (RuntimeException e) {
                // The live Terraform state was already durably written by Terraform/OpenTofu's
                // own native backend as part of the apply/destroy that just ran above - this call
                // only persists a secondary history/audit copy (what the UI's state history and
                // rollback list reads from). A storage hiccup here must not make a successful
                // apply/destroy look like it failed, which would risk an unnecessary re-run (#3671).
                log.error("Unable to save terraform state history for job {}: {}", terraformJob.getJobId(), e.getMessage(), e);
                outputConsumer.accept("WARNING: the operation succeeded, but Terrakube could not save a state "
                        + "history snapshot (storage unavailable). The live Terraform state itself is unaffected - "
                        + "this only affects the state history/rollback list in the UI.\n");
            }

            TextStringBuilder jsonOutput = new TextStringBuilder();
            TextStringBuilder outputError = new TextStringBuilder();

            log.info("Checking terraform output json");
            Boolean showOutput = terraformClient.output(terraformProcessData,
                    getStringConsumer(jsonOutput), getStringConsumer(outputError)).get();
            log.info("Terraform output returned {} chars", jsonOutput.length());
            if (Boolean.TRUE.equals(showOutput)) {
                terraformJob.setTerraformOutput(jsonOutput.toString());
                terraformOutputsService.publishOutputs(
                        terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), jsonOutput.toString());
            } else {
                log.warn("Terraform output failed for job {}: {}", terraformJob.getJobId(), outputError);
            }

        }
    }

    // Mirrors what the real `terraform apply`/`terraform output` CLI prints after a successful
    // apply, rendered from the same JSON handleTerraformStateChange already fetched for the
    // structured outputs panel (terraformOutputsService.buildOutputsFromJson), rather than
    // re-running `terraform output` a second time.
    private void appendHumanReadableOutputs(TerraformJob terraformJob, Consumer<String> output) {
        String outputJson = terraformJob.getTerraformOutput();
        if (outputJson == null || outputJson.isBlank()) {
            return;
        }

        try {
            List<Map<String, Object>> outputs = terraformOutputsService.buildOutputsFromJson(outputJson);
            if (outputs.isEmpty()) {
                return;
            }

            output.accept("");
            output.accept("Outputs:");
            output.accept("");
            for (Map<String, Object> entry : outputs) {
                String name = String.valueOf(entry.get("name"));
                boolean sensitive = Boolean.TRUE.equals(entry.get("sensitive"));
                output.accept(name + " = " + (sensitive ? "<sensitive>" : renderOutputValue(entry.get("value"))));
            }
        } catch (IOException e) {
            log.warn("Unable to render human-readable outputs for job {}", terraformJob.getJobId(), e);
        }
    }

    private String renderOutputValue(Object value) {
        if (value == null) {
            return "null";
        }

        if (value instanceof String stringValue) {
            return "\"" + stringValue + "\"";
        }

        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return String.valueOf(value);
        }
    }

    @Override
    public String version() {
        String terraformVersion = "";
        TextStringBuilder terraformOutput = new TextStringBuilder();
        TextStringBuilder terraformErrorOutput = new TextStringBuilder();
        try {
            terraformClient.setOutputListener(response -> {
                terraformOutput.appendln(response);
            });
            terraformClient.setErrorListener(response -> {
                terraformErrorOutput.appendln(response);
            });
            terraformVersion = terraformClient.version().get();
        } catch (IOException | ExecutionException | InterruptedException exception) {
            describeFailure(exception, null);
        }
        return terraformVersion;
    }

    // Keep everything Terraform/OpenTofu already streamed to the console before the failure. The
    // previous behaviour replaced it all with just exception.getMessage(), so an operation that
    // failed late - a data source erroring after the plan diff was already printed, or the
    // terraform-spring-boot client's stream-drain watchdog firing on a large burst of output -
    // reached the UI and CLI as a bare "java.lang.RuntimeException: Failed to capture process
    // output stream" with none of the real Terraform output, and none of the real error (the
    // "Error: External Program Lookup Failed" / missing-python diagnostic, in the reported case)
    // that actually caused it.
    ExecutorJobResult setError(Exception exception, StepOutputBuffer streamedOutput) {
        StepOutputBuffer partialConsoleOutput = streamedOutput != null ? streamedOutput : new StepOutputBuffer();
        // Put the failure after what was already streamed, with a blank line between.
        if (partialConsoleOutput.sizeInBytes() > 0) {
            partialConsoleOutput.appendln("");
        }
        String message = describeFailure(exception, partialConsoleOutput);
        return generateJobResult(false, partialConsoleOutput, message);
    }

    // Logs and counts the failure and, when there is an output, writes the trailer that explains it.
    // Returns the message to report as the error of the step.
    private String describeFailure(Exception exception, StepOutputBuffer output) {
        String message = exception.getMessage() != null ? exception.getMessage() : exception.toString();
        log.error("Terraform operation failed: {}", message, exception);

        // A terraform-spring-boot stream-drain watchdog failure is an executor-side symptom, not the
        // Terraform diagnostic - the real error (an unset required variable, a missing provider) is
        // already in the output above. Count it and keep it clearly secondary so it never
        // masks the diagnostic the user actually needs.
        boolean streamDrainFailure = messageChainContains(exception, "Failed to capture process output stream");
        if (streamDrainFailure && meterRegistry != null) {
            meterRegistry.counter("terrakube.executor.process.stream.drain.timeouts").increment();
        }

        if (output != null) {
            output.appendln("Error: the Terrakube executor could not finish this operation");
            if (streamDrainFailure) {
                output.appendln("(secondary, executor-side) " + message);
                output.appendln("The Terraform/OpenTofu diagnostic above is the primary error.");
            } else {
                output.appendln(message);
            }
        }

        if (exception instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        return message;
    }

    private static boolean messageChainContains(Throwable throwable, String needle) {
        for (Throwable current = throwable; current != null && current != current.getCause(); current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains(needle)) {
                return true;
            }
        }
        return false;
    }

    // terraform-spring-boot invokes the -json line consumer from inside its process-output reader
    // loop; any exception thrown out of the consumer propagates back into that loop, kills the
    // reader thread and fails the whole run with "Failed to capture process output stream",
    // discarding every line already read. A dropped structured-progress update is recoverable; a
    // killed reader is not. (LogsServiceRedis.sendLogs guards the plain-log consumer for the same
    // reason.)
    private Consumer<String> guardConsumer(Consumer<String> lineConsumer) {
        return line -> {
            try {
                lineConsumer.accept(line);
            } catch (Exception e) {
                log.warn("Skipping a terraform output line that could not be processed: {}", e.getMessage(), e);
            }
        };
    }

    private boolean prepareTerraformOperation(TerraformJob terraformJob, File executorTempDirectory, File terraformWorkingDirectory, Consumer<String> output)
            throws IOException, ExecutionException, InterruptedException {
        terraformClient.setRedirectErrorStream(true);
        resolveTerraformVersion(terraformJob);

        if (!executePreInitScripts(terraformJob, terraformWorkingDirectory, output)) {
            log.warn("Skipping terraform init because before-init scripts failed for Job {}", terraformJob.getJobId());
            return false;
        }

        return executeTerraformInit(terraformJob, executorTempDirectory, terraformWorkingDirectory, output, output);
    }

    @Autowired
    private io.terrakube.executor.service.workspace.security.WorkspaceSecurity workspaceSecurity;

    private Closeable remoteStateConfig(TerraformJob job, TerraformProcessData data) throws IOException {
        return commandConfig(data, workspaceSecurity == null ? null : workspaceSecurity.remoteStateCredentials(job));
    }

    private static Closeable commandConfig(TerraformProcessData data, Path credentials) {
        if (credentials == null) return () -> {};
        var original = data.getTerraformEnvironmentVariables();
        var env = new HashMap<>(original);
        env.put("TF_CLI_CONFIG_FILE", credentials.toString());
        data.setTerraformEnvironmentVariables(env);
        return () -> {
            data.setTerraformEnvironmentVariables(original);
            Files.deleteIfExists(credentials);
        };
    }

    private boolean executeTerraformInit(TerraformJob terraformJob, File executorTempDirectory, File terraformWorkingDirectory, Consumer<String> output,
                                         Consumer<String> errorOutput) throws IOException, ExecutionException, InterruptedException {
        if (terraformJob.isShowHeader()) {
            initBanner(terraformJob, output);
        }

        TerraformProcessData terraformProcessData = getTerraformProcessData(terraformJob, terraformWorkingDirectory, executorTempDirectory);
        terraformProcessData.setTerraformVariables(new HashMap<>());

        // Binary cache: try to restore from cloud storage before init triggers a download.
        boolean binaryWasAlreadyCached = ensureBinaryCached(terraformJob);

        boolean initSuccessful;

        var credentials = workspaceSecurity == null ? null : workspaceSecurity.initCredentials(terraformJob);
        try (var ignored = commandConfig(terraformProcessData, credentials)) {
            if (terraformJob.isShowHeader()) {
                initSuccessful = Boolean.TRUE.equals(terraformClient.init(terraformProcessData, output, errorOutput).get());
            } else {
                // Remote operations (CLI-driven runs) keep init quiet on success, but the
                // stream must still reach the step output when init fails; otherwise the
                // error is only visible in the executor log and the client sees an empty
                // step. Buffer the lines (stderr is merged into stdout via
                // setRedirectErrorStream) and flush them on failure.
                TextStringBuilder initOutput = new TextStringBuilder();
                Consumer<String> quietOutput = s -> {
                    if (echoToServiceLog) {
                        log.info(s);
                    }
                    initOutput.appendln(s);
                };
                initSuccessful = Boolean.TRUE.equals(terraformClient.init(terraformProcessData, quietOutput, quietOutput).get());
                if (!initSuccessful) {
                    output.accept(initOutput.toString());
                }
            }
        }

        // Binary cache: if the binary was freshly downloaded (not previously in storage),
        // upload it to storage so the next pod can restore it.
        if (initSuccessful && !binaryWasAlreadyCached) {
            saveBinaryToCache(terraformJob);
        }

        log.warn("Terraform init Executed Successfully: {}", initSuccessful);
        return initSuccessful;
    }

    /**
     * Scripts find terraform/tofu on their PATH only once the job's version is in the local binary
     * cache. Plan, apply and destroy get it through init; this gets it the same way for a step that
     * only runs scripts: resolve the version, restore the binary from cloud storage when it's there,
     * otherwise download it and cache it for the next executor.
     */
    @Override
    public void installBinary(TerraformJob terraformJob) throws IOException {
        String requestedVersion = terraformJob.getTerraformVersion();
        if (requestedVersion == null || requestedVersion.isBlank()) {
            return;
        }

        resolveTerraformVersion(terraformJob);
        boolean binaryWasAlreadyCached = ensureBinaryCached(terraformJob);

        TerraformDownloader downloader = createTerraformDownloader();
        String version = terraformJob.getTerraformVersion();
        String binaryPath = terraformJob.isTofu()
                ? downloader.downloadTofuVersion(version)
                : downloader.downloadTerraformVersion(version);
        log.info("{} {} is available at {} for job {}", getIaCType(terraformJob), version, binaryPath, terraformJob.getJobId());

        if (!binaryWasAlreadyCached) {
            saveBinaryToCache(terraformJob);
        }
    }

    /**
     * Replace a workspace version constraint (e.g. {@code >= 1.3.0}, {@code ~> 1.9}) on the job
     * with the concrete version it resolves to, so every process built for this job afterwards
     * sees a real version. terraform-client only resolves the constraint for the download and
     * gates {@code -json} on the raw string, where any constraint compares below 0.15.2 - plan,
     * apply and destroy then silently ran without {@code -json} and produced no structured output.
     * Scripts also get the concrete version in {@code terraformVersion} and on their PATH.
     * If resolution fails the job keeps its original value and the library behaves as before.
     * The downloader is built even without a version, so a release list that can't be fetched
     * fails the job here with a clear error instead of a bare NullPointerException inside init.
     *
     * @throws IOException a release list couldn't be fetched (see {@link #createTerraformDownloader}).
     */
    void resolveTerraformVersion(TerraformJob terraformJob) throws IOException {
        TerraformDownloader downloader = createTerraformDownloader();
        String requestedVersion = terraformJob.getTerraformVersion();
        if (requestedVersion == null || requestedVersion.isBlank()) {
            return;
        }

        try {
            String resolvedVersion = terraformJob.isTofu()
                    ? withoutVersionPrefix(downloader.resolveTofuVersion(requestedVersion))
                    : downloader.resolveTerraformVersion(requestedVersion);

            if (resolvedVersion != null && !resolvedVersion.isBlank() && !resolvedVersion.equals(requestedVersion)) {
                log.info("Resolved {} version \"{}\" to {} for job {}", getIaCType(terraformJob), requestedVersion,
                        resolvedVersion, terraformJob.getJobId());
                terraformJob.setTerraformVersion(resolvedVersion);
                // Only a constraint gets here (an exact version, or one the API already pinned, resolves
                // to itself). Pin the result so the job's later steps use the same version.
                if (jobVersionPinner != null) {
                    jobVersionPinner.pin(terraformJob.getOrganizationId(), terraformJob.getJobId(), resolvedVersion);
                }
            }
        } catch (Exception e) {
            log.warn("Unable to resolve {} version \"{}\" for job {}, using it as-is: {}", getIaCType(terraformJob),
                    requestedVersion, terraformJob.getJobId(), e.getMessage());
        }
    }

    /**
     * The OpenTofu release list names versions "v1.12.5". The rest of the job expects a plain number:
     * the API refuses to pin anything else, and BashEngine adds its own "v" to the tofu directory on
     * the PATH of scripts.
     */
    private static String withoutVersionPrefix(String version) {
        return version != null && version.startsWith("v") ? version.substring(1) : version;
    }

    /**
     * terraform-client's TerraformDownloader constructor fetches both release lists (Terraform and
     * OpenTofu, whatever the job uses) and, when a fetch fails, only logs the HTTP error and then
     * throws a NullPointerException on the missing list. Every init/plan/apply builds a new
     * downloader, so a job hitting this would die with that bare NPE, and no cached binary can help
     * because the library resolves the binary path from the list. That NPE (its message names
     * {@code terraformReleases} or {@code tofuReleases}) becomes an IOException naming the list and
     * the URL; any other NPE is a different bug and is rethrown unchanged.
     */
    private TerraformDownloader createTerraformDownloader() throws IOException {
        try {
            return terraformClient.createTerraformDownloader();
        } catch (NullPointerException e) {
            String message = String.valueOf(e.getMessage());
            boolean tofu = message.contains("tofuReleases");
            if (!tofu && !message.contains("terraformReleases")) {
                throw e;
            }
            String configuredUrl = tofu ? terraformClient.getTofuReleasesUrl() : terraformClient.getTerraformReleasesUrl();
            String url = configuredUrl != null && !configuredUrl.isBlank() ? configuredUrl
                    : tofu ? TerraformDownloader.TOFU_RELEASES_URL : TerraformDownloader.TERRAFORM_RELEASES_URL;
            String hint;
            if (!tofu) {
                hint = "Check that " + url + " is reachable from the executor, or point CustomTerraformReleasesUrl at a reachable releases index.";
            } else if (url.contains("api.github.com")) {
                hint = "GitHub may be rate limiting the executor; retry later, or point CustomTofuReleasesUrl at a reachable releases index "
                        + "(the default, the Terrakube API's /tofu/index.json, caches the list).";
            } else {
                hint = "Check that " + url + " is reachable from the executor, or point CustomTofuReleasesUrl at a reachable releases index.";
            }
            throw new IOException(String.format("Could not fetch the %s releases list from %s. %s The HTTP error is in the executor log.",
                    tofu ? "OpenTofu" : "Terraform", url, hint), e);
        }
    }

    /**
     * Ensure the terraform/tofu binary is available locally, restoring it from cloud storage if
     * needed, and self-healing an invalid local cache (see {@link BinaryCacheRecoveryService}).
     *
     * @return true if the binary is already cached and ready to use, false if the library still
     *         needs to download it.
     * @throws BinaryCacheRecoveryException an invalid artifact couldn't be removed; fail the job
     *         here rather than let {@code init} run against a cache still known to be broken.
     */
    private boolean ensureBinaryCached(TerraformJob terraformJob) throws BinaryCacheRecoveryException {
        try {
            TerraformDownloader downloader = terraformClient.createTerraformDownloader();
            boolean tofu = terraformJob.isTofu();
            String resolvedVersion = tofu
                    ? downloader.resolveTofuVersion(terraformJob.getTerraformVersion())
                    : downloader.resolveTerraformVersion(terraformJob.getTerraformVersion());

            BinaryCacheRecoveryService.Resolution resolution = binaryCacheRecoveryService.resolve(resolvedVersion, tofu);
            return resolution.alreadyAvailable();
        } catch (BinaryCacheRecoveryException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Binary cache check failed, falling back to normal download: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Save the terraform/tofu binary to cloud storage after it was freshly
     * downloaded by the library.
     */
    private void saveBinaryToCache(TerraformJob terraformJob) {
        if (binaryCacheRecoveryService != null && binaryCacheRecoveryService.isApiBinaryCacheEnabled()) {
            return;
        }
        try {
            TerraformDownloader downloader = terraformClient.createTerraformDownloader();
            boolean tofu = terraformJob.isTofu();
            String resolvedVersion = tofu
                    ? downloader.resolveTofuVersion(terraformJob.getTerraformVersion())
                    : downloader.resolveTerraformVersion(terraformJob.getTerraformVersion());

            String binaryPath = downloader.getTerraformBinaryPath(resolvedVersion, tofu);
            File binaryFile = new File(binaryPath);

            // Only ever cache a binary that actually passes the same check a restore would have
            // to pass - an incomplete extraction must not be uploaded and handed to every other pod.
            if (binaryCacheRecoveryService.isValidExecutable(binaryFile)) {
                String os = BinaryArchiveLocator.os();
                String arch = BinaryArchiveLocator.arch();
                log.info("Caching binary to cloud storage: {} version {} ({}_{})", tofu ? "tofu" : "terraform", resolvedVersion, os, arch);
                terraformState.saveTerraformBinary(resolvedVersion, tofu, os, arch, binaryFile);
            } else {
                log.warn("Binary file not valid at {} after init, cannot cache to storage", binaryPath);
            }
        } catch (Exception e) {
            log.warn("Failed to cache binary to cloud storage: {}", e.getMessage());
        }
    }

    private HashMap<String, String> getWorkspaceParameters(HashMap<String, String> parameters) {
        return parameters != null ? parameters : new HashMap<>();
    }

    // show, state pull and output print the state and output values in plain text, secrets included,
    // so they are only buffered, never logged.
    private Consumer<String> getStringConsumer(TextStringBuilder terraformOutput) {
        return terraformOutput::appendln;
    }

    private void initBanner(TerraformJob terraformJob, Consumer<String> output) {
        AnsiFormat colorMessage = enableColorOutput ? new AnsiFormat(GREEN_TEXT(), BLACK_BACK(), BOLD()) : new AnsiFormat(WHITE_TEXT(), BLACK_BACK(), BOLD());
        output.accept(colorize(STEP_SEPARATOR, colorMessage));
        output.accept(
                colorize("Initializing Terrakube Job " + terraformJob.getJobId() + " Step " + terraformJob.getStepId(),
                        colorMessage));
        output.accept(colorize(String.format("Running %s ", getIaCType(terraformJob)) + terraformJob.getTerraformVersion(), colorMessage));
        output.accept(colorize("\n\n" + STEP_SEPARATOR, colorMessage));
        output.accept(colorize(String.format("Running %s Init: ", getIaCType(terraformJob)), colorMessage));
    }

    private String getIaCType(TerraformJob terraformJob) {
        return terraformJob.isTofu() ? "Tofu" : "Terraform";
    }

    private void showTerraformMessage(TerraformJob terraformJob, String operation, Consumer<String> output) {
        AnsiFormat colorMessage = enableColorOutput ? new AnsiFormat(GREEN_TEXT(), BLACK_BACK(), BOLD()) : new AnsiFormat(WHITE_TEXT(), BLACK_BACK(), BOLD());
        output.accept(colorize(STEP_SEPARATOR, colorMessage));
        output.accept(colorize(String.format("Running %s ", getIaCType(terraformJob)) + operation, colorMessage));
        output.accept(colorize(STEP_SEPARATOR, colorMessage));
    }

    private TerraformProcessData getTerraformProcessData(
            TerraformJob terraformJob,
            File terraformWorkingDir,
            File workspaceRootDirectory
    ) {

        terraformState.getBackendStateFile(
                terraformJob.getOrganizationId(),
                terraformJob.getWorkspaceId(),
                terraformJob.getJobId(),
                terraformJob.getStepId(),
                terraformWorkingDir,
                terraformJob.getTerraformVersion()
        );

        Map<String, String> backendEnv = terraformState.getBackendEnvironmentVariables(
                terraformJob.getOrganizationId(),
                terraformJob.getWorkspaceId(),
                terraformJob.getJobId(),
                terraformJob.getStepId()
        );
        if (backendEnv != null && !backendEnv.isEmpty()) {
            if (terraformJob.getEnvironmentVariables() == null) {
                terraformJob.setEnvironmentVariables(new HashMap<>());
            }
            terraformJob.getEnvironmentVariables().putAll(backendEnv);
        }

        File sshKeyFile = null;

        if (terraformJob.isSsh()
                && terraformJob.getModuleSshKey() != null
                && !terraformJob.getModuleSshKey().isEmpty()) {

            sshKeyFile = getFile(workspaceRootDirectory, sshKeyFile);

            log.warn("1 - Using module SSH key from root workspace: {}",
                    sshKeyFile != null ? sshKeyFile.getAbsolutePath() : null);

        } else if (terraformJob.isSsh()) {

            sshKeyFile = getSshFile(workspaceRootDirectory, terraformJob);

            log.warn("2 - Using SSH key from: {}",
                    sshKeyFile != null ? sshKeyFile.getAbsolutePath() : null);

        } else if (terraformJob.getModuleSshKey() != null
                && !terraformJob.getModuleSshKey().isEmpty()) {

            sshKeyFile = getFile(workspaceRootDirectory, sshKeyFile);

            log.warn("3 - Using module SSH key from root workspace: {}",
                    sshKeyFile != null ? sshKeyFile.getAbsolutePath() : null);

        } else {
            log.warn("Not using any SSH key to download modules");
        }

        HashMap<String, String> environmentVariables = loadTempEnvironmentVariables(
                workspaceRootDirectory,
                terraformWorkingDir,
                terraformJob
        );
        environmentVariables = withoutRejectedBackendConfig(environmentVariables, terraformJob);
        if (hasRunVariablesFile(terraformJob)) {
            File runVariablesFile = writeRunVariablesFile(terraformJob, workspaceRootDirectory);
            // Copied so the job's own map never accumulates arguments across the calls of one step.
            environmentVariables = new HashMap<>(environmentVariables);
            for (String command : List.of("plan", "destroy")) {
                String name = "TF_CLI_ARGS_" + command;
                environmentVariables.put(name, RunVariablesFile.addVarFile(environmentVariables.get(name), runVariablesFile));
            }
        }

        return TerraformProcessData.builder()
                .terraformVersion(terraformJob.getTerraformVersion())
                .terraformVariables(argumentVariables(terraformJob))
                .terraformEnvironmentVariables(AwsProviderConfigFiles.terraformEnvironment(terraformJob, environmentVariables))
                .workingDirectory(terraformWorkingDir)
                .refresh(terraformJob.isRefresh())
                .refreshOnly(terraformJob.isRefreshOnly())
                .tofu(terraformJob.isTofu())
                .sshFile(sshKeyFile)
                .build();
    }

    /**
     * The HTTP backend replaces the workspace's own backend, and Terraform rejects any {@code -backend-config} key it
     * does not know. State no longer goes through the arguments written for S3, azurerm or gcs, so they are left out.
     */
    private HashMap<String, String> withoutRejectedBackendConfig(HashMap<String, String> environmentVariables, TerraformJob terraformJob) {
        String name = "TF_CLI_ARGS_init";
        if (!terraformState.rejectsBackendConfigArguments() || environmentVariables == null) {
            return environmentVariables;
        }
        BackendConfigArguments.Stripped stripped = BackendConfigArguments.strip(environmentVariables.get(name));
        if (stripped.removed().isEmpty()) {
            return environmentVariables;
        }
        log.warn("Job {} ignores the -backend-config arguments of {} ({}): state is kept by the Terrakube HTTP backend, which does not accept them",
                terraformJob.getJobId(), name, String.join(", ", stripped.removed()));
        // Copied so the job's own map keeps what the user set.
        HashMap<String, String> copy = new HashMap<>(environmentVariables);
        if (stripped.arguments() == null) {
            copy.remove(name);
        } else {
            copy.put(name, stripped.arguments());
        }
        return copy;
    }

    private static boolean hasRunVariablesFile(TerraformJob terraformJob) {
        return terraformJob.getHclVariables() != null && !terraformJob.getHclVariables().isEmpty();
    }

    private File writeRunVariablesFile(TerraformJob terraformJob, File workspaceRootDirectory) {
        try {
            return RunVariablesFile.write(workspaceRootDirectory, terraformJob.getHclVariables());
        } catch (IOException e) {
            // The message never carries a value.
            throw new IllegalStateException("Could not write the variable file of the run", e);
        }
    }

    /**
     * The variables passed as {@code --var}. Those that also go to the variable file are left out: Terraform applies
     * arguments in order, so a second definition of the same name would replace the typed one.
     */
    private static HashMap<String, String> argumentVariables(TerraformJob terraformJob) {
        HashMap<String, String> variables = terraformJob.getVariables();
        if (variables == null || !hasRunVariablesFile(terraformJob)) {
            return variables;
        }
        HashMap<String, String> arguments = new HashMap<>(variables);
        arguments.keySet().removeAll(terraformJob.getHclVariables().keySet());
        return arguments;
    }

    private File getFile(File workspaceRootDirectory, File sshKeyFile) {

        if (workspaceRootDirectory == null) {
            log.error("Error SSH getFile - workspaceRootDirectory is null");
            return sshKeyFile;
        }

        String folderPath = String.format(SSH_DIRECTORY_MODULE, workspaceRootDirectory);

        File folder = new File(folderPath);

        if (!folder.exists() || !folder.isDirectory()) {
            log.error("Error SSH getFile - invalid SSH module folder='{}'", folder.getAbsolutePath());
            return sshKeyFile;
        }

        Collection<File> files = FileUtils.listFiles(folder, null, false);

        for (File file : files) {

            if (file.getName().startsWith("id_")) {
                sshKeyFile = file;
            }
        }

        return sshKeyFile;
    }

    private File getSshFile(File workspaceRootDirectory, TerraformJob terraformJob) {

        if (workspaceRootDirectory == null) {
            log.error("Error SSH getSshFile - workspaceRootDirectory is null");
            return null;
        }

        String sshFileName = terraformJob.getVcsType().split("~")[1];
        File sshDirectory = new File(String.format(SSH_DIRECTORY, workspaceRootDirectory));

        return new File(sshDirectory, sshFileName);
    }

    public HashMap<String, String> loadTempEnvironmentVariables(File workspaceRootDirectory, File workingDirectory, TerraformJob terraformJob) {
        String workingEnvTemp = workingDirectory.getAbsolutePath() + "/.terrakube_temp_env";
        Path pathEnv = Paths.get(workingEnvTemp);
        if (Files.exists(pathEnv)) {
            log.info("File .terrakube_env exists, loading environment variables to terraform/tofu process");
            try (BufferedReader reader = Files.newBufferedReader(pathEnv)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] split = line.split("=");
                    log.info("Loading {}", split[0]);
                    terraformJob.getEnvironmentVariables().put(split[0], split[1]);
                }
            } catch (IOException e) {
                log.error("Error reading file: {}", e.getMessage());
            }
        } else {
            log.info("File terrakube_env does not exist");
        }

        if (DynamicCredentialFlags.isEnabled(terraformJob.getEnvironmentVariables(), "ENABLE_DYNAMIC_CREDENTIALS_AWS")) {
            log.info("AWS_WEB_IDENTITY_TOKEN_FILE updating location to: {}", workspaceRootDirectory.getAbsolutePath() + "/terrakube_config_dynamic_credentials_aws.txt");
            terraformJob.getEnvironmentVariables().put("AWS_WEB_IDENTITY_TOKEN_FILE", workspaceRootDirectory.getAbsolutePath() + "/terrakube_config_dynamic_credentials_aws.txt");
        }

        if (DynamicCredentialFlags.isEnabled(terraformJob.getEnvironmentVariables(), "ENABLE_DYNAMIC_CREDENTIALS_GCP")) {
            log.info("GOOGLE_APPLICATION_CREDENTIALS updating location to: {}", workspaceRootDirectory.getAbsolutePath() + "/terrakube_config_dynamic_credentials.json");
            terraformJob.getEnvironmentVariables().put("GOOGLE_APPLICATION_CREDENTIALS", workspaceRootDirectory.getAbsolutePath() + "/terrakube_config_dynamic_credentials.json");
        }

        return terraformJob.getEnvironmentVariables();
    }
}
