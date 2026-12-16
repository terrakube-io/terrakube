package io.terrakube.api.rs.checks.user;

import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.checks.executor.ExecutorServiceCreateHistory;
import io.terrakube.api.rs.checks.executor.ExecutorServiceManageJob;
import io.terrakube.api.rs.checks.executor.ExecutorServiceManageJobStep;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.address.Address;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.parameters.Variable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * GHSA-jh8m-j8wq-fx4j: "user is an executor service" used to pass for every executor service token on every
 * entity. It passes now only for the entities of the job the token names.
 */
@ExtendWith(MockitoExtension.class)
class IsExecutorServiceTest {

    private static final int JOB_ID = 42;
    private static final int OTHER_JOB_ID = 43;

    @Mock
    private RequestScope requestScope;
    @Mock
    private JobRepository jobRepository;

    private IsExecutorService check;
    private ExecutorServiceManageJobStep stepCheck;
    private ExecutorServiceManageJob jobCheck;
    private ExecutorServiceCreateHistory historyCheck;

    private Tenant mine;
    private Tenant theirs;

    @BeforeEach
    void setUp() {
        ExecutorServiceScope scope = new ExecutorServiceScope(jobRepository);
        check = new IsExecutorService();
        check.executorServiceScope = scope;
        stepCheck = new ExecutorServiceManageJobStep();
        ReflectionTestUtils.setField(stepCheck, "executorServiceScope", scope);
        jobCheck = new ExecutorServiceManageJob();
        ReflectionTestUtils.setField(jobCheck, "executorServiceScope", scope);
        historyCheck = new ExecutorServiceCreateHistory();
        ReflectionTestUtils.setField(historyCheck, "executorServiceScope", scope);

        mine = new Tenant(JOB_ID);
        theirs = new Tenant(OTHER_JOB_ID);
        lenient().when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(mine.job));
        lenient().when(jobRepository.findById(OTHER_JOB_ID)).thenReturn(Optional.of(theirs.job));
    }

    @Test
    void theTokenOfAJobReachesTheEntitiesOfThatJob() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        assertTrue(check.ok(mine.job, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.step, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.address, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.history, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.variable, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.workspace, requestScope, Optional.empty()));
        assertTrue(check.ok(mine.organization, requestScope, Optional.empty()));
    }

    @Test
    void theTokenOfAJobReachesNothingOfAnotherTenant() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        assertFalse(check.ok(theirs.job, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.step, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.address, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.history, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.variable, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.workspace, requestScope, Optional.empty()));
        assertFalse(check.ok(theirs.organization, requestScope, Optional.empty()));
    }

    @Test
    void anExecutorServiceTokenWithoutAJobReachesNothing() {
        as(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)"));

        assertFalse(check.ok(mine.job, requestScope, Optional.empty()));
        assertFalse(check.ok(mine.step, requestScope, Optional.empty()));
        assertFalse(check.ok(mine.history, requestScope, Optional.empty()));
        assertFalse(check.ok(mine.variable, requestScope, Optional.empty()));
        assertFalse(check.ok(mine.workspace, requestScope, Optional.empty()));
        assertFalse(check.ok(mine.organization, requestScope, Optional.empty()));
    }

    @Test
    void otherTokensAreNotTheExecutorService() {
        Map<String, Object> runner = new HashMap<>(serviceToken(JOB_ID, mine.organization.getId(), null));
        runner.put("workspaceId", mine.workspace.getId().toString());
        as(runner);
        assertFalse(check.ok(mine.job, requestScope, Optional.empty()));

        as(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (REGISTRY)", "jobId", String.valueOf(JOB_ID)));
        assertFalse(check.ok(mine.job, requestScope, Optional.empty()));

        as(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (TOKEN)", "jobId", String.valueOf(JOB_ID)));
        assertFalse(check.ok(mine.job, requestScope, Optional.empty()));

        as(Map.of("iss", "https://dex.example.com", "jobId", String.valueOf(JOB_ID)));
        assertFalse(check.ok(mine.job, requestScope, Optional.empty()));
    }

    @Test
    void anEntityTheCheckDoesNotKnowIsRefused() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        assertFalse(check.ok(new Team(), requestScope, Optional.empty()));
        assertFalse(check.ok(null, requestScope, Optional.empty()));
    }

    // The executor reads the state versions of the workspace of its job, whichever run recorded them
    @Test
    void theStateVersionsOfTheWorkspaceOfTheJobAreRead() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        for (String jobReference : new String[] {String.valueOf(JOB_ID), String.valueOf(OTHER_JOB_ID), "", null}) {
            mine.history.setJobReference(jobReference);
            assertTrue(check.ok(mine.history, requestScope, Optional.empty()));
        }
        theirs.history.setJobReference(String.valueOf(JOB_ID));
        assertFalse(check.ok(theirs.history, requestScope, Optional.empty()));
    }

    // It records one only under the name of its own job: a state version without a job, or of another job, is
    // one that no run accounts for.
    @Test
    void aStateVersionIsRecordedOnlyUnderTheJobOfTheToken() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        mine.history.setJobReference(String.valueOf(JOB_ID));
        assertTrue(historyCheck.ok(mine.history, requestScope, Optional.empty()));

        for (String jobReference : new String[] {String.valueOf(OTHER_JOB_ID), "", "   ", null, "42 OR 1=1"}) {
            mine.history.setJobReference(jobReference);
            assertFalse(historyCheck.ok(mine.history, requestScope, Optional.empty()), "jobReference " + jobReference);
        }
    }

    @Test
    void aStateVersionIsNotRecordedInAnotherWorkspaceOrWithAnotherToken() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        History elsewhere = new History();
        elsewhere.setId(UUID.randomUUID());
        elsewhere.setWorkspace(theirs.workspace);
        elsewhere.setJobReference(String.valueOf(JOB_ID));
        assertFalse(historyCheck.ok(elsewhere, requestScope, Optional.empty()));
        elsewhere.setWorkspace(null);
        assertFalse(historyCheck.ok(elsewhere, requestScope, Optional.empty()));
        assertFalse(historyCheck.ok(null, requestScope, Optional.empty()));

        mine.history.setJobReference(String.valueOf(JOB_ID));
        Map<String, Object> runner = new HashMap<>(serviceToken(JOB_ID, mine.organization.getId(), null));
        runner.put("workspaceId", mine.workspace.getId().toString());
        as(runner);
        assertFalse(historyCheck.ok(mine.history, requestScope, Optional.empty()));

        as(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)"));
        assertFalse(historyCheck.ok(mine.history, requestScope, Optional.empty()));
    }

    // The fields a person reviews before approving (the plan, the commit, the approvers) stay as they are
    // once the job waits or is finished: the executor writes a job only while it is executing.
    @Test
    void aJobIsWrittenOnlyWhileItIsExecuting() {
        as(serviceToken(JOB_ID, mine.organization.getId(), null));

        for (JobStatus status : JobStatus.values()) {
            mine.job.setStatus(status);
            boolean executing = status == JobStatus.pending || status == JobStatus.approved
                    || status == JobStatus.queue || status == JobStatus.running;
            assertTrue(executing == jobCheck.ok(mine.job, requestScope, Optional.empty()), "a job that is " + status);
            // It is still read
            assertTrue(check.ok(mine.job, requestScope, Optional.empty()));
        }
    }

    @Test
    void aJobIsNotWrittenWithAnotherToken() {
        mine.job.setStatus(JobStatus.running);

        as(serviceToken(OTHER_JOB_ID, theirs.organization.getId(), null));
        assertFalse(jobCheck.ok(mine.job, requestScope, Optional.empty()));

        Map<String, Object> runner = new HashMap<>(serviceToken(JOB_ID, mine.organization.getId(), null));
        runner.put("workspaceId", mine.workspace.getId().toString());
        as(runner);
        assertFalse(jobCheck.ok(mine.job, requestScope, Optional.empty()));

        as(Map.of("iss", "https://dex.example.com", "jobId", String.valueOf(JOB_ID)));
        assertFalse(jobCheck.ok(mine.job, requestScope, Optional.empty()));

        assertFalse(jobCheck.ok(null, requestScope, Optional.empty()));
    }

    @Test
    void aStepIsChangedOnlyWithTheTokenThatNamesIt() {
        as(serviceToken(JOB_ID, mine.organization.getId(), mine.step.getId()));
        assertTrue(stepCheck.ok(mine.step, requestScope, Optional.empty()));

        // Another step of the same job, such as the approval after a plan
        Step approval = new Step();
        approval.setId(UUID.randomUUID());
        approval.setJob(mine.job);
        assertFalse(stepCheck.ok(approval, requestScope, Optional.empty()));

        as(serviceToken(JOB_ID, mine.organization.getId(), null));
        assertFalse(stepCheck.ok(mine.step, requestScope, Optional.empty()));

        as(serviceToken(OTHER_JOB_ID, theirs.organization.getId(), mine.step.getId()));
        assertFalse(stepCheck.ok(mine.step, requestScope, Optional.empty()));
    }

    private void as(Map<String, Object> claims) {
        Jwt.Builder builder = Jwt.withTokenValue("token").header("alg", "none");
        claims.forEach(builder::claim);
        when(requestScope.getUser()).thenReturn(new User(new JwtAuthenticationToken(builder.build())));
    }

    private static Map<String, Object> serviceToken(int jobId, UUID organizationId, UUID stepId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("iss", "TerrakubeInternal");
        claims.put("sub", "TerrakubeInternal (EXECUTOR)");
        claims.put("jobId", String.valueOf(jobId));
        claims.put("organizationId", organizationId.toString());
        if (stepId != null) {
            claims.put("stepId", stepId.toString());
        }
        return claims;
    }

    private static final class Tenant {
        final Organization organization = new Organization();
        final Workspace workspace = new Workspace();
        final Job job = new Job();
        final Step step = new Step();
        final Address address = new Address();
        final History history = new History();
        final Variable variable = new Variable();

        Tenant(int jobId) {
            organization.setId(UUID.randomUUID());
            workspace.setId(UUID.randomUUID());
            workspace.setOrganization(organization);
            job.setId(jobId);
            job.setOrganization(organization);
            job.setWorkspace(workspace);
            step.setId(UUID.randomUUID());
            step.setJob(job);
            address.setId(UUID.randomUUID());
            address.setJob(job);
            history.setId(UUID.randomUUID());
            history.setWorkspace(workspace);
            history.setJobReference(String.valueOf(jobId));
            variable.setId(UUID.randomUUID());
            variable.setWorkspace(workspace);
        }
    }
}
