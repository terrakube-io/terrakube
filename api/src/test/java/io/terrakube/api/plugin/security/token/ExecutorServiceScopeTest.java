package io.terrakube.api.plugin.security.token;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** GHSA-jh8m-j8wq-fx4j: the executor service token reaches the job it names and nothing else. */
@ExtendWith(MockitoExtension.class)
class ExecutorServiceScopeTest {

    private static final int JOB_ID = 42;
    private static final int OTHER_JOB_ID = 43;

    @Mock
    private JobRepository jobRepository;

    private ExecutorServiceScope scope;
    private Organization organization;
    private Workspace workspace;
    private Job job;
    private Step step;

    private Organization otherOrganization;
    private Workspace otherWorkspace;
    private Job otherJob;

    @BeforeEach
    void setUp() {
        scope = new ExecutorServiceScope(jobRepository);

        organization = organization();
        workspace = workspace(organization);
        job = job(JOB_ID, organization, workspace);
        step = new Step();
        step.setId(UUID.randomUUID());
        step.setJob(job);

        otherOrganization = organization();
        otherWorkspace = workspace(otherOrganization);
        otherJob = job(OTHER_JOB_ID, otherOrganization, otherWorkspace);

        lenient().when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(job));
        lenient().when(jobRepository.findById(OTHER_JOB_ID)).thenReturn(Optional.of(otherJob));
    }

    @Test
    void aTokenForAJobCoversThatJobItsWorkspaceAndItsOrganization() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());

        assertTrue(scope.coversJob(token, job));
        assertTrue(scope.coversJob(token, JOB_ID));
        assertTrue(scope.coversWorkspace(token, workspace));
        assertTrue(scope.coversWorkspace(token, workspace.getId().toString()));
        assertTrue(scope.coversOrganization(token, organization.getId()));
        assertTrue(scope.coversOrganization(token, organization.getId().toString()));
    }

    @Test
    void aTokenForAJobCoversNothingOfAnotherTenant() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());

        assertFalse(scope.coversJob(token, otherJob));
        assertFalse(scope.coversJob(token, OTHER_JOB_ID));
        assertFalse(scope.coversWorkspace(token, otherWorkspace));
        assertFalse(scope.coversWorkspace(token, otherWorkspace.getId().toString()));
        assertFalse(scope.coversOrganization(token, otherOrganization.getId()));
    }

    @Test
    void aTokenForAJobDoesNotCoverAnotherWorkspaceOfTheSameOrganization() {
        Workspace sibling = workspace(organization);

        assertFalse(scope.coversWorkspace(serviceToken(JOB_ID, organization.getId()), sibling));
    }

    @Test
    void theOrganizationClaimIsOptionalButHasToMatchWhenPresent() {
        assertTrue(scope.coversJob(serviceToken(JOB_ID, null), job));
        assertTrue(scope.coversWorkspace(serviceToken(JOB_ID, null), workspace));

        Map<String, Object> wrongOrganization = serviceToken(JOB_ID, otherOrganization.getId());
        assertFalse(scope.coversJob(wrongOrganization, job));
        assertFalse(scope.coversJob(wrongOrganization, JOB_ID));
        assertFalse(scope.coversWorkspace(wrongOrganization, workspace));
        assertFalse(scope.coversOrganization(wrongOrganization, organization.getId()));
        assertFalse(scope.coversOrganization(wrongOrganization, otherOrganization.getId()));
    }

    @Test
    void anExecutorServiceTokenThatNamesNoJobCoversNothing() {
        Map<String, Object> unbound = Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)");

        assertTrue(ExecutorServiceScope.boundJobId(unbound).isEmpty());
        assertFalse(scope.coversJob(unbound, job));
        assertFalse(scope.coversJob(unbound, JOB_ID));
        assertFalse(scope.coversWorkspace(unbound, workspace));
        assertFalse(scope.coversOrganization(unbound, organization.getId()));
        assertFalse(scope.coversStepUpdate(unbound, step));
    }

    @Test
    void aJobIdThatIsNotANumberOrNotAJobCoversNothing() {
        Map<String, Object> garbage = new HashMap<>(serviceToken(JOB_ID, null));
        garbage.put("jobId", "42 OR 1=1");
        assertFalse(scope.coversJob(garbage, job));
        assertFalse(scope.coversWorkspace(garbage, workspace));

        Map<String, Object> missingJob = serviceToken(4711, null);
        assertFalse(scope.coversJob(missingJob, 4711));
        assertFalse(scope.coversWorkspace(missingJob, workspace));
        assertFalse(scope.coversOrganization(missingJob, organization.getId()));
    }

    @Test
    void theJobIdClaimMayBeANumber() {
        Map<String, Object> token = new HashMap<>(serviceToken(JOB_ID, null));
        token.put("jobId", JOB_ID);

        assertEquals(JOB_ID, ExecutorServiceScope.boundJobId(token).getAsInt());
        assertTrue(scope.coversJob(token, job));
    }

    @Test
    void onlyAnExecutorServiceTokenIsBound() {
        // A runner token names a job too, but it is a different kind of token with its own checks
        Map<String, Object> runner = new HashMap<>(serviceToken(JOB_ID, organization.getId()));
        runner.put("workspaceId", workspace.getId().toString());
        assertFalse(scope.coversJob(runner, job));
        assertFalse(scope.coversWorkspace(runner, workspace));

        Map<String, Object> registry = Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (REGISTRY)",
                "jobId", String.valueOf(JOB_ID));
        assertFalse(scope.coversJob(registry, job));

        Map<String, Object> user = Map.of("iss", "https://dex.example.com", "jobId", String.valueOf(JOB_ID));
        assertFalse(scope.coversJob(user, job));
        assertFalse(scope.coversOrganization(user, organization.getId()));
    }

    @Test
    void aStepIsChangedOnlyByATokenThatNamesItAndItsJob() {
        Map<String, Object> forTheStep = new HashMap<>(serviceToken(JOB_ID, organization.getId()));
        forTheStep.put("stepId", step.getId().toString());
        assertTrue(scope.coversStepUpdate(forTheStep, step));

        // The token of the job alone, or of another step of the job, cannot complete this step
        assertFalse(scope.coversStepUpdate(serviceToken(JOB_ID, organization.getId()), step));
        Map<String, Object> forAnotherStep = new HashMap<>(serviceToken(JOB_ID, organization.getId()));
        forAnotherStep.put("stepId", UUID.randomUUID().toString());
        assertFalse(scope.coversStepUpdate(forAnotherStep, step));

        // Naming the step does not help a token of another job
        Map<String, Object> ofAnotherJob = new HashMap<>(serviceToken(OTHER_JOB_ID, otherOrganization.getId()));
        ofAnotherJob.put("stepId", step.getId().toString());
        assertFalse(scope.coversStepUpdate(ofAnotherJob, step));
    }

    @Test
    void aJobIsChangedOnlyWhileItIsExecuting() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());

        for (JobStatus status : JobStatus.values()) {
            job.setStatus(status);
            boolean executing = status == JobStatus.pending || status == JobStatus.approved
                    || status == JobStatus.queue || status == JobStatus.running;
            assertEquals(executing, scope.coversJobUpdate(token, job), "a job that is " + status);
            // Reading it does not depend on where the job is
            assertTrue(scope.coversJob(token, job));
        }
    }

    @Test
    void whatCountsIsTheStatusTheJobHadWhenTheRequestReadIt() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());

        // The request that completes a plan sets the status first: the plan it sends with it is still written
        job.setStatusWhenRead(JobStatus.running);
        job.setStatus(JobStatus.waitingApproval);
        assertTrue(scope.coversJobUpdate(token, job));

        // A job that waits for approval is not written, whatever status the request gives it first
        job.setStatusWhenRead(JobStatus.waitingApproval);
        job.setStatus(JobStatus.running);
        assertFalse(scope.coversJobUpdate(token, job));

        job.setStatusWhenRead(JobStatus.completed);
        job.setStatus(JobStatus.pending);
        assertFalse(scope.coversJobUpdate(token, job));
    }

    @Test
    void aJobIsNotChangedWithTheTokenOfAnotherJob() {
        job.setStatus(JobStatus.running);
        otherJob.setStatus(JobStatus.running);

        assertFalse(scope.coversJobUpdate(serviceToken(OTHER_JOB_ID, otherOrganization.getId()), job));
        assertFalse(scope.coversJobUpdate(serviceToken(JOB_ID, otherOrganization.getId()), job));
        assertFalse(scope.coversJobUpdate(serviceToken(JOB_ID, organization.getId()), null));

        Map<String, Object> runner = new HashMap<>(serviceToken(JOB_ID, organization.getId()));
        runner.put("workspaceId", workspace.getId().toString());
        assertFalse(scope.coversJobUpdate(runner, job));
    }

    @Test
    void aRequestForAWorkspaceHasToNameTheWorkspaceAndTheOrganizationOfTheJob() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());
        String organizationId = organization.getId().toString();
        String workspaceId = workspace.getId().toString();

        assertTrue(scope.coversWorkspaceInOrganization(token, organizationId, workspaceId));
        // One lookup of the job answers for both
        verify(jobRepository, times(1)).findById(JOB_ID);

        assertFalse(scope.coversWorkspaceInOrganization(token, otherOrganization.getId().toString(), workspaceId));
        assertFalse(scope.coversWorkspaceInOrganization(token, organizationId, otherWorkspace.getId().toString()));
        assertFalse(scope.coversWorkspaceInOrganization(token, organizationId, workspace(organization).getId().toString()));
        assertFalse(scope.coversWorkspaceInOrganization(token, null, workspaceId));
        assertFalse(scope.coversWorkspaceInOrganization(token, organizationId, null));
        assertFalse(scope.coversWorkspaceInOrganization(token, "not-a-uuid", workspaceId));
        assertFalse(scope.coversWorkspaceInOrganization(token, organizationId, "not-a-uuid"));

        Map<String, Object> unbound = Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)");
        assertFalse(scope.coversWorkspaceInOrganization(unbound, organizationId, workspaceId));
        assertFalse(scope.coversWorkspaceInOrganization(serviceToken(OTHER_JOB_ID, otherOrganization.getId()),
                organizationId, workspaceId));
    }

    @Test
    void nullsAreRefused() {
        Map<String, Object> token = serviceToken(JOB_ID, organization.getId());

        assertFalse(scope.coversJob(token, (Job) null));
        assertFalse(scope.coversWorkspace(token, (Workspace) null));
        assertFalse(scope.coversWorkspace(token, (String) null));
        assertFalse(scope.coversWorkspace(token, "not-a-uuid"));
        assertFalse(scope.coversOrganization(token, (UUID) null));
        assertFalse(scope.coversOrganization(token, "not-a-uuid"));
        assertFalse(scope.coversStepUpdate(token, null));
    }

    static Map<String, Object> serviceToken(int jobId, UUID organizationId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("iss", "TerrakubeInternal");
        claims.put("sub", "TerrakubeInternal (EXECUTOR)");
        claims.put("jobId", String.valueOf(jobId));
        if (organizationId != null) {
            claims.put("organizationId", organizationId.toString());
        }
        return claims;
    }

    private static Organization organization() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        return organization;
    }

    private static Workspace workspace(Organization organization) {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        return workspace;
    }

    private static Job job(int id, Organization organization, Workspace workspace) {
        Job job = new Job();
        job.setId(id);
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        return job;
    }
}
