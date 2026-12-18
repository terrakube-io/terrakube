package io.terrakube.api.plugin.vcs;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.cost.InfracostContextExtractor;
import io.terrakube.api.plugin.cost.InfracostSummary;
import io.terrakube.api.plugin.context.ContextPatchApplier;
import io.terrakube.api.plugin.logs.StepOutputReader;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GithubCommitStatus;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitlabCommitStatus;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.PolicyEvaluationRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.policy.PolicyEvaluation;
import io.terrakube.api.rs.policy.PolicyEvaluationStatus;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.PrApplyRequirement;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
public class PrCommentService {

    private static final int MAX_COMMENT_LENGTH = 60000;
    private static final int MAX_TABLE_ROWS = 50;
    private static final Set<VcsType> PR_COMMENT_SUPPORTED_VCS = EnumSet.of(VcsType.GITHUB, VcsType.GITLAB, VcsType.BITBUCKET);
    private static final Pattern RUN_SUMMARY_PATTERN = Pattern.compile(
            // The "N to import, " clause only appears when the plan includes an import block -
            // optional, and always first when present (matches Terraform/OpenTofu's own
            // "Plan: N to import, N to add, N to change, N to destroy." message ordering).
            "(Plan: (?:\\d+ to import, )?\\d+ to add, \\d+ to change, \\d+ to destroy\\."
            + "|No changes\\. Your infrastructure matches the configuration\\."
            + "|Apply complete! Resources: \\d+ added, \\d+ changed, \\d+ destroyed\\.)");
    GitHubWebhookService gitHubWebhookService;
    GitLabWebhookService gitLabWebhookService;
    BitBucketWebhookService bitBucketWebhookService;
    JobRepository jobRepository;
    StepRepository stepRepository;
    StorageTypeService storageTypeService;
    StepOutputReader stepOutputReader;
    ObjectMapper objectMapper;
    PolicyEvaluationRepository policyEvaluationRepository;
    InfracostContextExtractor infracostContextExtractor;

    @Value("${io.terrakube.ui.url:}")
    String uiUrl;

    WebhookEventRepository webhookEventRepository;

    @Autowired
    public PrCommentService(GitHubWebhookService gitHubWebhookService, GitLabWebhookService gitLabWebhookService,
            BitBucketWebhookService bitBucketWebhookService, JobRepository jobRepository, StepRepository stepRepository,
            StorageTypeService storageTypeService, StepOutputReader stepOutputReader, ObjectMapper objectMapper,
            PolicyEvaluationRepository policyEvaluationRepository,
            InfracostContextExtractor infracostContextExtractor, WebhookEventRepository webhookEventRepository) {
        this.gitHubWebhookService = gitHubWebhookService;
        this.webhookEventRepository = Objects.requireNonNull(webhookEventRepository, "webhookEventRepository");
        this.gitLabWebhookService = gitLabWebhookService;
        this.bitBucketWebhookService = bitBucketWebhookService;
        this.jobRepository = jobRepository;
        this.stepRepository = stepRepository;
        this.storageTypeService = storageTypeService;
        this.stepOutputReader = stepOutputReader;
        this.objectMapper = objectMapper;
        this.policyEvaluationRepository = policyEvaluationRepository;
        this.infracostContextExtractor = infracostContextExtractor != null
                ? infracostContextExtractor
                : new InfracostContextExtractor(storageTypeService, objectMapper);
    }

    public PrCommentService(GitHubWebhookService gitHubWebhookService, GitLabWebhookService gitLabWebhookService,
            BitBucketWebhookService bitBucketWebhookService, JobRepository jobRepository, StepRepository stepRepository,
            StorageTypeService storageTypeService, StepOutputReader stepOutputReader, ObjectMapper objectMapper,
            PolicyEvaluationRepository policyEvaluationRepository, WebhookEventRepository webhookEventRepository) {
        this(gitHubWebhookService, gitLabWebhookService, bitBucketWebhookService, jobRepository, stepRepository,
                storageTypeService, stepOutputReader, objectMapper, policyEvaluationRepository, null,
                webhookEventRepository);
    }

    public PrCommentService(GitHubWebhookService gitHubWebhookService, GitLabWebhookService gitLabWebhookService,
            BitBucketWebhookService bitBucketWebhookService, JobRepository jobRepository, StepRepository stepRepository,
            StorageTypeService storageTypeService, StepOutputReader stepOutputReader, ObjectMapper objectMapper,
            WebhookEventRepository webhookEventRepository) {
        this(gitHubWebhookService, gitLabWebhookService, bitBucketWebhookService, jobRepository, stepRepository,
                storageTypeService, stepOutputReader, objectMapper, null, null, webhookEventRepository);
    }

    public void postPlanResult(Job job) {
        if (job.getPrNumber() == null || job.getPrNumber() == 0) return;

        try {
            publishPlanComment(job);
        } finally {
            // The commit status is keyed by commit and context, so sending it again is harmless, and
            // it must go out whether or not the comment was (re)published by this pass: a status that
            // failed once would otherwise never be retried and the check would stay pending.
            sendPolicyCommitStatus(job);
        }
    }

    /**
     * Ask the reviewer to check the commit before planning or the plan before applying.
     * A PR apply only needs the first notice. The final result replaces the notice.
     */
    public void postPlanAwaitingApproval(Job job) {
        if (job.getPrNumber() == null || job.getPrNumber() == 0 || (job.isAutoApply() && !job.isPlanApprovalPending())) return;

        // A failure here must not stop the job from waiting for its approval.
        try {
            publishPlanComment(job, true);
        } catch (Exception e) {
            log.error("Error posting PR comment for job {} waiting for approval: {}", job.getId(), e.getMessage());
        }
    }

