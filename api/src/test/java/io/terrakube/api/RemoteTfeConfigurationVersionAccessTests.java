package io.terrakube.api;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ContentRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.content.Content;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * GHSA-mg2v-xwpr-6wc2: a configuration version and its uploaded Terraform source are readable only by callers who may
 * read the workspace it belongs to, and a run can only execute a configuration uploaded to its own workspace.
 */
@TestPropertySource(properties = "spring.quartz.auto-startup=false")
class RemoteTfeConfigurationVersionAccessTests extends ServerApplicationTests {
    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String OTHER_ORG = "f5365c9e-bc11-4781-b649-45a281ccdd4a";

    @MockitoBean ScheduleJobService scheduleJobService;
    @Autowired ContentRepository contentRepository;
    @Autowired AccessRepository accessRepository;
    @Autowired ProjectAccessRepository projectAccessRepository;

    private final List<Workspace> workspaces = new ArrayList<>();
    private final List<Content> contents = new ArrayList<>();
    private final List<Team> teams = new ArrayList<>();
    private final List<Access> accesses = new ArrayList<>();
    private final List<ProjectAccess> projectAccesses = new ArrayList<>();
    private final List<Project> projects = new ArrayList<>();

    @AfterEach
    void cleanup() {
        stepRepository.findAll().stream()
                .filter(step -> step.getJob() != null && step.getJob().getWorkspace() != null
                        && workspaces.stream().anyMatch(workspace -> workspace.getId().equals(step.getJob().getWorkspace().getId())))
                .forEach(stepRepository::delete);
        jobRepository.findAll().stream()
                .filter(job -> job.getWorkspace() != null
                        && workspaces.stream().anyMatch(workspace -> workspace.getId().equals(job.getWorkspace().getId())))
                .forEach(jobRepository::delete);
        contentRepository.deleteAll(contents);
        accessRepository.deleteAll(accesses);
        projectAccessRepository.deleteAll(projectAccesses);
        for (Workspace item : workspaces) {
            Workspace current = workspaceRepository.findById(item.getId()).orElseThrow();
            current.setDeleted(true);
            current.setProject(null);
            workspaceRepository.save(current);
        }
        projectRepository.deleteAll(projects);
        teamRepository.deleteAll(teams);
        workspaces.clear();
        contents.clear();
        teams.clear();
        accesses.clear();
        projectAccesses.clear();
        projects.clear();
    }

    @Test
    void onlyCallersWhoMayReadTheWorkspaceGetAConfigurationVersionOrItsSource() {
        Workspace workspace = workspace("cv-a-" + UUID.randomUUID());
        Content content = content(workspace);

        String outsider = generatePAT("FAKE_DEVELOPERS");
        assertEquals(404, metadata(outsider, content));
        assertEquals(404, archive(outsider, content));
        assertEquals(404, metadata(outsider, UUID.randomUUID().toString()));

        String member = generatePAT("TERRAKUBE_DEVELOPERS");
        assertEquals(200, metadata(member, content));
        assertEquals(200, archive(member, content));
    }

    @Test
    void aRunnerTokenGetsOnlyTheSourceOfItsOwnWorkspace() {
        Workspace own = workspace("cv-own-" + UUID.randomUUID());
        Workspace other = workspace("cv-other-" + UUID.randomUUID());
        Content content = content(own);

        assertEquals(404, archive(runnerToken(other), content));
        assertEquals(200, archive(runnerToken(own), content));
    }

    @Test
    void aRunCannotExecuteTheConfigurationOfAnotherWorkspace() {
        Workspace victim = workspace("cv-victim-" + UUID.randomUUID());
        Workspace attacker = workspace("cv-attacker-" + UUID.randomUUID());
        Content victimSource = content(victim);
        String planner = team("CV_PLANNERS_" + UUID.randomUUID().toString().substring(0, 8), "plan");

        assertEquals(403, run(planner, attacker, victimSource));
        assertEquals(403, run(planner, attacker, UUID.randomUUID().toString()));
        assertEquals(201, run(planner, attacker, content(attacker)));
    }

