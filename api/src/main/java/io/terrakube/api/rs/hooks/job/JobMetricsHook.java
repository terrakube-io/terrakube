package io.terrakube.api.rs.hooks.job;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class JobMetricsHook implements LifeCycleHook<Job> {
    private final JobOutcomeMetrics metrics;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Job job, RequestScope scope,
                        Optional<ChangeSpec> changes) {
        if (operation == Operation.UPDATE && phase == TransactionPhase.POSTCOMMIT) {
            JobStatus before = changes.filter(change -> "status".equals(change.getFieldName()))
                    .map(ChangeSpec::getOriginal).filter(JobStatus.class::isInstance)
                    .map(JobStatus.class::cast).orElse(job.getStatusWhenRead());
            metrics.committed(job.getVia(), before, job.getStatus());
        }
    }
}
