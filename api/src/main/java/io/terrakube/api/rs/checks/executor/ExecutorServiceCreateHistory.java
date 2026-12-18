package io.terrakube.api.rs.checks.executor;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.rs.workspace.history.History;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The executor daemon recording a state version. It records one for the workspace of the job its token
 * names, and under the name of that job: a state version that names no job, or another job, is one that no
 * run accounts for. It reads the earlier versions of that workspace ("user is an executor service") and
 * changes none.
 */
@SecurityCheck(ExecutorServiceCreateHistory.RULE)
public class ExecutorServiceCreateHistory extends OperationCheck<History> {

    public static final String RULE = "executor service create history";

    @Autowired
    ExecutorServiceScope executorServiceScope;

    @Override
    public boolean ok(History history, RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        if (history == null || requestScope.getUser() == null
                || !(requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)) {
            return false;
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        String jobReference = history.getJobReference();
        if (jobReference == null || jobReference.isBlank()) {
            return false;
        }
        OptionalInt jobId = ExecutorServiceScope.boundJobId(claims);
        return jobId.isPresent() && jobReference.trim().equals(String.valueOf(jobId.getAsInt()))
                && executorServiceScope.coversWorkspace(claims, history.getWorkspace());
    }
}
