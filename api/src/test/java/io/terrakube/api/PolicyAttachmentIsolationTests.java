package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import io.restassured.response.Response;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;

class PolicyAttachmentIsolationTests extends ServerApplicationTests {
    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private final String group = "policy-" + UUID.randomUUID();
    private final String policy = UUID.randomUUID().toString();
    private final String path = "/api/v1/organization/" + ORG + "/policySet/" + policy + "/attachments";
    private final String localTag = UUID.randomUUID().toString();
    private final String foreignTag = UUID.randomUUID().toString();

    @Autowired
    private JdbcTemplate db;
    @Autowired
    private AccessRepository accessRepository;
    @Autowired
    private ProjectAccessRepository projectAccessRepository;
    private String other;
    private String localWorkspace;
    private String foreignWorkspace;

    @BeforeEach
    void seed() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        other = db.queryForObject("select min(id) from organization where id <> ? and disabled = false",
                String.class, ORG);
        assertThat(other).isNotNull();
        // Other suites can leave soft-deleted workspaces in the shared test database.
        localWorkspace = workspace(ORG, null).getId().toString();
        foreignWorkspace = workspace(other, null).getId().toString();
        grant(ORG, true);
        grant(other, false);
        db.update("insert into policy_set (id, name, organization_id, enforcement_level, global) "
                + "values (?, ?, ?, 'HARD_MANDATORY', false)", policy, policy, ORG);
        db.update("insert into tag (id, name, organization_id) values (?, ?, ?)", localTag, localTag, ORG);
        db.update("insert into tag (id, name, organization_id) values (?, ?, ?)", foreignTag, foreignTag, other);
    }

    private void grant(String org, boolean manage) {
        Team team = new Team();
        team.setOrganization(organizationRepository.findById(UUID.fromString(org)).orElseThrow());
        team.setName(group);
        team.setRole("custom");
        team.setManagePolicies(manage);
        team.setManageWorkspace(manage);
        team.setManageCollection(false);
        team.setManageState(false);
        team.setManageJob(false);
        team.setManageModule(false);
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        teamRepository.save(team);
    }

    @AfterEach
    void cleanup() {
        db.update("delete from policy_attachment where policy_set_id = ?", policy);
        db.update("delete from policy_set where id = ?", policy);
        db.update("delete from tag where id in (?, ?)", localTag, foreignTag);
        db.update("delete from team where name = ?", group);
        workspaceRepository.deleteById(UUID.fromString(localWorkspace));
        workspaceRepository.deleteById(UUID.fromString(foreignWorkspace));
    }

    private Response write(String type, String target, String id) {
        return writeAs(group, id, Map.of(type, link(type, target)));
    }

    private static Map<String, ?> link(String type, String target) {
        return Map.of("data", Map.of("type", type, "id", target));
    }

    private Response writeAs(String actor, String id, Map<String, ?> targets) {
        Map<String, Object> relationships = new HashMap<>(targets);
        relationships.putIfAbsent("policySet", link("policy_set", policy));
        Map<String, Object> data = new HashMap<>();
        data.put("type", "policy_attachment");
        data.put("relationships", relationships);
        if (id != null) {
            data.put("id", id);
        }
        var request = given().headers("Authorization", "Bearer " + generatePAT(actor),
                "Content-Type", "application/vnd.api+json").body(Map.of("data", data));
        return id == null ? request.post(path) : request.patch(path + "/" + id);
    }

    private void checkIsolation(String type, String local, String foreign) {
        write(type, foreign, null).then().statusCode(403);
        assertThat(db.queryForObject("select count(*) from policy_attachment where policy_set_id = ?",
                Integer.class, policy)).isZero();
        String id = write(type, local, null).then().statusCode(201).extract().path("data.id");
        write(type, foreign, id).then().statusCode(403);
        assertThat(db.queryForObject("select " + type + "_id from policy_attachment where id = ?",
                String.class, id)).isEqualTo(local);
    }

    @Test
    void tagMustBelongToPolicyOrganization() {
        checkIsolation("tag", localTag, foreignTag);
    }

    @Test
    void workspaceMustBelongToPolicyOrganization() {
        checkIsolation("workspace", localWorkspace, foreignWorkspace);
    }

    private Project project(String org) {
        Project project = new Project();
        project.setName("policy-" + UUID.randomUUID());
        project.setOrganization(organizationRepository.findById(UUID.fromString(org)).orElseThrow());
        return projectRepository.save(project);
    }

    private Workspace workspace(String org, Project project) {
        Workspace workspace = new Workspace();
        workspace.setName("policy-" + UUID.randomUUID());
        workspace.setOrganization(organizationRepository.findById(UUID.fromString(org)).orElseThrow());
        workspace.setProject(project);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        return workspaceRepository.save(workspace);
    }

    @Test
    void projectMustBelongToPolicyOrganization() {
        // Grant visibility on both projects so the read filter cannot mask the ownership check.
        db.update("update team set manage_workspace = true where name = ?", group);
        Project local = project(ORG);
        Project foreign = project(other);
        try {
            checkIsolation("project", local.getId().toString(), foreign.getId().toString());
        } finally {
            db.update("delete from policy_attachment where policy_set_id = ?", policy);
            projectRepository.delete(local);
            projectRepository.delete(foreign);
        }
    }

    @Test
    void workspaceManagementAloneCannotAttachPolicies() {
        db.update("update team set manage_policies = false where name = ?", group);
        write("workspace", localWorkspace, null).then().statusCode(403);
    }

    @Test
    void managingPoliciesAloneCannotChangeTagScope() {
        db.update("update team set manage_workspace = false where name = ?", group);
        write("tag", localTag, null).then().statusCode(403);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scopedGrantCanAttachOnlyToItsOwnWorkspace(boolean throughProject) {
        Project project = project(ORG);
        Workspace sandbox = workspace(ORG, project);
        String owned = sandbox.getId().toString();
        Access direct = new Access();
        ProjectAccess inherited = new ProjectAccess();
        try {
            String original = write("workspace", localWorkspace, null).then().statusCode(201).extract().path("data.id");
            String tagged = write("tag", localTag, null).then().statusCode(201).extract().path("data.id");
            db.update("update team set manage_workspace = false where name = ?", group);
            // Read visibility keeps project lookup from masking a denied attachment with a 404.
            inherited.setName(group);
            inherited.setRole(throughProject ? "admin" : "read");
            inherited.setProject(project);
            inherited = projectAccessRepository.save(inherited);
            if (!throughProject) {
                direct.setName(group);
                direct.setRole("admin");
                direct.setWorkspace(sandbox);
                direct = accessRepository.save(direct);
            }
            String ownId = write("workspace", owned, null).then().statusCode(201).extract().path("data.id");
            given().auth().oauth2(generatePAT(group)).delete(path + "/" + ownId).then().statusCode(204);
            given().auth().oauth2(generatePAT(group)).delete(path + "/" + original).then().statusCode(403);
            write("workspace", localWorkspace, null).then().statusCode(403);
            write("tag", localTag, null).then().statusCode(403);
            write("project", project.getId().toString(), null).then().statusCode(403);
            write("workspace", owned, original).then().statusCode(403);
            writeAs(group, tagged, Map.of("tag", Collections.singletonMap("data", null),
                    "workspace", link("workspace", owned))).then().statusCode(403);
            assertThat(db.queryForObject("select workspace_id from policy_attachment where id = ?",
                    String.class, original)).isEqualTo(localWorkspace);
            assertThat(db.queryForObject("select tag_id from policy_attachment where id = ?",
                    String.class, tagged)).isEqualTo(localTag);
        } finally {
            db.update("delete from policy_attachment where policy_set_id = ?", policy);
            if (direct.getId() != null) {
                accessRepository.delete(direct);
            }
            if (inherited.getId() != null) {
                projectAccessRepository.delete(inherited);
            }
            workspaceRepository.deleteById(sandbox.getId());
            projectRepository.deleteById(project.getId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactlyOneLocalTargetIsRequiredEvenForSuperusers(boolean superuser) {
        String actor = superuser ? "TERRAKUBE_ADMIN" : group;
        var workspace = link("workspace", localWorkspace);
        var both = Map.of("workspace", workspace, "tag", link("tag", localTag));
        writeAs(actor, null, Map.of()).then().statusCode(403);
        writeAs(actor, null, both).then().statusCode(403);
        writeAs(actor, null, Map.of("workspace", link("workspace", foreignWorkspace))).then().statusCode(403);
        assertThat(db.queryForObject("select count(*) from policy_attachment where policy_set_id = ?",
                Integer.class, policy)).isZero();

        String id = writeAs(actor, null, Map.of("workspace", workspace)).then().statusCode(201).extract().path("data.id");
        writeAs(actor, id, Map.of("workspace", Collections.singletonMap("data", null))).then().statusCode(403);
        writeAs(actor, id, both).then().statusCode(403);
        writeAs(actor, id, Map.of("workspace", link("workspace", foreignWorkspace))).then().statusCode(403);
        assertThat(db.queryForObject("select count(*) from policy_attachment where id = ? and workspace_id = ? "
                + "and tag_id is null and project_id is null", Integer.class, id, localWorkspace)).isOne();
    }

    @Test
    void evenOrganizationManagersMustReplaceAnAttachmentToChangeItsTarget() {
        String id = write("tag", localTag, null).then().statusCode(201).extract().path("data.id");
        writeAs(group, id, Map.of("tag", Collections.singletonMap("data", null),
                "workspace", link("workspace", localWorkspace))).then().statusCode(403);
        assertThat(db.queryForObject("select count(*) from policy_attachment where id = ? and tag_id = ? "
                + "and workspace_id is null", Integer.class, id, localTag)).isOne();
    }

    @Test
    void cannotMoveAnAttachmentAndItsTargetToAnotherPolicySet() {
        String otherPolicy = UUID.randomUUID().toString();
        db.update("insert into policy_set (id, name, organization_id, enforcement_level, global) "
                + "values (?, ?, ?, 'HARD_MANDATORY', false)", otherPolicy, otherPolicy, other);
        try {
            String id = write("workspace", localWorkspace, null).then().statusCode(201).extract().path("data.id");
            db.update("update team set manage_policies = true, manage_workspace = true where name = ? and organization_id = ?",
                    group, other);
            db.update("update team set manage_workspace = false where name = ? and organization_id = ?", group, ORG);
            writeAs(group, id, Map.of("policySet", link("policy_set", otherPolicy),
                    "workspace", link("workspace", foreignWorkspace))).then().statusCode(403);
            assertThat(db.queryForObject("select count(*) from policy_attachment where id = ? and policy_set_id = ? "
                    + "and workspace_id = ?", Integer.class, id, policy, localWorkspace)).isOne();
        } finally {
            db.update("delete from policy_attachment where policy_set_id = ?", otherPolicy);
            db.update("delete from policy_set where id = ?", otherPolicy);
        }
    }
}
