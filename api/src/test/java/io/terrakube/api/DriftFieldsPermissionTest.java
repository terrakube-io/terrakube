package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;

/**
 * Only the drift check writes the drift fields, only full organization workspace managers may configure
 * unattended {@code driftAutoRemediate}, and invalid schedule configurations are rejected with 400 Bad Request.
 */
class DriftFieldsPermissionTest extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String WORKSPACE_ID = "5ed411ca-7ab8-4d2f-b591-02d0d5788afc";
    private static final String TEAM_ID = "58529721-425e-44d7-8b0d-1d515043c2f7";

    @Autowired
    private AccessRepository accessRepository;
    @Autowired
    private ProjectAccessRepository projectAccessRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Job job;
    private String previousRole;
    private boolean previousManageJob;
    private boolean previousManageWorkspace;
    private Access createdAccess;
    private ProjectAccess createdProjectAccess;
    private Project createdProject;
    private Team createdReadOnlyTeam;

    @BeforeEach
    void aJobAndATeamThatMayManageThem() {
        Team team = teamRepository.findById(UUID.fromString(TEAM_ID)).orElseThrow();
        previousRole = team.getRole();
        previousManageJob = team.isManageJob();
        previousManageWorkspace = team.isManageWorkspace();
        team.setManageJob(true);
        team.setManageWorkspace(true);
        team.setRole("admin");
        teamRepository.save(team);

        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        Workspace workspace = workspaceRepository.findById(UUID.fromString(WORKSPACE_ID)).orElseThrow();
        Job newJob = new Job();
        newJob.setStatus(JobStatus.completed);
        newJob.setOrganization(organization);
        newJob.setWorkspace(workspace);
        job = jobRepository.saveAndFlush(newJob);
    }

    @AfterEach
    void restoreSharedState() {
        jobRepository.deleteById(job.getId());
        if (createdAccess != null) {
            accessRepository.deleteById(createdAccess.getId());
            createdAccess = null;
        }
        if (createdProjectAccess != null) {
            projectAccessRepository.deleteById(createdProjectAccess.getId());
            createdProjectAccess = null;
        }
        if (createdProject != null) {
            projectRepository.deleteById(createdProject.getId());
            createdProject = null;
        }
        if (createdReadOnlyTeam != null) {
            teamRepository.deleteById(createdReadOnlyTeam.getId());
            createdReadOnlyTeam = null;
        }
        jdbcTemplate.update(
                "update workspace set drift_detection_enabled = false, drift_schedule_mode = 'NIGHTLY_BATCH', "
                        + "drift_cron = null, drift_timezone = 'UTC', drift_auto_remediate = false where id = ?",
                WORKSPACE_ID);
        Team team = teamRepository.findById(UUID.fromString(TEAM_ID)).orElseThrow();
        team.setRole(previousRole);
        team.setManageJob(previousManageJob);
        team.setManageWorkspace(previousManageWorkspace);
        teamRepository.save(team);
    }

    private int patchJob(String token, String attributes) {
        return given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"job\",\"id\":\"" + job.getId() + "\",\"attributes\":" + attributes + "}}")
                .when()
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/job/" + job.getId())
                .then()
                .extract().statusCode();
    }

    private int patchWorkspace(String token, String attributes) {
        return given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + WORKSPACE_ID + "\",\"attributes\":" + attributes + "}}")
                .when()
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + WORKSPACE_ID)
                .then()
                .extract().statusCode();
    }

    private int postWorkspace(String token, String attributes, String projectId) {
        String projectRelationship = projectId == null
                ? ""
                : ",\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\"" + projectId + "\"}}}";
        return given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"attributes\":" + attributes + projectRelationship + "}}")
                .when()
                .post("/api/v1/organization/" + ORGANIZATION_ID + "/workspace")
                .then()
                .extract().statusCode();
    }

    private Workspace workspace() {
        return workspaceRepository.findById(UUID.fromString(WORKSPACE_ID)).orElseThrow();
    }

    @Test
    void aTeamMemberCannotWriteTheDriftFieldsOfAWorkspace() {
        for (String attributes : new String[] {"{\"driftStatus\":\"clean\"}", "{\"driftJobId\":999999}",
                "{\"driftFirstSeen\":\"2020-01-01T00:00:00Z\"}", "{\"driftLastChecked\":\"2020-01-01T00:00:00Z\"}",
                "{\"driftConsecutiveFailures\":0}", "{\"driftAutoPaused\":false}",
                "{\"driftAdd\":1}", "{\"driftChange\":2}", "{\"driftDestroy\":3}"}) {
            assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), attributes)).as(attributes)
                    .isEqualTo(HttpStatus.FORBIDDEN.value());
        }

        assertThat(workspace().getDriftStatus()).isNull();
        assertThat(workspace().getDriftJobId()).isNull();
        assertThat(workspace().getDriftFirstSeen()).isNull();
        assertThat(workspace().getDriftLastChecked()).isNull();
        assertThat(workspace().getDriftConsecutiveFailures()).isZero();
        assertThat(workspace().isDriftAutoPaused()).isFalse();
        assertThat(workspace().getDriftAdd()).isNull();
        assertThat(workspace().getDriftChange()).isNull();
        assertThat(workspace().getDriftDestroy()).isNull();
    }

    @Test
    void aWorkspaceManagerCanConfigureOptInDriftSettings() {
        String enablePayload = "{\"driftDetectionEnabled\":true,\"driftScheduleMode\":\"CUSTOM\","
                + "\"driftCron\":\"0 0 3 * * ?\",\"driftTimezone\":\"America/New_York\",\"driftAutoRemediate\":true}";
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), enablePayload))
                .isEqualTo(HttpStatus.NO_CONTENT.value());

        Workspace updated = workspace();
        assertThat(updated.isDriftDetectionEnabled()).isTrue();
        assertThat(updated.getDriftScheduleMode()).isEqualTo(DriftScheduleMode.CUSTOM);
        assertThat(updated.getDriftCron()).isEqualTo("0 0 3 * * ?");
        assertThat(updated.getDriftTimezone()).isEqualTo("America/New_York");
        assertThat(updated.isDriftAutoRemediate()).isTrue();
    }

    @Test
    void limitedWorkspaceManagerAndReadOnlyTeamCannotSetDriftAutoRemediate() {
        Team devTeam = teamRepository.findById(UUID.fromString(TEAM_ID)).orElseThrow();
        devTeam.setRole("read");
        devTeam.setManageWorkspace(false);
        devTeam.setManageJob(false);
        teamRepository.save(devTeam);

        // Workspace-scoped limited manager (Access.manageWorkspace = true)
        Access access = new Access();
        access.setName("TERRAKUBE_DEVELOPERS");
        access.setRole("write");
        access.setManageWorkspace(true);
        access.setManageJob(true);
        access.setPlanJob(true);
        access.setApproveJob(true);
        access.setDestroyJob(false);
        access.setManageState(false);
        access.setWorkspace(workspace());
        createdAccess = accessRepository.saveAndFlush(access);

        // Regular drift settings stay allowed for limited workspace managers
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftDetectionEnabled\":true}"))
                .isEqualTo(HttpStatus.NO_CONTENT.value());
        // Unattended auto-remediation is forbidden for workspace-limited managers
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftAutoRemediate\":true}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(workspace().isDriftAutoRemediate()).isFalse();

        // Project-scoped limited manager (ProjectAccess) also cannot create a workspace with driftAutoRemediate
        Organization org = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        Project project = new Project();
        project.setName("limited-drift-" + UUID.randomUUID());
        project.setOrganization(org);
        createdProject = projectRepository.saveAndFlush(project);

        ProjectAccess projectAccess = new ProjectAccess();
        projectAccess.setName("TERRAKUBE_DEVELOPERS");
        projectAccess.setRole("admin");
        projectAccess.setManageWorkspace(true);
        projectAccess.setManageJob(true);
        projectAccess.setManageState(true);
        projectAccess.setPlanJob(true);
        projectAccess.setApproveJob(true);
        projectAccess.setDestroyJob(true);
        projectAccess.setProject(createdProject);
        createdProjectAccess = projectAccessRepository.saveAndFlush(projectAccess);

        String createAttrs = "{\"name\":\"proj-limited-" + UUID.randomUUID()
                + "\",\"source\":\"https://github.com/acme/repo.git\",\"branch\":\"main\",\"executionMode\":\"remote\","
                + "\"terraformVersion\":\"1.9.0\",\"driftAutoRemediate\":true}";
        assertThat(postWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), createAttrs, createdProject.getId().toString()))
                .isEqualTo(HttpStatus.FORBIDDEN.value());

        // Read-only team cannot set driftAutoRemediate either
        Team readOnly = new Team();
        readOnly.setName("DRIFT_READ_ONLY_TEST");
        readOnly.setOrganization(org);
        readOnly.setRole("read");
        readOnly.setManageState(false);
        readOnly.setManageCollection(false);
        readOnly.setManageJob(false);
        readOnly.setManageWorkspace(false);
        readOnly.setManageModule(false);
        readOnly.setManageProvider(false);
        readOnly.setManageVcs(false);
        readOnly.setManageTemplate(false);
        readOnly.setManagePolicies(false);
        readOnly.setPlanJob(false);
        readOnly.setApproveJob(false);
        readOnly.setDestroyJob(false);
        createdReadOnlyTeam = teamRepository.saveAndFlush(readOnly);

        assertThat(patchWorkspace(generatePAT("DRIFT_READ_ONLY_TEST"), "{\"driftAutoRemediate\":true}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void changedOnlyAutoRemediatePatchValidatesTheExistingApprovalRequirement() {
        Workspace original = workspace();
        jdbcTemplate.update("update workspace set drift_detection_enabled=true, require_approve_to_apply=true, default_template=null where id=?", WORKSPACE_ID);
        try {
            assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftAutoRemediate\":true}"))
                    .isEqualTo(HttpStatus.BAD_REQUEST.value());
            assertThat(workspace().isDriftAutoRemediate()).isFalse();
        } finally {
            jdbcTemplate.update("update workspace set require_approve_to_apply=?, default_template=? where id=?",
                    original.isRequireApproveToApply(), original.getDefaultTemplate(), WORKSPACE_ID);
        }
    }

    @Test
    void invalidDriftTimezoneOrCronReturnsBadRequest() {
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftTimezone\":null}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftTimezone\":\"\"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftTimezone\":\"   \"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftTimezone\":\"Not/A_Timezone\"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"),
                "{\"driftDetectionEnabled\":true,\"driftScheduleMode\":\"CUSTOM\",\"driftCron\":\"not-a-cron\"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());

        String tooLongCron = "0 0 3 * * ? " + "x".repeat(130);
        assertThat(patchWorkspace(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftCron\":\"" + tooLongCron + "\"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void theExecutorCannotWriteThemEither() {
        assertThat(patchWorkspace(generateExecutorToken(job.getId()), "{\"driftStatus\":\"drifted\",\"driftJobId\":1}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());

        assertThat(workspace().getDriftStatus()).isNull();
    }

    @Test
    void aTeamMemberAndTheExecutorCannotWriteWhatARunFoundOut() {
        assertThat(patchJob(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"driftResult\":\"clean\"}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(patchJob(generatePAT("TERRAKUBE_DEVELOPERS"), "{\"via\":\"WorkspaceDrift\"}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(patchJob(generateExecutorToken(job.getId()), "{\"driftResult\":\"drift\"}"))
                .isEqualTo(HttpStatus.FORBIDDEN.value());

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getDriftResult()).isNull();
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getVia()).isEqualTo("UI");
    }
}
