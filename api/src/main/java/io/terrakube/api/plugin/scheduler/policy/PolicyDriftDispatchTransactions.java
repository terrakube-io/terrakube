package io.terrakube.api.plugin.scheduler.policy;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * A dedicated Spring @Service bean so mutating database operations invoked from
 * {@link PolicyDriftEvaluationJob} (a Quartz Job) go through this bean's Spring transactional proxy.
 *
 * Quartz's SchedulerFactoryBean instantiates Job instances directly rather than looking them
 * up from the ApplicationContext, so a Job class never gets an AOP proxy of its own.
 * Any @Transactional declared directly on a Quartz Job would silently never apply.
 */
@Slf4j
@Service
@AllArgsConstructor
public class PolicyDriftDispatchTransactions {

    private static final String POLICY_EVAL_TCL =
            "flow:\n" +
            "  - type: policyEvaluation\n" +
            "    step: 100\n" +
            "    name: OPA Policy Drift Evaluation\n";

    private final JobRepository jobRepository;
    private final JobCreationWriter jobCreationWriter;
    private final ScheduleJobService scheduleJobService;

    // Evaluations reuse a plan. Only its producer can identify the revision under review.
    public static Optional<Job> planSource(JobRepository repository, Workspace workspace) {
        Optional<Job> source = workspace.isRequireApproveToPlan()
                ? repository.findFirstByWorkspaceAndStatusAndPolicyEvaluationOnlyFalseOrderByIdDesc(
                        workspace, JobStatus.completed)
                : repository.findFirstByWorkspaceAndStatusInOrderByIdDesc(workspace, List.of(JobStatus.completed));
        return source.filter(job -> job.getTerraformPlan() != null && !job.getTerraformPlan().isBlank())
                .filter(job -> !workspace.isRequireApproveToPlan()
                        || (job.getCommitId() != null && job.getCommitId().matches("[a-fA-F0-9]{40}")));
    }

    @Transactional
    public Job dispatchDriftEvaluationJob(Workspace workspace) {
        Job source = planSource(jobRepository, workspace)
                .orElseThrow(() -> new IllegalStateException("No saved plan eligible for policy evaluation"));
        return dispatchDriftEvaluationJob(workspace, source);
    }

    @Transactional
    public Job dispatchDriftEvaluationJob(Workspace workspace, Job source) {
        return dispatchPolicyEvaluationJob(workspace, source, "serviceAccount", JobVia.DRIFT.getValue());
    }

    @Transactional
    public Job dispatchPolicyEvaluationJob(Workspace workspace, Job source, String username, String via) {
        try {
            Job job = new Job();
            String encodedTcl = Base64.getEncoder().encodeToString(POLICY_EVAL_TCL.getBytes(StandardCharsets.UTF_8));
            job.setTcl(encodedTcl);
            job.setPolicyEvaluationOnly(true);
            job.setWorkspace(workspace);
            job.setOrganization(workspace.getOrganization());
            job.setStatus(JobStatus.pending);
            job.setPlanChanges(true);
            String terraformPlan = source.getTerraformPlan();
            job.setTerraformPlan(terraformPlan);
            job.setEvaluationSourceStep(io.terrakube.api.plugin.storage.controller.ExecutorStorageController.sourceStep(terraformPlan));
            if (workspace.isRequireApproveToPlan()) job.setCommitId(source.getCommitId());
            job.setCreatedBy(username != null ? username : "serviceAccount");
            job.setUpdatedBy(username != null ? username : "serviceAccount");
            job.setVia(via != null ? via : JobVia.DRIFT.getValue());
            Date now = new Date();
            job.setCreatedDate(now);
            job.setUpdatedDate(now);

            job = jobCreationWriter.create(job);
            log.info("Dispatched policyEvaluation job {} for Workspace {} via {}", job.getId(), workspace.getName(), job.getVia());

            scheduleJobService.createJobContextAfterCommit(job);
            return job;
        } catch (Exception e) {
            log.error("Failed to dispatch policy evaluation job for Workspace {}: {}", workspace.getName(), e.getMessage());
            throw new RuntimeException("Failed to dispatch policy evaluation job: " + e.getMessage(), e);
        }
    }
}
