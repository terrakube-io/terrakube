package io.terrakube.api.rs.hooks.job;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.rs.job.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class JobCreationLockHook implements LifeCycleHook<Job> {
    private final JobCreationWriter writer;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Job job, RequestScope scope,
            Optional<ChangeSpec> changes) {
        writer.lock(job);
    }
}
