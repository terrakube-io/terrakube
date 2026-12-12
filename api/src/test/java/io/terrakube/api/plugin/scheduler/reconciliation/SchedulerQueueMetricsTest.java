package io.terrakube.api.plugin.scheduler.reconciliation;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.helpers.FailUnkownMethod;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.JobRepository.QueueHead;
import io.terrakube.api.rs.job.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class SchedulerQueueMetricsTest {

    JobRepository jobRepository;
    MeterRegistry registry;
    // Deferral guard off by default so these tests exercise findNextDispatchableExecutableJobId
    // unchanged; the deferral-aware ladder is covered by its own tests below.
    DispatchRetryProperties dispatchRetryProperties;
    ReconciliationProperties reconciliationProperties;

    @BeforeEach
    void setup() {
        jobRepository = mock(JobRepository.class, new FailUnkownMethod<JobRepository>());
        registry = new SimpleMeterRegistry();
        dispatchRetryProperties = new DispatchRetryProperties();
        dispatchRetryProperties.setAdmissionDeferralEnabled(false);
        reconciliationProperties = new ReconciliationProperties();
    }

    @Test
    void exposesDepthAndHeadGauges() {
        doReturn(3).when(jobRepository).countDispatchEligibleJobs();
        doReturn(3).when(jobRepository).countDispatchEligibleNotDeferredJobs();
        doReturn(42).when(jobRepository).findNextDispatchableExecutableJobId();
        Job head = new Job();
        head.setId(42);
        head.setCreatedDate(new Date(System.currentTimeMillis() - 120_000));
        doReturn(Optional.of(head)).when(jobRepository).findById(42);

        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        assertThat(registry.get("terrakube.scheduler.executor.queue.depth").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.head.job").gauge().value()).isEqualTo(42.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.head.age.seconds").gauge().value())
                .isBetween(110.0, 130.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.dispatch.deferred").gauge().value())
                .isEqualTo(0.0);
    }

    @Test
    void emptyQueueReportsZeroDepthAndMinusOneHead() {
        doReturn(0).when(jobRepository).countDispatchEligibleJobs();
        doReturn(0).when(jobRepository).countDispatchEligibleNotDeferredJobs();
        doReturn(null).when(jobRepository).findNextDispatchableExecutableJobId();

        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        assertThat(registry.get("terrakube.scheduler.executor.queue.depth").gauge().value()).isEqualTo(0.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.head.job").gauge().value()).isEqualTo(-1.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.head.age.seconds").gauge().value()).isEqualTo(0.0);
        assertThat(registry.get("terrakube.scheduler.executor.queue.dispatch.deferred").gauge().value())
                .isEqualTo(0.0);
    }

    @Test
    void dispatchDeferredGaugeReflectsJobsExcludedPurelyByBackoff() {
        doReturn(5).when(jobRepository).countDispatchEligibleJobs();
        doReturn(2).when(jobRepository).countDispatchEligibleNotDeferredJobs();
        doReturn(2).when(jobRepository).findNextDispatchableExecutableJobId();
        doReturn(Optional.empty()).when(jobRepository).findById(2);

        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        assertThat(registry.get("terrakube.scheduler.executor.queue.dispatch.deferred").gauge().value())
                .isEqualTo(3.0);
    }

    @Test
    void usesTheDeferralAwareHeadQueriesWhenAdmissionDeferralIsEnabled() {
        dispatchRetryProperties.setEnabled(true);
        dispatchRetryProperties.setAdmissionDeferralEnabled(true);
        doReturn(1).when(jobRepository).countDispatchEligibleJobs();
        doReturn(1).when(jobRepository).countDispatchEligibleNotDeferredJobs();
        doReturn(7).when(jobRepository).findNextDispatchableExecutableNotDeferredJobId();
        Job head = new Job();
        head.setId(7);
        head.setCreatedDate(new Date(System.currentTimeMillis() - 5_000));
        doReturn(Optional.of(head)).when(jobRepository).findById(7);

        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        assertThat(registry.get("terrakube.scheduler.executor.queue.head.job").gauge().value()).isEqualTo(7.0);
    }

    @Test
    void exposesJobsHeldOutOfTheQueueByLockedWorkspaces() {
        doReturn(2).when(jobRepository).countJobsHeldByLockedWorkspace();

        new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties).registerGauges();

        assertThat(registry.get("terrakube.scheduler.executor.queue.locked.skipped").gauge().value()).isEqualTo(2.0);
    }

    @Test
    void exposesTheHeadAgeOfEachExecutorQueue() {
        Job down = job(3, 600_000);
        Job healthy = job(11, 10_000);
        doReturn(List.of(new QueueHead(3, "agent:down"), new QueueHead(11, "default"), new QueueHead(12, "default")))
                .when(jobRepository).findPerTargetQueueHeads(true, false);
        doReturn(List.of(new Object[] {3, down.getCreatedDate()}, new Object[] {11, healthy.getCreatedDate()}))
                .when(jobRepository).findCreatedDateRows(List.of(3, 11));

        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();
        metrics.refreshTargetHeadAges();

        assertThat(registry.get(SchedulerQueueMetrics.TARGET_HEAD_AGE).tag("target", "agent:down").gauge().value())
                .isBetween(590.0, 610.0);
        assertThat(registry.get(SchedulerQueueMetrics.TARGET_HEAD_AGE).tag("target", "default").gauge().value())
                .isBetween(5.0, 15.0);
    }

    @Test
    void aQueueThatEmptiesLosesItsHeadAge() {
        doReturn(List.of(new QueueHead(3, "agent:down"))).doReturn(List.of())
                .when(jobRepository).findPerTargetQueueHeads(true, false);
        doReturn(List.<Object[]>of(new Object[] {3, job(3, 60_000).getCreatedDate()}))
                .when(jobRepository).findCreatedDateRows(List.of(3));
        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        metrics.refreshTargetHeadAges();
        metrics.refreshTargetHeadAges();

        assertThat(registry.find(SchedulerQueueMetrics.TARGET_HEAD_AGE).gauges()).isEmpty();
    }

    @Test
    void noPerTargetHeadAgesWithOneGlobalQueue() {
        reconciliationProperties.setPerTargetFifoEnabled(false);
        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        metrics.refreshTargetHeadAges();

        assertThat(registry.find(SchedulerQueueMetrics.TARGET_HEAD_AGE).gauges()).isEmpty();
    }

    @Test
    void aFailingHeadQueryDoesNotBreakTheRefresh() {
        doThrow(new IllegalStateException("db down")).when(jobRepository).findPerTargetQueueHeads(true, false);
        SchedulerQueueMetrics metrics = new SchedulerQueueMetrics(jobRepository, registry, dispatchRetryProperties, reconciliationProperties);
        metrics.registerGauges();

        assertThatCode(metrics::refreshTargetHeadAges).doesNotThrowAnyException();
    }

    private static Job job(int id, long ageMillis) {
        Job job = new Job();
        job.setId(id);
        job.setCreatedDate(new Date(System.currentTimeMillis() - ageMillis));
        return job;
    }
}
