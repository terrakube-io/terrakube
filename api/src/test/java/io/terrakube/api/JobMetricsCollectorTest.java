package io.terrakube.api;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.metrics.JobMetricsCollector;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class JobMetricsCollectorTest extends ServerApplicationTests {
    private static final String DETAILS = "terrakube.admin.action.run.updated.timestamp.seconds";
    private static final String FRESHNESS = "terrakube.admin.metrics.last.success.timestamp.seconds";

    @Autowired
    private PlatformTransactionManager transactions;

    private Job save(Workspace workspace, JobStatus status) {
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(status);
        job.setVia("Github");
        return jobRepository.saveAndFlush(job);
    }

    @Test
    void latestFailureAndEveryPendingApprovalClearOnNextSuccessfulRefresh() {
        var registry = new SimpleMeterRegistry();
        var metrics = new JobMetricsCollector(jobRepository, registry, transactions, true);
        var ws = workspaceRepository.findById(UUID.fromString("5ed411ca-7ab8-4d2f-b591-02d0d5788afc")).orElseThrow();
        var waiting = registry.get("terrakube.admin.jobs").tag("status", "waitingApproval").gauge();
        metrics.refresh();
        double initial = waiting.value();
        Job approval = save(ws, JobStatus.waitingApproval);
        Job failure = save(ws, JobStatus.failed);
        var failedRun = registry.find(DETAILS).tags("run_id", Integer.toString(failure.getId()), "reason", "failed");
        var approvalRun = registry.find(DETAILS).tags("run_id", Integer.toString(approval.getId()), "reason", "waitingApproval");
        metrics.refresh();
        assertThat(waiting.value()).isEqualTo(initial + 1);
        assertThat(approvalRun.gauge().value()).isPositive();
        assertThat(failedRun.gauge().value()).isEqualTo(failure.getUpdatedDate().getTime() / 1000);
        Job newer = save(ws, JobStatus.pending);
        approval.setStatus(JobStatus.approved);
        jobRepository.saveAndFlush(approval);
        metrics.refresh();
        assertThat(failedRun.gauge()).isNull();
        assertThat(approvalRun.gauge()).isNull();
        assertThat(waiting.value()).isEqualTo(initial);
        newer.setDeleted(true);
        jobRepository.saveAndFlush(newer);
        metrics.refresh();
        assertThat(failedRun.gauge()).isNotNull();
    }

    @Test
    void disabledDetailsSkipQueryAndFailedRefreshPreservesLastSuccess() {
        var registry = new SimpleMeterRegistry();
        var jobs = mock(JobRepository.class);
        var metrics = new JobMetricsCollector(jobs, registry, transactions, false);
        var freshness = registry.get(FRESHNESS).gauge();
        assertThat(freshness.value()).isZero();
        var summary = mock(JobRepository.StatusSummary.class);
        when(summary.getStatus()).thenReturn(JobStatus.waitingApproval);
        when(summary.getTotal()).thenReturn(4L);
        when(summary.getOldestUpdate()).thenReturn(new java.util.Date(System.currentTimeMillis() - 120000));
        when(jobs.summarizeRetainedJobs()).thenReturn(List.of(summary)).thenThrow(new IllegalStateException("test"));
        metrics.refresh();
        double lastSuccess = freshness.value();
        assertThat(lastSuccess).isPositive();
        metrics.refresh();
        assertThat(freshness.value()).isEqualTo(lastSuccess);
        assertThat(registry.get("terrakube.admin.jobs").tag("status", "waitingApproval").gauge().value()).isEqualTo(4);
        assertThat(registry.get("terrakube.admin.oldest.approval.age.seconds").gauge().value()).isGreaterThanOrEqualTo(120);
        verify(jobs, never()).findActionRuns();
    }
}
