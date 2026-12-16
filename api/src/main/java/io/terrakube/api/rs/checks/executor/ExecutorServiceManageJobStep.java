package io.terrakube.api.rs.checks.executor;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.rs.job.step.Step;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;

/**
 * The executor daemon reporting on the step it runs. Its token has to name the step and the step's job, so
 * a token for one step cannot change another step of the same job, such as the approval that follows a plan.
 */
@SecurityCheck(ExecutorServiceManageJobStep.RULE)
public class ExecutorServiceManageJobStep extends OperationCheck<Step> {

    public static final String RULE = "executor service manage job step";

    @Autowired
    ExecutorServiceScope executorServiceScope;

    @Override
    public boolean ok(Step step, RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        if (step == null || requestScope.getUser() == null
                || !(requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)) {
            return false;
        }
        return executorServiceScope.coversStepUpdate(jwt.getTokenAttributes(), step);
    }
}
