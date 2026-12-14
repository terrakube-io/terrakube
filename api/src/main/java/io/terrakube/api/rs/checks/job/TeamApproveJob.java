package io.terrakube.api.rs.checks.job;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.util.*;

@Slf4j
@SecurityCheck(TeamApproveJob.RULE)
public class TeamApproveJob extends OperationCheck<Job> {
    public static final String RULE = "team approve job";

    @Autowired
    AuthenticatedUser authenticatedUser;

    @Autowired
    GroupService groupService;

    @Value("${io.terrakube.owner}")
    private String instanceOwner;

    @Value("${io.terrakube.approval.require-permission-without-team:false}")
    private boolean requirePermissionWithoutTeam;

    static final Set<JobStatus> APPROVAL_STATUSES = Set.of(JobStatus.approved, JobStatus.rejected);

    static boolean isApprovalTransition(Optional<ChangeSpec> maybeChange) {
        return maybeChange
                .filter(change -> "status".equals(change.getFieldName()))
                .filter(change -> JobStatus.waitingApproval.equals(change.getOriginal()))
                .filter(change -> change.getModified() instanceof JobStatus modified
                        && APPROVAL_STATUSES.contains(modified))
                .isPresent();
    }

    static boolean isRbacUserTransition(Optional<ChangeSpec> maybeChange) {
        return isApprovalTransition(maybeChange) || isCancellationTransition(maybeChange);
    }

    static boolean isCancellationTransition(Optional<ChangeSpec> maybeChange) {
        return maybeChange
                .filter(change -> "status".equals(change.getFieldName()))
                .filter(change -> change.getOriginal() instanceof JobStatus original && original.holdsTheQueue())
                .filter(change -> JobStatus.cancelled.equals(change.getModified()))
                .isPresent();
    }

    @Override
    public boolean ok(Job job, RequestScope requestScope, Optional<ChangeSpec> maybeChange) {
        log.info("Evaluating for approval: {}", maybeChange);
        if (!isApprovalTransition(maybeChange)) {
            return false;
        }

        boolean openStep = job.getApprovalTeam() == null || job.getApprovalTeam().isEmpty();
        if (openStep && !requirePermissionWithoutTeam) {
            return true;
        }

        boolean isServiceAccount = authenticatedUser.isServiceAccount(requestScope.getUser());
        if (openStep) {
            // Only the instance owner passes here, the RBAC rules next to this check decide for everyone else.
            return isServiceAccount
                    ? groupService.isServiceMember(requestScope.getUser(), instanceOwner)
                    : groupService.isMember(requestScope.getUser(), instanceOwner);
        }

        if (isServiceAccount)
            return groupService.isServiceMember(requestScope.getUser(), job.getApprovalTeam());
        else
            return groupService.isMember(requestScope.getUser(), job.getApprovalTeam())
                    || groupService.isMember(requestScope.getUser(), instanceOwner);
    }
}