    private void publishPlanComment(Job job) {
        if (!job.isPrCommentInterim() && alreadyPublished(job)) return;
        if (!job.isPrCommentInterim() && job.getWorkspace().isRequireApproveToPlan()
                && jobRepository.existsByWorkspaceAndPrNumberAndIdGreaterThanAndCommitIdNot(
                        job.getWorkspace(), job.getPrNumber(), job.getId(), job.getCommitId())) return;

        if (job.isPrCommentInterim() && commentTakenByNewerJob(job)) {
            log.info("Comment {} on PR #{} now belongs to a newer job, leaving it as it is for job {}",
                    job.getPrCommentId(), job.getPrNumber(), job.getId());
            job.setPrCommentInterim(false);
            jobRepository.updatePrCommentInterim(job.getId(), false);
            return;
        }

        publishPlanComment(job, false);
    }

    /**
     * Jobs of one pull request share a comment (see {@link #findReusablePlanCommentId}), and a plan-only job
     * does not queue behind a job that waits for approval. The newer job's plan must not be overwritten when
     * the older one ends.
     */
    private boolean commentTakenByNewerJob(Job job) {
        return jobRepository.existsByWorkspaceAndPrNumberAndIdGreaterThanAndPrCommentId(
                job.getWorkspace(), job.getPrNumber(), job.getId(), job.getPrCommentId());
    }

    private void publishPlanComment(Job job, boolean interim) {
        String planOutput = job.isPlanApprovalPending() ? null : fetchPlanDiffText(job);
        String markdownComment = formatPlanComment(job, planOutput);

        String existingCommentId = job.getPrCommentId() != null && !job.getPrCommentId().isBlank()
                ? job.getPrCommentId()
                : job.isAutoApply() ? null : findReusablePlanCommentId(job);
        String commentId = existingCommentId != null
                ? attemptUpdateComment(job, existingCommentId, markdownComment)
                : attemptPostComment(job, markdownComment);
        boolean wasInterim = job.isPrCommentInterim();
        // A failed final result stays marked as interim, so that the next pass tries it again.
        if (commentId != null) {
            job.setPrCommentId(commentId);
            job.setPrCommentInterim(interim);
        }
        recordCommentOutcome(job);
        if (job.isPrCommentInterim() != wasInterim) {
            jobRepository.updatePrCommentInterim(job.getId(), job.isPrCommentInterim());
        }
    }

    /**
     * A job whose result is already on the pull request is not published again (#3729). The scheduler
     * processes a completed job more than once (the status change triggers an immediate run and the
     * recurring trigger fires another, possibly on a different API replica), and each pass used to post
     * a new comment. The job is read fresh at the start of every pass, under the per-job execution lock,
     * so its {@code prCommentId} is what the last pass recorded.
     */
    private boolean alreadyPublished(Job job) {
        boolean published = job.getPrCommentId() != null && !job.getPrCommentId().isBlank();
        if (published) {
            log.info("Result of job {} was already published to PR #{} (comment {}), skipping", job.getId(),
                    job.getPrNumber(), job.getPrCommentId());
        }
        return published;
    }

    /**
     * Stores only the two columns this service changes. Saving the whole job would write back every field
     * of an instance that was read before the comment request, which can take seconds: it would overwrite
     * anything changed in the meantime and, if the job was pruned in that time, write the row again.
     */
    private void recordCommentOutcome(Job job) {
        jobRepository.updatePrComment(job.getId(), job.getPrCommentId(), job.getPrCommentError());
    }

    /**
     * Reuses the comment from the most recent prior plan job on this same PR (if any) so
     * repeated replans update one running comment instead of stacking a new one per push.
     * Apply jobs are excluded so the apply audit trail is never overwritten in place.
     */
    private String findReusablePlanCommentId(Job job) {
        return jobRepository.findFirstByWorkspaceAndPrNumberAndIdNotAndAutoApplyFalseAndPrCommentIdIsNotNullOrderByIdDesc(
                        job.getWorkspace(), job.getPrNumber(), job.getId())
                .map(Job::getPrCommentId)
                .orElse(null);
    }

    public void postApplyResult(Job job) {
        publishApplyResult(job, null);
    }

    public void postExpiredApplyResult(Job job, String reason) {
        publishApplyResult(job, reason);
    }

    private void publishApplyResult(Job job, String expiryReason) {
        if (job.getPrNumber() == null || job.getPrNumber() == 0) return;

        if (!job.isPrCommentInterim() && alreadyPublished(job)) return;

        String markdownComment;
        if (declinedBeforePlanning(job)) {
            markdownComment = declinedRequestComment(job, "apply", "No apply ran.");
        } else if (expiryReason != null) {
            markdownComment = "## Terrakube apply expired\n\n**Workspace:** " + job.getWorkspace().getName()
                    + "\n\n**Job:** " + jobReference(job) + "\n\n" + expiryReason + "\n";
        } else {
            markdownComment = formatApplyComment(job, fetchStepOutputText(job));
        }
        String commentId = job.isPrCommentInterim()
                ? attemptUpdateComment(job, job.getPrCommentId(), markdownComment)
                : attemptPostComment(job, markdownComment);
        if (commentId != null && job.isPrCommentInterim()) {
            job.setPrCommentInterim(false);
            jobRepository.updatePrCommentInterim(job.getId(), false);
        }
        // Remembered only so a repeated completion pass does not post the apply result again.
        // Plan replans never reuse an apply job's comment (see findReusablePlanCommentId).
        if (commentId != null) {
            job.setPrCommentId(commentId);
        }
        recordCommentOutcome(job);
    }

    private String attemptPostComment(Job job, String markdownComment) {
        VcsType vcsType = job.getWorkspace().getVcs().getVcsType();
        try {
            String commentId = postComment(job, markdownComment);
            if (commentId != null) {
                job.setPrCommentError(null);
            } else if (PR_COMMENT_SUPPORTED_VCS.contains(vcsType)) {
                job.setPrCommentError(buildFailureMessage(job));
            }
            return commentId;
        } catch (Exception e) {
            log.error("Error posting PR comment for job {}: {}", job.getId(), e.getMessage());
            if (PR_COMMENT_SUPPORTED_VCS.contains(vcsType)) {
                job.setPrCommentError(buildFailureMessage(job));
            }
            return null;
        }
    }

