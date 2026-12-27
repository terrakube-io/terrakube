package io.terrakube.api;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.mockito.Mockito.when;

class OrganizationTests extends ServerApplicationTests {

    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private io.terrakube.api.repository.ProjectRepository projectRepository;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void searchOrganizationAsAdmin() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN")).when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8")
                .then()
                .assertThat().body("data.attributes.name", equalTo("simple"))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void createOrganizationAsAdmin() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"organization\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"Terrakube\",\n" +
                        "      \"description\": \"Terrakube organization\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/")
                .then()
                .assertThat().body("data.attributes.name", equalTo("Terrakube"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void createOrganizationWithNameDifferingOnlyByCaseIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"organization\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"SIMPLE\",\n" +
                        "      \"description\": \"Case variant of the simple organization\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/")
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.CONFLICT.value());
    }

    @Test
    void renameOrganizationToNameDifferingOnlyByCaseIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"organization\",\n" +
                        "    \"id\": \"3a130a1c-d96f-4f99-83b8-58d472567e3a\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"Simple\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .patch("/api/v1/organization/3a130a1c-d96f-4f99-83b8-58d472567e3a")
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.CONFLICT.value());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN")).when()
                .get("/api/v1/organization/3a130a1c-d96f-4f99-83b8-58d472567e3a")
                .then()
                .assertThat().body("data.attributes.name", equalTo("aws"))
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void disablingAnOrganizationSoftDeletesItsWorkspaces() {
        // The soft delete runs from the field-level UPDATE binding on "disabled", so go through Elide's
        // JSON:API PATCH rather than calling the hook directly.
        Organization organization = new Organization();
        organization.setName("disable-" + UUID.randomUUID().toString().substring(0, 8));
        organization.setDescription("Disabled with a workspace");
        organization = organizationRepository.save(organization);
        Project project = new Project();
        project.setName("disable-" + UUID.randomUUID().toString().substring(0, 8));
        project.setOrganization(organization);
        project = projectRepository.save(project);

        Workspace workspace = new Workspace();
        workspace.setName("disable-" + UUID.randomUUID().toString().substring(0, 8));
        workspace.setSource("https://github.com/terrakube-io/terraform-sample.git");
        workspace.setBranch("main");
        workspace.setIacType("terraform");
        workspace.setTerraformVersion("1.0");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);
        jdbcTemplate.update("insert into workspace_project_migration (workspace_id, organization_id, project_id) "
                        + "values (?, ?, ?)",
                workspace.getId().toString(), organization.getId().toString(), project.getId().toString());
        UUID organizationId = organization.getId();
        UUID projectId = project.getId();

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"" + organization.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"disabled\": true\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/" + organization.getId())
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            // The workspace's @SQLRestriction hides soft-deleted rows from the repository, so read the column directly.
            EntityManager entityManager = entityManagerFactory.createEntityManager();
            try {
                Object deleted = entityManager
                        .createNativeQuery("SELECT deleted FROM workspace WHERE id = :id")
                        .setParameter("id", workspace.getId().toString())
                        .getSingleResult();
                assertThat(deleted).isEqualTo(true);
            } finally {
                entityManager.close();
            }
            Integer pendingMigrations = jdbcTemplate.queryForObject(
                    "select count(*) from workspace_project_migration where organization_id = ?",
                    Integer.class, organizationId.toString());
            assertThat(pendingMigrations).isZero();
        } finally {
            jdbcTemplate.update("delete from project where id = ?", projectId.toString());
            deleteOrganizationWithWorkspaces(organizationId);
        }
    }

    @Test
    void updatingOtherFieldsWorksNextToALegacyCaseVariant() {
        // Existing PostgreSQL installs can already hold "AWS" next to the seeded "aws"; both must stay editable.
        Organization caseVariant = new Organization();
        caseVariant.setName("AWS");
        caseVariant.setDescription("Legacy case variant");
        caseVariant = organizationRepository.save(caseVariant);

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"3a130a1c-d96f-4f99-83b8-58d472567e3a\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"description\": \"Updated next to a case variant\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/3a130a1c-d96f-4f99-83b8-58d472567e3a")
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"" + caseVariant.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"disabled\": true\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/" + caseVariant.getId())
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        } finally {
            deleteOrganizationWithWorkspaces(caseVariant.getId());
            organizationRepository.findById(UUID.fromString("3a130a1c-d96f-4f99-83b8-58d472567e3a")).ifPresent(aws -> {
                aws.setDescription("aws sample organization");
                organizationRepository.save(aws);
            });
        }
    }

    // Organization has @SQLRestriction("disabled = false") and Workspace has @SQLRestriction("deleted = false"),
    // so once a test disables an organization the repositories can't see it and deleteById silently does
    // nothing. Native deletes bypass the restriction and keep the shared database clean for later tests.
    private void deleteOrganizationWithWorkspaces(UUID organizationId) {
        EntityManager entityManager = entityManagerFactory.createEntityManager();
        try {
            entityManager.getTransaction().begin();
            entityManager.createNativeQuery("DELETE FROM workspace WHERE organization_id = :id")
                    .setParameter("id", organizationId.toString())
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM template WHERE organization_id = :id")
                    .setParameter("id", organizationId.toString())
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM organization WHERE id = :id")
                    .setParameter("id", organizationId.toString())
                    .executeUpdate();
            entityManager.getTransaction().commit();
        } finally {
            if (entityManager.getTransaction().isActive()) {
                entityManager.getTransaction().rollback();
            }
            entityManager.close();
        }
    }

    @Test
    void searchOrganizationAsNonMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_ADMIN")).when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void searchOrganizationInvalidToken() {
        given()
                .headers("Authorization", "Bearer ").when()
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    void invalidOrganizationNamesAreRejectedWithBadRequestAndMax32Accepted() {
        for (String invalidName : new String[] {"bad:org", "bad#org", "bad org", "x".repeat(33)}) {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"" + invalidName + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .post("/api/v1/organization/")
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"3a130a1c-d96f-4f99-83b8-58d472567e3a\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"" + invalidName + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/3a130a1c-d96f-4f99-83b8-58d472567e3a")
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        }

        String valid32 = "org_" + "x".repeat(28);
        String createdId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"organization\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"" + valid32 + "\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/")
                .then()
                .assertThat().body("data.attributes.name", equalTo(valid32))
                .statusCode(HttpStatus.CREATED.value())
                .extract()
                .path("data.id");

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"" + createdId + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"disabled\": true\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/" + createdId)
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        } finally {
            deleteOrganizationWithWorkspaces(UUID.fromString(createdId));
        }
    }

    @Test
    void legacyOrganizationNameRemainsEditableForOtherFields() {
        Organization legacy = new Organization();
        legacy.setName("legacy.org");
        legacy.setDescription("Seeded legacy name");
        legacy = organizationRepository.save(legacy);

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"" + legacy.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"description\": \"Updated without changing name\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"organization\",\n" +
                            "    \"id\": \"" + legacy.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"bad:x\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        } finally {
            deleteOrganizationWithWorkspaces(legacy.getId());
        }
    }

}
