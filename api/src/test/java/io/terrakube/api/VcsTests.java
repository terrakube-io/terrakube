package io.terrakube.api;

import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.repository.GitHubAppTokenRepository;
import io.terrakube.api.rs.vcs.GitHubAppToken;
import java.util.UUID;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;

class VcsTests extends ServerApplicationTests{

    @Autowired
    private VcsRepository vcsRepository;

    @Autowired
    private GitHubAppTokenRepository tokens;

    @Test
    void conflictingTokenInsertDoesNotRollBackTheCaller(@Autowired PlatformTransactionManager transactions) {
        UUID vcsId = UUID.randomUUID();
        GitHubAppToken winner = installation(vcsId, "one");
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                GitHubAppToken duplicate = new GitHubAppToken();
                duplicate.setVcsId(vcsId);
                duplicate.setAppId(winner.getAppId());
                duplicate.setOwner(winner.getOwner());
                duplicate.setInstallationId(winner.getInstallationId());
                duplicate.setToken("two");
                assertThrows(DataIntegrityViolationException.class, () -> tokens.insertToken(duplicate));
                GitHubAppToken found = tokens.findAfterConcurrentInsert(vcsId, "Iv1.example", "acme");
                assertEquals(winner.getId(), found.getId());
                assertEquals("one", tokens.findById(winner.getId()).orElseThrow().getToken());
            });
        } finally {
            tokens.delete(winner);
        }
    }

    @Test
    void registryAndRepositorySelectOnlyTheRequestedConnectionsToken() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        GitHubAppToken one = installation(first, "one");
        try {
            GitHubAppToken two = installation(second, "two");
            try {
                assertEquals(one.getId(), tokens.findByVcsIdAndAppIdAndOwner(first, "Iv1.example", "acme").getId());
                given().header("Authorization", "Bearer " + generateRegistryToken())
                        .queryParam("filter[github_app_token]", "vcsId==" + second + ";appId==Iv1.example;owner==acme")
                        .get("/api/v1/github_app_token").then().statusCode(200)
                        .body("data.size()", equalTo(1))
                        .body("data[0].attributes.vcsId", equalTo(second.toString()))
                        .body("data[0].attributes.token", equalTo("two"));
            } finally {
                tokens.delete(two);
            }
        } finally {
            tokens.delete(one);
        }
    }

    private GitHubAppToken installation(UUID vcsId, String value) {
        GitHubAppToken row = new GitHubAppToken();
        row.setVcsId(vcsId);
        row.setAppId("Iv1.example");
        row.setOwner("acme");
        row.setInstallationId("123");
        row.setToken(value);
        return tokens.save(row);
    }

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        wireMockServer.resetAll();
    }

    @Test
    void searchVcsAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }
    @Test
    void searchVcsAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void createVcsAsOrgMember() {
        String vcsId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"vcs\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"githubConnection\",\n" +
                        "      \"description\": \"vcsGitHubDescription\",\n" +
                        "      \"vcsType\": \"GITHUB\",\n" +
                        "      \"clientId\": \"12345\",\n" +
                        "      \"clientSecret\": \"12345\",\n" +
                        "      \"accessToken\": \"12345\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("githubConnection"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs/" + vcsId)
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }
    @Test
    void createVcsAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"vcs\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"githubConnection\",\n" +
                        "      \"description\": \"vcsGitHubDescription\",\n" +
                        "      \"vcsType\": \"GITHUB\",\n" +
                        "      \"clientId\": \"12345\",\n" +
                        "      \"clientSecret\": \"12345\",\n" +
                        "      \"accessToken\": \"12345\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void readVCSAsInternal() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void readVCSAsAccessToken() {
        //Able to create the vcs connection
        String vcsId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"vcs\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"githubConnection\",\n" +
                        "      \"description\": \"vcsGitHubDescription\",\n" +
                        "      \"vcsType\": \"GITHUB\",\n" +
                        "      \"clientId\": \"12345\",\n" +
                        "      \"clientSecret\": \"12345\",\n" +
                        "      \"accessToken\": \"12345\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("githubConnection"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        //Read the vcs connection as TERRAKUBE_DEVELOPERS does not include the access token
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs/"+vcsId)
                .then()
                .assertThat()
                .body("data.attributes", not(hasKey("accessToken")))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        //Read the vcs connection as TERRAKUBE_ADMIN does not include the access token
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs/"+vcsId)
                .then()
                .assertThat()
                .body("data.attributes", not(hasKey("accessToken")))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        //Read the vcs connection as the registry include the access token
        given()
                .headers("Authorization", "Bearer " + generateRegistryToken())
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs/"+vcsId)
                .then()
                .assertThat()
                .body("data.attributes", hasKey("accessToken"))
                .body("data.attributes.accessToken", IsEqual.equalTo("12345"))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        // Delete the test vcs connection
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/vcs/"+vcsId)
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }
}