    @Test
    void aWorkspaceInAProjectIsReadableOnlyByWorkspaceManagersAndThroughProjectOrWorkspaceGrants() {
        Project project = project();
        Workspace workspace = workspace("cv-project-" + UUID.randomUUID(), project);
        Content content = content(workspace);

        // Organization teams that may not manage workspaces do not see workspaces in projects.
        for (String role : new String[] { "read", "plan" }) {
            String member = team("CV_ORG_" + role.toUpperCase() + "_" + UUID.randomUUID().toString().substring(0, 8), role);
            assertEquals(404, metadata(member, content), role);
            assertEquals(404, archive(member, content), role);
        }

        String workspaceManager = team("CV_ORG_WRITE_" + UUID.randomUUID().toString().substring(0, 8), "write");
        String projectMember = projectGrant(project, "read");
        String workspaceMember = workspaceGrant(workspace, "read");
        for (String token : new String[] { workspaceManager, projectMember, workspaceMember }) {
            assertEquals(200, metadata(token, content));
            assertEquals(200, archive(token, content));
        }

        // A custom role decides by its workspace-management flag.
        assertEquals(200, metadata(customTeam(true), content));
        assertEquals(404, metadata(customTeam(false), content));

        // The same organization teams still see a workspace outside any project.
        Content outsideProject = content(workspace("cv-no-project-" + UUID.randomUUID()));
        assertEquals(200, metadata(team("CV_ORG_READ_" + UUID.randomUUID().toString().substring(0, 8), "read"), outsideProject));
    }

    @Test
    void aTeamThatMayPlanButNotViewAProjectWorkspaceCannotStartACliRun() {
        Project project = project();
        Workspace workspace = workspace("cv-plan-only-" + UUID.randomUUID(), project);
        Content content = content(workspace);
        String planner = team("CV_PLANNERS_" + UUID.randomUUID().toString().substring(0, 8), "plan");
        long jobsBefore = jobRepository.count();

        assertEquals(403, run(planner, workspace, content));
        Map<String, Object> version = Map.of("data", Map.of("type", "configuration-versions",
                "attributes", Map.of("auto-queue-runs", false, "speculative", true)));
        assertEquals(403, given().auth().oauth2(planner).contentType("application/vnd.api+json").body(version)
                .post("/remote/tfe/v2/workspaces/" + workspace.getId() + "/configuration-versions").statusCode());
        assertEquals(jobsBefore, jobRepository.count());

        // With a project grant the same team plans.
        ProjectAccess grant = new ProjectAccess();
        grant.setName(teams.get(teams.size() - 1).getName());
        grant.setRole("plan");
        grant.setProject(project);
        projectAccesses.add(projectAccessRepository.saveAndFlush(grant));
        assertEquals(201, run(planner, workspace, content));
    }

    @Test
    void aMalformedConfigurationIdIsNotFoundAndCannotStartARun() {
        Workspace workspace = workspace("cv-malformed-" + UUID.randomUUID());
        String member = generatePAT("TERRAKUBE_DEVELOPERS");
        String planner = team("CV_PLANNERS_" + UUID.randomUUID().toString().substring(0, 8), "plan");

        assertEquals(404, metadata(member, "not-a-uuid"));
        assertEquals(404, given().auth().oauth2(member)
                .get("/remote/tfe/v2/configuration-versions/not-a-uuid/terraformContent.tar.gz").statusCode());
        assertEquals(403, run(planner, workspace, "not-a-uuid"));
    }

    @Test
    void ofTheInternalTokensOnlyTheRunnerTokenOfTheWorkspaceGetsItsSource() {
        Workspace workspace = workspace("cv-internal-" + UUID.randomUUID());
        Content content = content(workspace);
        Job job = newRunningJob(ORG, workspace.getId().toString());

        String[] refused = {
                generateExecutorToken(),
                // The executor service of a job in this very workspace: it never downloads sources.
                generateExecutorToken(job.getId()),
                generateRegistryToken(),
                // An internal token of no known kind (UNKNOWN_INTERNAL).
                generateSystemToken("TerrakubeInternal (TOKEN)", new HashMap<>()),
                runnerToken(workspace, OTHER_ORG),
        };
        for (String token : refused) {
            assertEquals(404, metadata(token, content));
            assertEquals(404, archive(token, content));
        }
        assertEquals(200, metadata(runnerToken(workspace), content));
    }

