package io.terrakube.api.rs.checks.executor;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.rs.job.Job;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;

/**
 * The executor daemon writing the job it runs. Its token has to name the job, and the job has to be
 * executing: once it waits for approval or is finished, the executor has nothing left to write on it. It
 * still reads the job then ("user is an executor service"), and it still reports on its step.
 */
@SecurityCheck(ExecutorServiceManageJob.RULE)
public class ExecutorServiceManageJob extends OperationCheck<Job> {

    public static final String RULE = "executor service manage job";

    @Autowired
    ExecutorServiceScope executorServiceScope;

    @Override
    public boolean ok(Job job, RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        if (job == null || requestScope.getUser() == null
                || !(requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)) {
            return false;
        }
        return executorServiceScope.coversJobUpdate(jwt.getTokenAttributes(), job);
    }
}
