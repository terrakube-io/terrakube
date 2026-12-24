package io.terrakube.api;

import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.type.ClassType;
import io.restassured.response.Response;
import io.terrakube.api.plugin.elide.GuardedRsqlFilterDialect;
import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.NotificationConfigurationRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.announcement.Announcement;
import io.terrakube.api.rs.collection.Collection;
import io.terrakube.api.rs.collection.Reference;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.policy.PolicySet;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.ProjectSummary;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.trigger.WorkspaceRunTrigger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// A filter may cross a relationship only to the related row's id, into a relationship whose rows every reader of the
// source row may read, or along a path clients use for an exact match. A sort may not cross a relationship.
class RelationshipFilterGuardTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String ID = "'0b3c7f4e-58a9-4d1e-9a51-7a0c2b6d9e11'";
    private static final String OTHER_ID = "'5f2a9c1d-3e4b-4c6a-8d7e-1b2c3d4e5f60'";
    private static final String RELATIONSHIP_MESSAGE = "cannot filter or sort across this relationship";

    @Autowired
    private EntityDictionary dictionary;
    @Autowired
    private HistoryRepository historyRepository;
    @Autowired
    private NotificationConfigurationRepository notificationConfigurationRepository;

    private Team team;
    private Workspace workspace;
    private Project otherProject;
    private Workspace otherWorkspace;
    private NotificationConfiguration notification;
    private History history;
    private String viewerToken;

    // Every filter that crosses a relationship in the UI, with the type it filters.
    static Stream<Arguments> clientFilters() {
        return Stream.of(
                Arguments.of(Workspace.class, "project.id==" + ID),
                Arguments.of(Workspace.class, "project.id=isnull=true"),
                Arguments.of(Workspace.class, "project.ownerTeam=in=('team-a','team-b')"),
                Arguments.of(Workspace.class, "(lastJobStatus=='waitingApproval',job.status=='waitingApproval')"),
                Arguments.of(Workspace.class, "workspaceTag.tagId=='tag-env';workspaceTag.value=='prod'"),
                Arguments.of(Workspace.class, "workspaceTag.tagId=in=('tag-1','tag-2')"),
                Arguments.of(Workspace.class, "ssh.id==" + ID),
                Arguments.of(Workspace.class, "agent.id==" + ID),
                Arguments.of(Job.class, "workspace.project.id==" + ID),
                Arguments.of(Job.class, "status=='waitingApproval';workspace.id=in=(" + ID + "," + OTHER_ID + ")"),
                Arguments.of(Job.class, "workspace.id==" + ID + ";driftResult=isnull=false"),
                Arguments.of(ProjectSummary.class, "projectAccess.name=in=('TEAM_A','TEAM_B')"),
                Arguments.of(Module.class, "vcs.id==" + ID),
                Arguments.of(Module.class, "ssh.id==" + ID),
                Arguments.of(PolicySet.class, "vcs.id==" + ID),
                Arguments.of(WorkspaceRunTrigger.class, "sourceWorkspace.id==" + ID + ",destinationWorkspace.id==" + ID),
                Arguments.of(Announcement.class, "active==true;(scope==GLOBAL,organization.id==" + ID + ")"),
                Arguments.of(Collection.class, "reference.project.id==" + ID + ",reference.scope=='ORGANIZATION'"),
                Arguments.of(Collection.class, "reference.workspace.id==" + ID),
                Arguments.of(PolicySet.class, "attachments.project.id==" + ID + ",exemptions.project.id==" + ID),
                Arguments.of(Reference.class, "scope=='PROJECT';project.id==" + ID));
    }

    static Stream<Arguments> refusedFilters() {
        return Stream.of(
                Arguments.of(Collection.class, "reference.project.id!=" + ID),
                Arguments.of(Collection.class, "reference.workspace.name=='prod'"),
                Arguments.of(Collection.class, "reference.description=='private'"),
                Arguments.of(PolicySet.class, "attachments.project.name=='prod'"),
                Arguments.of(PolicySet.class, "exemptions.justification=='private'"),
                Arguments.of(Workspace.class, "notificationConfiguration.destinationUrl=='https://hooks.example.com/*'"),
                Arguments.of(Workspace.class, "history.output=='https://storage.example.com/*'"),
                Arguments.of(Workspace.class, "organization.workspace.name=='prod'"),
                Arguments.of(Workspace.class, "organization.workspace.id==" + ID),
                Arguments.of(Workspace.class, "organization.workspace.variable.key=='AWS_SECRET_ACCESS_KEY'"),
                Arguments.of(Workspace.class, "variable.key=='AWS_SECRET_ACCESS_KEY'"),
                Arguments.of(Workspace.class, "project.name=='prod'"),
                Arguments.of(Workspace.class, "project.id=gt=" + ID),
                Arguments.of(Workspace.class, "project.ownerTeam=='team*'"),
                Arguments.of(Workspace.class, "vcs.name=='github'"),
                Arguments.of(Workspace.class, "workspaceTag.workspace.organization.workspace.name=='prod'"),
                Arguments.of(Workspace.class, "job.workspace.name=='prod'"),
                Arguments.of(Job.class, "workspace.name=='prod'"),
                Arguments.of(ProjectSummary.class, "projectAccess.name!='TEAM_A'"),
                Arguments.of(ProjectSummary.class, "projectAccess.name=='TEAM*'"),
                Arguments.of(ProjectSummary.class, "organization.team.name=='TEAM_A'"));
    }

    @BeforeEach
    void seed() {
        valueOperations = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();

        String group = "relationship-filter-viewers-" + UUID.randomUUID();
        team = new Team();
        team.setName(group);
        team.setRole("read");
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
        team.setOrganization(organization);
        team = teamRepository.saveAndFlush(team);
        viewerToken = generatePAT(group);

        workspace = workspace("relationship-filter-", organization, null);

        notification = new NotificationConfiguration();
        notification.setName("relationship-filter-" + UUID.randomUUID());
        notification.setOrganization(organization);
        notification.setWorkspace(workspace);
        notification.setChannelType(NotificationChannelType.SLACK);
        notification.setDestinationUrl("https://hooks.example.com/services/qz7");
        notification.setActive(true);
        notification = notificationConfigurationRepository.saveAndFlush(notification);

        history = new History();
        history.setJobReference("1");
        history.setOutput("https://storage.example.com/states/qz7.json");
        history.setSerial(1);
        history.setMd5("abc123");
        history.setLineage("relationship-filter");
        history.setWorkspace(workspace);
        history = historyRepository.saveAndFlush(history);

        otherProject = new Project();
        otherProject.setName("relationship-filter-" + UUID.randomUUID());
        otherProject.setOrganization(organization);
        otherProject = projectRepository.saveAndFlush(otherProject);
        otherWorkspace = workspace("relationship-filter-other-", organization, otherProject);
    }

    @AfterEach
    void cleanUp() {
        notificationConfigurationRepository.delete(notification);
        historyRepository.delete(history);
        workspaceRepository.delete(otherWorkspace);
        projectRepository.delete(otherProject);
        workspaceRepository.delete(workspace);
        teamRepository.delete(team);
    }

    @ParameterizedTest
    @MethodSource("clientFilters")
    void acceptsTheRelationshipFiltersClientsUse(Class<?> type, String filter) {
        GuardedRsqlFilterDialect dialect = new GuardedRsqlFilterDialect(dictionary);
        assertDoesNotThrow(() -> dialect.parse(ClassType.of(type), Set.of(), filter, EntityDictionary.NO_VERSION));
    }

    @ParameterizedTest
    @MethodSource("refusedFilters")
    void refusesOtherRelationshipFilters(Class<?> type, String filter) {
        GuardedRsqlFilterDialect dialect = new GuardedRsqlFilterDialect(dictionary);
        BadRequestException refused = assertThrows(BadRequestException.class,
                () -> dialect.parse(ClassType.of(type), Set.of(), filter, EntityDictionary.NO_VERSION));
        assertTrue(refused.getMessage().startsWith("cannot filter or sort"), refused.getMessage());
    }

    @Test
    void graphQlRefusesTheSameWayForEveryValue() {
        for (String filter : new String[]{
                "notificationConfiguration.destinationUrl=='https://hooks.example.com/services/qz7*'",
                "notificationConfiguration.destinationUrl=='https://hooks.example.com/services/zz9*'",
                "history.output=='https://storage.example.com/states/qz7*'",
                "history.output=='https://storage.example.com/states/zz9*'",
                "organization.workspace.name=='" + otherWorkspace.getName() + "'",
                "organization.workspace.name=='no-such-workspace'"}) {
            workspaceCount("id=='" + workspace.getId() + "';" + filter).then()
                    .log().ifValidationFails()
                    .body("errors[0].message", containsString(RELATIONSHIP_MESSAGE))
                    .body(not(containsString("totalRecords")));
        }
    }

    @Test
    void graphQlStillCountsAcrossTheAcceptedRelationships() {
        workspaceCount("id=='" + workspace.getId() + "';project.id=isnull=true").then()
                .log().ifValidationFails()
                .body("data.organization.edges[0].node.workspace.pageInfo.totalRecords", equalTo(1));
    }

    @Test
    void jsonApiRefusesRelationshipFiltersAndSorts() {
        for (String query : new String[]{
                "filter[workspace]=history.output=='https://storage.example.com/*'",
                "filter[workspace]=organization.workspace.name=='" + otherWorkspace.getName() + "'",
                "sort=project.name"}) {
            given()
                    .headers("Authorization", "Bearer " + viewerToken)
                    .when()
                    .get("/api/v1/organization/" + ORGANIZATION_ID + "/workspace?" + query)
                    .then()
                    .log().ifValidationFails()
                    .statusCode(HttpStatus.BAD_REQUEST.value())
                    .body("errors[0].detail", containsString(RELATIONSHIP_MESSAGE));
        }
    }

    @Test
    void policyFiltersRequireEveryTargetProjectToBeVisible() {
        for (String link : List.of("attachments", "exemptions")) {
            String path = link + ".project.id";
            String filter = path + "=='" + otherProject.getId() + "'";
            policySets(viewerToken, filter).then().log().ifValidationFails()
                    .body("errors[0].message", containsString("Invalid policy project filter"));
            given().headers("Authorization", "Bearer " + viewerToken)
                    .queryParam("filter[policy_set]", filter)
                    .get("/api/v1/policy_set").then().log().ifValidationFails()
                    .statusCode(HttpStatus.BAD_REQUEST.value())
                    .body("errors[0].detail", containsString("Invalid policy project filter"));
            String manager = generatePAT("TERRAKUBE_DEVELOPERS");
            policySets(manager, filter).then().log().ifValidationFails()
                    .body("data.organization.edges[0].node.policySet.edges", org.hamcrest.Matchers.notNullValue());
            policySets(manager, path + "=in=('" + otherProject.getId() + "','" + UUID.randomUUID() + "')")
                    .then().log().ifValidationFails()
                    .body("errors[0].message", containsString("Invalid policy project filter"));
        }
    }

    @Test
    void projectOnlyMemberCanFilterOwnProjectButCannotMixInSibling() {
        String group = "scoped-" + UUID.randomUUID();
        Project own = new Project();
        own.setName(group);
        own.setOrganization(otherProject.getOrganization());
        ProjectAccess access = new ProjectAccess();
        access.setName(group);
        access.setRole("read");
        access.setProject(own);
        own.getProjectAccess().add(access);
        own = projectRepository.saveAndFlush(own);
        try {
            String token = generatePAT(group);
            policySets(token, "attachments.project.id=='" + own.getId() + "'").then().log().ifValidationFails()
                    .body("data.organization.edges[0].node.policySet.edges", org.hamcrest.Matchers.notNullValue());
            policySets(token, "attachments.project.id=in=('" + own.getId() + "','" + otherProject.getId() + "')")
                    .then().log().ifValidationFails()
                    .body("errors[0].message", containsString("Invalid policy project filter"));
        } finally {
            projectRepository.delete(own);
        }
    }

    private Response policySets(String token, String filter) {
        String query = "query ($orgId: String!, $filter: String) { organization(ids: [$orgId]) { edges { node { "
                + "policySet(filter: $filter) { edges { node { id } } } } } } }";
        return given().headers("Authorization", "Bearer " + token).contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of("orgId", ORGANIZATION_ID, "filter", filter)))
                .when().post("/graphql/api/v1");
    }

    private Response workspaceCount(String filter) {
        String query = "query ($orgId: String!, $filter: String) { organization(ids: [$orgId]) { edges { node { "
                + "workspace(first: \"1\", after: \"0\", filter: $filter) { edges { node { id } } "
                + "pageInfo { totalRecords } } } } } }";
        return given()
                .headers("Authorization", "Bearer " + viewerToken)
                .contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of("orgId", ORGANIZATION_ID, "filter", filter)))
                .when()
                .post("/graphql/api/v1");
    }

    private Workspace workspace(String prefix, Organization organization, Project project) {
        Workspace created = new Workspace();
        created.setName(prefix + UUID.randomUUID());
        created.setSource("https://github.com/terrakube-io/terrakube.git");
        created.setBranch("main");
        created.setIacType("terraform");
        created.setTerraformVersion("1.13.1");
        created.setOrganization(organization);
        created.setProject(project);
        return workspaceRepository.saveAndFlush(created);
    }
}