    private String buildFailureMessage(Job job) {
        return "Failed to post comment on pull request #" + job.getPrNumber()
                + ". Verify the VCS connection has write access to pull requests.";
    }

    /**
     * Tries to edit the existing thread comment in place; falls back to posting a new comment
     * if the update fails (e.g. the original comment was deleted), so the plan result is never
     * silently dropped.
     */
    private String attemptUpdateComment(Job job, String commentId, String markdownComment) {
        try {
            if (updateComment(job, commentId, markdownComment)) {
                job.setPrCommentError(null);
                return commentId;
            }
        } catch (Exception e) {
            log.error("Error updating PR comment {} for job {}: {}", commentId, job.getId(), e.getMessage());
        }
        return attemptPostComment(job, markdownComment);
    }

    private boolean updateComment(Job job, String commentId, String markdownComment) {
        switch (job.getWorkspace().getVcs().getVcsType()) {
            case GITHUB:
                return gitHubWebhookService.updatePrComment(job, commentId, markdownComment);
            case GITLAB:
                return gitLabWebhookService.updateMergeRequestNote(job, commentId, markdownComment);
            case BITBUCKET:
                return bitBucketWebhookService.updatePrComment(job, commentId, markdownComment);
            default:
                return false;
        }
    }

    /**
     * job.getTerraformPlan() is a storage pointer to the binary .tfplan file, and
     * job.getOutput() is just append-only step-completion markers - neither holds the
     * human-readable console text. The real diff/summary text lives in the plan/apply step's
     * console output, the same place the job details UI reads it from.
     *
     * <p>A custom TCL template can run extra steps after the plan/apply step itself (a
     * notification, a cost-estimation call, ...), each as its own {@link Step} with a higher
     * step number - so the highest-numbered step isn't reliably the Terraform step. Search
     * backward from the last step for the first one whose output actually contains a
     * recognizable plan/apply summary line, and only fall back to the literal last step (the
     * previous behavior) if none do - e.g. the run failed before Terraform printed one.
     */
    private String fetchStepOutputText(Job job) {
        // job.getStep() is a lazy collection: callers here include ScheduleJob's
        // doRunExecution path, which reads the job outside any open Hibernate session, so
        // touching the proxy throws LazyInitializationException. Load steps explicitly instead.
        List<Step> steps = stepRepository.findByJobId(job.getId());
        if (steps.isEmpty()) {
            return null;
        }

        List<Step> stepsNewestFirst = steps.stream()
                .sorted(Comparator.comparingInt(Step::getStepNumber).reversed())
                .collect(Collectors.toList());

        String lastStepOutput = null;
        for (Step step : stepsNewestFirst) {
            String output = stepOutputReader.read(job, step);
            if (lastStepOutput == null) {
                lastStepOutput = output;
            }
            if (matchRunSummary(output) != null) {
                return output;
            }
        }

        return lastStepOutput;
    }