    private Project project() {
        Project project = new Project();
        project.setName("cv-project-" + UUID.randomUUID());
        project.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        project = projectRepository.saveAndFlush(project);
        projects.add(project);
        return project;
    }

    private String projectGrant(Project project, String role) {
        ProjectAccess grant = new ProjectAccess();
        grant.setName("CV_PROJECT_" + UUID.randomUUID().toString().substring(0, 8));
        grant.setRole(role);
        grant.setProject(project);
        projectAccesses.add(projectAccessRepository.saveAndFlush(grant));
        return generatePAT(grant.getName());
    }

    private String workspaceGrant(Workspace workspace, String role) {
        Access grant = new Access();
        grant.setName("CV_WORKSPACE_" + UUID.randomUUID().toString().substring(0, 8));
        grant.setRole(role);
        grant.setWorkspace(workspace);
        accesses.add(accessRepository.saveAndFlush(grant));
        return generatePAT(grant.getName());
    }

    private Workspace workspace(String name, Project project) {
        Workspace workspace = workspace(name);
        workspace.setProject(project);
        return workspaceRepository.save(workspace);
    }

    private Workspace workspace(String name) {
        Workspace workspace = new Workspace();
        workspace.setName(name);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.14.0");
        workspace.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        Workspace saved = workspaceRepository.save(workspace);
        workspaces.add(saved);
        return saved;
    }

    private Content content(Workspace workspace) {
        Content content = new Content();
        content.setWorkspace(workspace);
        content = contentRepository.save(content);
        contents.add(content);
        return content;
    }

    private String customTeam(boolean manageWorkspace) {
        String name = "CV_CUSTOM_" + manageWorkspace + "_" + UUID.randomUUID().toString().substring(0, 8);
        team(name, "custom");
        Team team = teams.get(teams.size() - 1);
        team.setManageWorkspace(manageWorkspace);
        teamRepository.save(team);
        return generatePAT(name);
    }

    // An organization team with a predefined role; the role decides, every flag is still set explicitly.
    private String team(String name, String role) {
        Team team = new Team();
        team.setName(name);
        team.setRole(role);
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(false);
        team.setManageModule(false);
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        team.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        teams.add(teamRepository.save(team));
        return generatePAT(name);
    }

    // What the code of a running step in the workspace holds: a token for that job and step.
    private String runnerToken(Workspace workspace) {
        return runnerToken(workspace, ORG);
    }

    private String runnerToken(Workspace workspace, String organizationClaim) {
        Job job = newRunningJob(ORG, workspace.getId().toString());
        Step step = new Step();
        step.setJob(job);
        step.setName("terraformPlan");
        step.setStatus(JobStatus.running);
        step.setStepNumber(100);
        step = stepRepository.save(step);
        return generateSystemToken(Map.of("organizationId", organizationClaim, "workspaceId", workspace.getId().toString(),
                "jobId", String.valueOf(job.getId()), "stepId", step.getId().toString()));
    }

    private int metadata(String token, Content content) {
        return metadata(token, content.getId().toString());
    }

    private int metadata(String token, String contentId) {
        return given().auth().oauth2(token).get("/remote/tfe/v2/configuration-versions/" + contentId).statusCode();
    }

    private int archive(String token, Content content) {
        return given().auth().oauth2(token)
                .get("/remote/tfe/v2/configuration-versions/" + content.getId() + "/terraformContent.tar.gz").statusCode();
    }

    private int run(String token, Workspace workspace, Content content) {
        return run(token, workspace, content.getId().toString());
    }

    private int run(String token, Workspace workspace, String contentId) {
        Map<String, Object> body = Map.of("data", Map.of("type", "runs", "attributes", Map.of("is-destroy", false, "auto-apply", false),
                "relationships", Map.of(
                        "workspace", Map.of("data", Map.of("type", "workspaces", "id", workspace.getId().toString())),
                        "configuration-version", Map.of("data", Map.of("type", "configuration-versions", "id", contentId)))));
        return given().auth().oauth2(token).contentType("application/vnd.api+json").body(body).post("/remote/tfe/v2/runs").statusCode();
    }
}
