package io.terrakube.api.rs.checks.user;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.address.Address;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.parameters.Variable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Map;
import java.util.Optional;

/**
 * The executor daemon, for the job its token names and nothing else: that job, its steps and addresses, its
 * workspace with its variables and state versions, and its organization. See {@link ExecutorServiceScope}.
 *
 * <p>It used to be a user check that passed for every executor service token, which made that token an
 * identity for the whole instance. It is an operation check now so that it can compare the entity with
 * the job in the token; an entity it does not know is refused.
 */
@Slf4j
@SecurityCheck(IsExecutorService.RULE)
public class IsExecutorService extends OperationCheck<Object> {

    public static final String RULE = "user is an executor service";

    @Autowired
    ExecutorServiceScope executorServiceScope;

    @Override
    public boolean ok(Object entity, RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        if (entity == null || requestScope.getUser() == null
                || !(requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)) {
            return false;
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        if (!ExecutorServiceScope.isExecutorService(claims)) {
            return false;
        }
        boolean covered = switch (entity) {
            case Job job -> executorServiceScope.coversJob(claims, job);
            case Step step -> executorServiceScope.coversJob(claims, step.getJob());
            case Address address -> executorServiceScope.coversJob(claims, address.getJob());
            // Reading: every state version of the workspace of the job. Recording one has a rule of its own
            // ("executor service create history"), and the executor changes none.
            case History history -> executorServiceScope.coversWorkspace(claims, history.getWorkspace());
            case Variable variable -> executorServiceScope.coversWorkspace(claims, variable.getWorkspace());
            case Workspace workspace -> executorServiceScope.coversWorkspace(claims, workspace);
            case Organization organization -> executorServiceScope.coversOrganization(claims, organization.getId());
            default -> false;
        };
        if (!covered) {
            log.debug("Executor service token for job {} refused on {}", claims.get("jobId"),
                    entity.getClass().getSimpleName());
        }
        return covered;
    }
}