    /**
     * Prefers the plan's rendered diff persisted separately from the step's console output (see
     * {@code PlanStructuredOutputService.publishRenderedPlanText}, #3673). Falls back to the raw
     * step output when that field isn't present (older jobs, or a plan step-less TCL flow).
     */
    private String fetchPlanDiffText(Job job) {
        try {
            String contextJson = storageTypeService.getContext(job.getId());
            if (contextJson != null && !contextJson.isBlank()) {
                Map<String, Object> context = objectMapper.readValue(contextJson, new TypeReference<Map<String, Object>>() {
                });
                // Key must match PlanStructuredOutputService.CONTEXT_PLAN_RENDERED_TEXT_KEY.
                if (context.get(ContextPatchApplier.RENDERED_PLAN_TEXT_KEY) instanceof Map<?, ?> byStep) {
                    for (Object value : byStep.values()) {
                        if (value instanceof String text && !text.isBlank()) {
                            return stepOutputReader.stripAnsi(text);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("No rendered plan text in context for job {}: {}", job.getId(), e.getMessage());
        }

        return fetchStepOutputText(job);
    }

    private String matchRunSummary(String output) {
        if (output == null || output.isEmpty()) {
            return null;
        }
        Matcher matcher = RUN_SUMMARY_PATTERN.matcher(output);
        return matcher.find() ? matcher.group(1) : null;
    }

    public Optional<String> extractRunSummary(Job job) {
        return Optional.ofNullable(matchRunSummary(fetchStepOutputText(job)));
    }

    public void postApplyDisabledNotice(Workspace workspace, Integer prNumber) {
        if (prNumber == null || prNumber == 0) return;

        Job transientJob = new Job();
        transientJob.setWorkspace(workspace);
        transientJob.setPrNumber(prNumber);

        String markdown = """
                ## Terrakube Apply

                ⚠️ Apply via PR comment is not enabled for this workspace.

                Ask a workspace admin to enable **Allow Apply via PR Comment** in the webhook settings, \
                or apply this plan from the Terrakube UI.
                """;

        postComment(transientJob, markdown);
    }

    /**
     * Tells the pull request that a "terrakube apply" comment was not run because its author may not apply
     * (see {@link PrApplyAuthorizationService}). Used by the per-workspace (v1) and shared (v2) webhook paths.
     */
    public void postApplyNotAuthorizedNotice(Workspace workspace, Integer prNumber, String reason) {
        if (prNumber == null || prNumber == 0) return;

        Job transientJob = new Job();
        transientJob.setWorkspace(workspace);
        transientJob.setPrNumber(prNumber);

        String markdown = """
                ## Terrakube Apply

                ⛔ %s
                """.formatted(reason);

        postComment(transientJob, markdown);
    }

    /**
     * Tells the pull request that a command was not run because the workspace restricts apply and destroy to its
     * configured branch. Used by the per-workspace (v1) and shared (v2) webhook paths.
     */
    public void postBranchPolicyNotice(Workspace workspace, Integer prNumber, String reason) {
        if (prNumber == null || prNumber == 0) return;

        Job transientJob = new Job();
        transientJob.setWorkspace(workspace);
        transientJob.setPrNumber(prNumber);

        String markdown = """
                ## Terrakube

                ⚠️ %s
                """.formatted(reason);

        postComment(transientJob, markdown);
    }

    /**
     * Reacts to a just-received "terrakube plan"/"terrakube apply" comment with an "eyes" reaction,
     * so the user gets immediate feedback the command was seen while the job is still running.
     * Shared by both the per-workspace (v1) and shared (v2) webhook paths. Bitbucket Cloud has no
     * comment-reaction API, so it's a no-op there. Failures here must never block the plan/apply.
     */
    public void acknowledgeReceipt(Workspace workspace, String commentId, Number prNumber) {
        if (commentId == null || commentId.isEmpty()) return;

        try {
            switch (workspace.getVcs().getVcsType()) {
                case GITHUB:
                    gitHubWebhookService.addCommentReaction(workspace, commentId, "eyes");
                    break;
                case GITLAB:
                    gitLabWebhookService.addNoteReaction(workspace, prNumber, commentId, "eyes");
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            log.warn("Failed to acknowledge PR comment command for workspace {}: {}", workspace.getName(), e.getMessage());
        }
    }

    /**
     * Reacts to a "terrakube apply" comment that was refused (see {@link PrApplyAuthorizationService})
     * with the same cross a failed job gets, so the comment does not keep only the "eyes" of
     * {@link #acknowledgeReceipt}. Bitbucket Cloud has no comment-reaction API, so it's a no-op there.
     */
    public void acknowledgeRefusal(Workspace workspace, String commentId, Number prNumber) {
        if (commentId == null || commentId.isEmpty()) return;

        try {
            switch (workspace.getVcs().getVcsType()) {
                case GITHUB:
                    gitHubWebhookService.addCommentReaction(workspace, commentId, "-1");
                    break;
                case GITLAB:
                    gitLabWebhookService.addNoteReaction(workspace, prNumber, commentId, "x");
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            log.warn("Failed to mark the refused PR comment for workspace {}: {}", workspace.getName(), e.getMessage());
        }
    }

    /**
     * Reacts to the original "terrakube plan"/"terrakube apply" comment with a checkmark or cross
     * once that job finishes, so a user watching the PR can see the command was actioned without
     * opening the (possibly long) result comment. Bitbucket Cloud has no comment-reaction API, so
     * it's a no-op there. Failures here must never affect the plan/apply result itself.
     */
    public void acknowledgeCompletion(Job job) {
        String commentId = job.getCommandCommentId();
        if (commentId == null || commentId.isEmpty() || job.getPrNumber() == null || job.getPrNumber() == 0) return;

        boolean success = job.getStatus() == JobStatus.completed;
        try {
            switch (job.getWorkspace().getVcs().getVcsType()) {
                case GITHUB:
                    gitHubWebhookService.addCommentReaction(job.getWorkspace(), commentId, success ? "+1" : "-1");
                    break;
                case GITLAB:
                    gitLabWebhookService.addNoteReaction(job.getWorkspace(), job.getPrNumber(), commentId,
                            success ? "white_check_mark" : "x");
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            log.warn("Failed to acknowledge completion for job {}: {}", job.getId(), e.getMessage());
        }
    }

    private String postComment(Job job, String markdownComment) {
        String commentId = null;
        switch (job.getWorkspace().getVcs().getVcsType()) {
            case GITHUB:
                commentId = gitHubWebhookService.postPrComment(job, markdownComment);
                break;
            case GITLAB:
                commentId = gitLabWebhookService.postMergeRequestNote(job, markdownComment);
                break;
            case BITBUCKET:
                commentId = bitBucketWebhookService.postPrComment(job, markdownComment);
                break;
            default:
                break;
        }
        return commentId;
    }

    private String jobReference(Job job) {
        if (uiUrl == null || uiUrl.isEmpty()) {
            return "#" + job.getId();
        }
        Workspace workspace = job.getWorkspace();
        String jobUrl = String.format("%s/organizations/%s/workspaces/%s/runs/%s", uiUrl,
                workspace.getOrganization().getId(), workspace.getId(), job.getId());
        return "[#" + job.getId() + "](" + jobUrl + ")";
    }

    private String statusIcon(JobStatus status) {
        switch (status) {
            case completed:
                return "✅";
            case failed:
                return "❌";
            case waitingApproval:
                return "⏳";
            default:
                return "⚠️";
        }
    }

    /**
     * Renders the same per-resource change list the job details UI's StructuredPlanOutput
     * already shows, as a compact markdown table - the raw ANSI-stripped console text kept in
     * the collapsible fold below is still real Terraform output, but it's runtime log text, not
     * a reviewer-friendly summary of what's actually changing. Reads the job's structured-output
     * context blob (the same one PlanStructuredOutputService/ApplyStructuredOutputService write
     * to during the run) directly from storage rather than the executor's live context API,
     * since by the time a PR comment is posted the job has already finished.
     */
    private JsonNode readJobContextRoot(Job job) {
        if (job == null || storageTypeService == null || objectMapper == null) {
            return null;
        }
        try {
            String contextJson = storageTypeService.getContext(job.getId());
            if (contextJson == null || contextJson.isBlank()) {
                return null;
            }
            return objectMapper.readTree(contextJson);
        } catch (Exception e) {
            log.debug("No storage context for job {}: {}", job.getId(), e.getMessage());
            return null;
        }
    }

    private Optional<String> renderStructuredChangesTable(Job job, boolean apply) {
        return renderStructuredChangesTable(job, apply, readJobContextRoot(job));
    }

    private Optional<String> renderStructuredChangesTable(Job job, boolean apply, JsonNode contextRoot) {
        try {
            if (contextRoot == null || !contextRoot.isObject()) {
                return Optional.empty();
            }

            Map<String, Object> context = objectMapper.convertValue(contextRoot, new TypeReference<Map<String, Object>>() {
            });
            Object rawByStep = context.get(apply ? "applyStructuredOutput" : "planStructuredOutput");
            if (!(rawByStep instanceof Map<?, ?> byStep)) {
                return Optional.empty();
            }

            List<Map<String, Object>> changes = null;
            for (Object rawChanges : byStep.values()) {
                if (rawChanges instanceof List<?> list && !list.isEmpty()) {
                    changes = (List<Map<String, Object>>) (List<?>) list;
                    break;
                }
            }
            if (changes == null) {
                return Optional.empty();
            }

            StringBuilder table = new StringBuilder();
            table.append("| | Resource | Action |\n");
            table.append("|---|---|---|\n");
            int shown = 0;
            for (Map<String, Object> change : changes) {
                String action = String.valueOf(change.getOrDefault("action", "unknown"));
                if ("no-op".equals(action)) {
                    continue;
                }
                if (shown >= MAX_TABLE_ROWS) {
                    table.append("| | _").append(changes.size() - shown).append(" more resources - see full output below_ | |\n");
                    break;
                }

                Object addressRaw = change.get("address");
                String address = addressRaw == null ? "?" : String.valueOf(addressRaw);
                table.append("| ").append(actionIcon(action)).append(" | `").append(escapeTableCell(address)).append("` | ")
                        .append(action).append(" |\n");
                shown++;
            }

            return shown == 0 ? Optional.empty() : Optional.of(table.toString());
        } catch (Exception e) {
            log.warn("Unable to render structured changes table for job {}: {}", job.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    private String actionIcon(String action) {
        return switch (action) {
            case "create" -> "🟢";
            case "delete" -> "🔴";
            case "update" -> "🔵";
            case "replace" -> "🟠";
            case "import" -> "⬇️";
            default -> "⚪";
        };
    }

    /**
     * Escapes "|" so a value cannot split a markdown table cell. GitHub and GitLab split cells on
     * "|" even inside code spans, so for_each keys such as {@code grants["WH|ROLE"]} broke the row.
     */
    static String escapeTableCell(String value) {
        return value == null ? null : value.replace("|", "\\|");
    }

    /** How a run that waited for approval ended, for the comment that was published during the wait. */
    private String approvalOutcome(JobStatus status) {
        return switch (status) {
            case completed -> "This run was approved and finished.";
            case rejected -> "This run was rejected.";
            default -> "This run did not finish. Check the Terrakube UI for details.";
        };
    }

    private boolean declinedBeforePlanning(Job job) {
        return job.isPlanApprovalPending()
                && (job.getStatus() == JobStatus.rejected || job.getStatus() == JobStatus.cancelled);
    }

    private String declinedRequestComment(Job job, String action, String outcome) {
        return "## Terrakube " + action + " request " + job.getStatus()
                + "\n\n**Workspace:** " + job.getWorkspace().getName()
                + "\n\n**Commit:** `" + job.getCommitId() + "`\n\n" + outcome + " " + jobReference(job)
                + "\n\nTo re-plan, comment: `terrakube plan`\n";
    }

    private String formatPlanComment(Job job, String planOutput) {
        StringBuilder sb = new StringBuilder();
        if (job.isPlanApprovalPending() && job.getStatus() == JobStatus.waitingApproval) {
            return "## Terrakube plan approval required\n\n**Workspace:** " + job.getWorkspace().getName()
                    + "\n\n**Commit:** `" + job.getCommitId() + "`\n\nReview this commit before allowing it to use workspace credentials. "
                    + (job.isAutoApply() ? "**This run will also apply changes automatically.** " : "")
                    + "Approve or reject in Terrakube: " + jobReference(job) + "\n";
        }
        if (declinedBeforePlanning(job)) return declinedRequestComment(job, "plan", "No plan ran.");
        sb.append("## Terrakube Plan Output\n\n");
        sb.append("**Workspace:** ").append(job.getWorkspace().getName()).append("\n");
        sb.append("**Status:** ").append(job.getStatus()).append("\n");
        sb.append("**Job:** ").append(jobReference(job)).append("\n\n");

        String icon = statusIcon(job.getStatus());
        JsonNode contextRoot = readJobContextRoot(job);
        boolean hasPlanOutput = planOutput != null && !planOutput.isEmpty();

        if (hasPlanOutput) {
            String summary = matchRunSummary(planOutput);
            if (summary != null) {
                sb.append(icon).append(" ").append(summary).append("\n\n");
            }
            renderStructuredChangesTable(job, false, contextRoot).ifPresent(table -> sb.append(table).append("\n"));
        } else if (job.getStatus() == JobStatus.waitingApproval) {
            sb.append(icon).append(" See the plan in the Terrakube UI.\n\n");
        } else if (job.getStatus() == JobStatus.completed) {
            sb.append(icon).append(" No changes detected.\n\n");
        } else {
            sb.append(icon).append(" Plan failed. Check the Terrakube UI for details.\n\n");
        }

        renderCostEstimationSummary(job, contextRoot).ifPresent(cSummary -> sb.append(cSummary).append("\n\n"));
        renderPolicyGuardrailsSummary(job, contextRoot).ifPresent(pSummary -> sb.append(pSummary).append("\n\n"));

        if (hasPlanOutput) {
            String content = planOutput;
            if (content.length() > MAX_COMMENT_LENGTH) {
                content = content.substring(0, MAX_COMMENT_LENGTH)
                        + "\n\n... (output truncated, see full output in Terrakube UI)";
            }
            sb.append("<details><summary>Show Plan</summary>\n\n");
            sb.append("```diff\n");
            sb.append(content);
            sb.append("\n```\n\n</details>\n\n");
        }

        sb.append("---\n");
        if (job.getStatus() == JobStatus.waitingApproval) {
            sb.append("This run is waiting for approval. Approve or reject it in the Terrakube UI.\n");
        } else if (job.isPrCommentInterim() && !(job.getPlanApprovedCommit() != null
                && job.getApprovedAt() == null && job.getStatus() == JobStatus.completed)) {
            sb.append(approvalOutcome(job.getStatus())).append("\n");
        } else if (job.isPrApplyEnabled() && requiresApprovedPullRequest(job)) {
            if (canCheckApprovals(job)) {
                sb.append("This workspace requires an approved pull request. Once it is approved, apply this plan by commenting: `terrakube apply`\n");
            } else {
                // PrApplyAuthorizationService refuses every such comment: do not invite one.
                sb.append("This workspace requires an approved pull request, which Terrakube cannot check on this VCS provider yet. Apply this plan from the Terrakube UI.\n");
            }
        } else if (job.isPrApplyEnabled()) {
            sb.append("To apply this plan, comment: `terrakube apply`\n");
        } else {
            sb.append("Apply via PR comment is disabled for this workspace. Apply this plan from the Terrakube UI, ")
              .append("or ask a workspace admin to enable **Allow Apply via PR Comment**.\n");
        }
        sb.append("To re-plan, comment: `terrakube plan`\n");

        return sb.toString();
    }

    /**
     * Whether a "terrakube apply" comment on this job's workspace needs an approved pull request, as
     * PrApplyAuthorizationService decides it: the strictest apply trigger and the organization minimum.
     * Only shapes the hint in the plan comment: if the triggers cannot be read, the organization minimum
     * alone decides.
     */
    boolean requiresApprovedPullRequest(Job job) {
        Workspace workspace = job.getWorkspace();
        if (workspace == null) {
            return false;
        }
        PrApplyRequirement organization = workspace.getOrganization() != null
                ? workspace.getOrganization().getPrApplyMinRequirement()
                : null;
        PrApplyRequirement triggers = PrApplyRequirement.WRITE;
        if (workspace.getId() != null) {
            try {
                triggers = WebhookEventMatcher.strictestPrApplyRequirement(webhookEventRepository
                        .findByWebhookWorkspaceIdAndEvent(workspace.getId(), WebhookEventType.PULL_REQUEST));
            } catch (Exception e) {
                // The organization minimum still counts; only the triggers' part is missing.
                log.warn("Could not read the pull request triggers of workspace {}: {}", workspace.getName(),
                        e.getMessage());
            }
        }
        return PrApplyRequirement.strictest(triggers, organization) == PrApplyRequirement.APPROVED;
    }

    /** Approvals are read from GitHub and GitLab only (PrApplyAuthorizationService). */
    private static boolean canCheckApprovals(Job job) {
        Workspace workspace = job.getWorkspace();
        VcsType type = workspace != null && workspace.getVcs() != null ? workspace.getVcs().getVcsType() : null;
        return type == VcsType.GITHUB || type == VcsType.GITLAB;
    }

    public Optional<String> renderPolicyGuardrailsSummary(Job job) {
        return renderPolicyGuardrailsSummary(job, readJobContextRoot(job));
    }

    Optional<String> renderPolicyGuardrailsSummary(Job job, JsonNode contextRoot) {
        try {
            JsonNode policyEvalNode = (contextRoot != null && contextRoot.has("policyEvaluation"))
                    ? contextRoot.get("policyEvaluation")
                    : null;

            List<PolicyEvaluation> dbEvals = (policyEvaluationRepository != null && job != null) ?
                    policyEvaluationRepository.findByJob(job) : List.of();

            if (policyEvalNode == null && dbEvals.isEmpty()) {
                return Optional.empty();
            }

            int hardCount = 0;
            int softCount = 0;
            int warningCount = 0;
            int exemptedCount = 0;
            boolean isOverridden = false;

            if (!dbEvals.isEmpty()) {
                PolicyEvaluation pe = dbEvals.get(0);
                hardCount = pe.getHardMandatoryViolations();
                softCount = pe.getSoftMandatoryViolations();
                warningCount = pe.getWarningRules();
                isOverridden = pe.getOverride() != null;
            } else if (policyEvalNode != null) {
                if (policyEvalNode.has("hardMandatoryViolations")) {
                    hardCount = policyEvalNode.get("hardMandatoryViolations").asInt();
                }
                if (policyEvalNode.has("softMandatoryViolations")) {
                    softCount = policyEvalNode.get("softMandatoryViolations").asInt();
                }
                if (policyEvalNode.has("warningRules")) {
                    warningCount = policyEvalNode.get("warningRules").asInt();
                }
            }

            List<String> tableRows = new ArrayList<>();

            if (policyEvalNode != null && policyEvalNode.has("results")) {
                JsonNode results = policyEvalNode.get("results");
                if (results.isArray()) {
                    for (JsonNode item : results) {
                        String policySetName = text(item, "policySetName", text(item, "policySetId", "default"));
                        // The executor sends the enum name (SOFT_MANDATORY); accept the hyphenated form as well.
                        String enforcementLevel = item.hasNonNull("enforcementLevel")
                                ? item.get("enforcementLevel").asText().replace('_', '-')
                                : "hard-mandatory";

                        // Exempted violations
                        if (item.has("exemptedViolations") && item.get("exemptedViolations").isArray()) {
                            for (JsonNode ev : item.get("exemptedViolations")) {
                                exemptedCount++;
                                String address = text(ev, "address", "-");
                                StringBuilder details = new StringBuilder();
                                if (ev.hasNonNull("ruleId")) {
                                    details.append("Rule: `").append(ev.get("ruleId").asText()).append("`");
                                }
                                if (ev.hasNonNull("ticketReference")) {
                                    details.append("<br/>Ticket: **").append(ev.get("ticketReference").asText()).append("**");
                                }
                                if (ev.hasNonNull("expiresAt")) {
                                    String exp = ev.get("expiresAt").asText();
                                    if (exp.length() >= 10) exp = exp.substring(0, 10);
                                    details.append(" (Expires: ").append(exp).append(")");
                                }
                                if (ev.hasNonNull("justification")) {
                                    details.append("<br/>_").append(ev.get("justification").asText()).append("_");
                                } else if (ev.hasNonNull("message")) {
                                    details.append("<br/>").append(ev.get("message").asText());
                                }
                                tableRows.add(String.format("| `%s` | 🛡️ **EXEMPTED** | `%s` | %s |",
                                        escapeTableCell(policySetName), escapeTableCell(address),
                                        escapeTableCell(details.toString())));
                            }
                        }

                        // Violations
                        if (item.has("violations") && item.get("violations").isArray()) {
                            for (JsonNode v : item.get("violations")) {
                                String address = text(v, "address", "-");
                                String status = text(v, "status", "");
                                String sev;
                                if ("WARNING".equalsIgnoreCase(status) || "advisory".equalsIgnoreCase(enforcementLevel)) {
                                    sev = "ℹ️ Advisory";
                                } else if ("soft-mandatory".equalsIgnoreCase(enforcementLevel)) {
                                    sev = "⚠️ **FAILED** (Soft)";
                                } else {
                                    sev = "❌ **FAILED** (Hard)";
                                }

                                StringBuilder details = new StringBuilder();
                                if (v.hasNonNull("ruleId")) {
                                    details.append("Rule: `").append(v.get("ruleId").asText()).append("`");
                                }
                                if (v.hasNonNull("message")) {
                                    details.append("<br/>").append(v.get("message").asText());
                                }
                                if (v.hasNonNull("ticketReference")) {
                                    details.append("<br/>Ticket: **").append(v.get("ticketReference").asText()).append("**");
                                }
                                if (v.hasNonNull("expiresAt")) {
                                    String exp = v.get("expiresAt").asText();
                                    if (exp.length() >= 10) exp = exp.substring(0, 10);
                                    details.append(" (Expires: ").append(exp).append(")");
                                }
                                if (v.hasNonNull("justification")) {
                                    details.append("<br/>_").append(v.get("justification").asText()).append("_");
                                }

                                tableRows.add(String.format("| `%s` | %s | `%s` | %s |",
                                        escapeTableCell(policySetName), sev, escapeTableCell(address),
                                        escapeTableCell(details.toString())));
                            }
                        }
                    }
                }
            }

            String headerStatus;
            if (hardCount > 0) {
                headerStatus = "FAILED";
            } else if (softCount > 0) {
                headerStatus = isOverridden ? "PASSED (OVERRIDDEN)" : "FAILED (SOFT-MANDATORY)";
            } else if (exemptedCount > 0) {
                headerStatus = "PASSED (WITH EXEMPTION)";
            } else if (warningCount > 0) {
                headerStatus = "PASSED (WITH WARNINGS)";
            } else {
                headerStatus = "PASSED";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("### 🛡️ Terrakube Policy Guardrails: ").append(headerStatus).append("\n\n");
            sb.append("| Policy Set | Status / Severity | Resource | Details / Justification |\n");
            sb.append("| :--- | :--- | :--- | :--- |\n");

            if (tableRows.isEmpty()) {
                sb.append("| All Policy Sets | ✅ Passed | - | All rules satisfied |\n");
            } else {
                for (String row : tableRows) {
                    sb.append(row).append("\n");
                }
            }

            String fullUrl;
            if (uiUrl != null && !uiUrl.isBlank() && job.getWorkspace() != null && job.getWorkspace().getOrganization() != null) {
                fullUrl = String.format("%s/organizations/%s/workspaces/%s/runs/%s", uiUrl,
                        job.getWorkspace().getOrganization().getId(), job.getWorkspace().getId(), job.getId());
            } else {
                fullUrl = "#" + job.getId();
            }

            sb.append("\n[View Full Policy Evaluation in Terrakube](").append(fullUrl).append(")\n");
            return Optional.of(sb.toString());
        } catch (Exception e) {
            log.warn("Unable to render policy guardrails summary for job {}: {}", job.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<String> renderCostEstimationSummary(Job job) {
        return renderCostEstimationSummary(job, readJobContextRoot(job));
    }

    Optional<String> renderCostEstimationSummary(Job job, JsonNode contextRoot) {
        if (job == null || infracostContextExtractor == null) {
            return Optional.empty();
        }
        try {
            List<Step> steps = stepRepository != null ? stepRepository.findByJobId(job.getId()) : List.of();
            Optional<InfracostSummary> summaryOpt = infracostContextExtractor.extractFromRootNode(contextRoot, steps);
            if (summaryOpt.isEmpty()) {
                return Optional.empty();
            }
            InfracostSummary summary = summaryOpt.get();
            if (summary.isError()) {
                return Optional.of(formatCostErrorSection(summary));
            }
            if (!summary.isSuccess() || summary.totalMonthlyCost() == null) {
                return Optional.empty();
            }
            return Optional.of(formatCostSuccessSection(summary));
        } catch (Exception e) {
            log.warn("Unable to render cost estimation summary for job {}: {}", job.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    private static String formatCostErrorSection(InfracostSummary summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 💰 Cost Estimation (Infracost)\n\n");
        sb.append("> ℹ️ Pre-deployment cost estimation was unavailable for this plan.\n");
        if (summary.errorMessage() != null && !summary.errorMessage().isBlank()) {
            String safeError = summary.errorMessage().replace("```", "` ` `").trim();
            sb.append("\n```text\n").append(safeError).append("\n```\n");
        }
        return sb.toString();
    }

    private static String formatCostSuccessSection(InfracostSummary summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 💰 Cost Estimation (Infracost)\n\n");
        sb.append("| Est. Previous Monthly | Est. New Monthly | Est. Monthly Delta |\n");
        sb.append("| :--- | :--- | :--- |\n");
        sb.append(String.format("| **%s** | **%s** | **%s**%s |",
                summary.formatPastMonthlyCost(),
                summary.formatTotalMonthlyCost(),
                summary.formatMonthlyDelta(),
                deltaArrow(summary.diffTotalMonthlyCost())));
        sb.append("\n\n");

        appendResourceCoverage(sb, summary);

        sb.append("> ℹ️ **Disclaimer**: *All cost figures are pre-deployment estimates based on declared resources and public list pricing. Actual cloud billing may vary based on dynamic usage, traffic, and provider discounting.*\n");
        if (summary.shareUrl() != null && !summary.shareUrl().isBlank()) {
            sb.append(">\n> 📊 [View Detailed Breakdown in Infracost Dashboard](")
                    .append(summary.shareUrl())
                    .append(")\n");
        }
        return sb.toString();
    }

    private static void appendResourceCoverage(StringBuilder sb, InfracostSummary summary) {
        if (summary.totalDetectedResources() <= 0) {
            return;
        }
        sb.append(String.format("Resources priced: **%d / %d**",
                summary.totalSupportedResources(), summary.totalDetectedResources()));
        int unpriced = summary.unpricedResourceCount();
        if (unpriced > 0) {
            sb.append(String.format(" _(%d unpriced/unsupported)_", unpriced));
        }
        sb.append("\n\n");
    }

    private static String deltaArrow(BigDecimal diff) {
        if (diff == null || diff.signum() == 0) {
            return "";
        }
        return diff.signum() > 0 ? " ↗️" : " ↘️";
    }

    public void sendPolicyCommitStatus(Job job) {
        if (job == null || job.getWorkspace() == null || job.getWorkspace().getVcs() == null || job.getCommitId() == null) {
            return;
        }
        VcsType vcsType = job.getWorkspace().getVcs().getVcsType();
        if (vcsType != VcsType.GITHUB && vcsType != VcsType.GITLAB) {
            return;
        }

        Optional<PolicyEvaluation> evalOpt = (policyEvaluationRepository != null) ?
                policyEvaluationRepository.findByJob(job).stream().findFirst() : Optional.empty();

        boolean hasEvaluation = evalOpt.isPresent();
        PolicyEvaluationStatus evalStatus = evalOpt.map(PolicyEvaluation::getStatus).orElse(null);

        int hardCount = 0;
        int softCount = 0;
        boolean isOverridden = false;
        boolean hasExemptions = false;

        if (hasEvaluation) {
            PolicyEvaluation pe = evalOpt.get();
            hardCount = pe.getHardMandatoryViolations();
            softCount = pe.getSoftMandatoryViolations();
            isOverridden = pe.getOverride() != null;
            if (pe.getStatus() == PolicyEvaluationStatus.EXEMPTED) {
                hasExemptions = true;
            }
        } else {
            try {
                String contextJson = storageTypeService.getContext(job.getId());
                if (contextJson != null && !contextJson.isBlank()) {
                    JsonNode root = objectMapper.readTree(contextJson);
                    if (root.has("policyEvaluation")) {
                        hasEvaluation = true;
                        JsonNode pe = root.get("policyEvaluation");
                        if (pe.has("hardMandatoryViolations")) hardCount = pe.get("hardMandatoryViolations").asInt();
                        if (pe.has("softMandatoryViolations")) softCount = pe.get("softMandatoryViolations").asInt();
                        if (pe.has("status")) {
                            try {
                                evalStatus = PolicyEvaluationStatus.valueOf(pe.get("status").asText().toUpperCase());
                            } catch (Exception ignored) {}
                        }
                        if (pe.has("results") && pe.get("results").isArray()) {
                            for (JsonNode res : pe.get("results")) {
                                if (res.has("exemptedViolations") && res.get("exemptedViolations").isArray() && res.get("exemptedViolations").size() > 0) {
                                    hasExemptions = true;
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Error checking policy evaluation context for job {}: {}", job.getId(), e.getMessage());
            }
        }

        if (!hasEvaluation) {
            return;
        }

        String context = "terrakube/policy-check";
        boolean passed = (hardCount == 0 && (softCount == 0 || isOverridden));
        if (evalStatus == PolicyEvaluationStatus.PASSED || evalStatus == PolicyEvaluationStatus.EXEMPTED) {
            passed = true;
        } else if (evalStatus == PolicyEvaluationStatus.FAILED) {
            passed = false;
        }

        String description;
        if (passed) {
            if (evalStatus == PolicyEvaluationStatus.EXEMPTED || hasExemptions) {
                description = "Policy check passed (with active exemptions)";
            } else if (isOverridden) {
                description = "Policy check passed (soft-mandatory overridden)";
            } else {
                description = "Policy check passed (all rules satisfied)";
            }
        } else {
            description = String.format("Policy check failed (%d hard, %d soft violations)", hardCount, softCount);
        }

        try {
            if (vcsType == VcsType.GITHUB) {
                GithubCommitStatus status = passed ? GithubCommitStatus.success : GithubCommitStatus.failure;
                gitHubWebhookService.sendCommitStatus(job, context, status, description);
            } else if (vcsType == VcsType.GITLAB) {
                GitlabCommitStatus status = passed ? GitlabCommitStatus.success : GitlabCommitStatus.failed;
                gitLabWebhookService.sendCommitStatus(job, context, status, description);
            }
        } catch (Exception e) {
            log.error("Failed to send policy commit status for job {}: {}", job.getId(), e.getMessage());
        }
    }

    private String formatApplyComment(Job job, String output) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Terrakube Apply Output\n\n");
        sb.append("**Workspace:** ").append(job.getWorkspace().getName()).append("\n");
        sb.append("**Status:** ").append(job.getStatus()).append("\n");
        sb.append("**Job:** ").append(jobReference(job)).append("\n\n");

        String icon = statusIcon(job.getStatus());
        String summary = job.getStatus() == JobStatus.completed ? "Apply complete" : "Apply failed";
        sb.append(icon).append(" ").append(summary).append("\n\n");

        renderStructuredChangesTable(job, true).ifPresent(table -> sb.append(table).append("\n"));

        if (output != null && !output.isEmpty()) {
            String content = output;
            if (content.length() > MAX_COMMENT_LENGTH) {
                content = content.substring(0, MAX_COMMENT_LENGTH)
                        + "\n\n... (output truncated, see full output in Terrakube UI)";
            }
            sb.append("<details><summary>Show Apply Output</summary>\n\n");
            sb.append("```\n");
            sb.append(content);
            sb.append("\n```\n\n</details>\n");
        }

        return sb.toString();
    }

    /** Returns the field as text, or the fallback when it is missing or JSON null. */
    private static String text(JsonNode node, String field, String fallback) {
        return node.hasNonNull(field) ? node.get(field).asText() : fallback;
    }
}
