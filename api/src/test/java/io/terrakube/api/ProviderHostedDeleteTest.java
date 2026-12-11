package io.terrakube.api;

import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;


import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that hosted provider rows can be deleted through JSON:API and GraphQL (research O6). Deleting a row makes
 * Elide update the other side of each relationship that is not cascaded, which runs the update permissions of that
 * field; restrictions on hosted rows therefore sit on attributes and on create, never on relationship fields.
 *
 * <p>Result (2026-12-10): with {@code cascade = REMOVE} on {@code Provider.version} and {@code Version.implementation},
 * every delete below succeeds for a manager, also after the hosted restrictions were added; a platform delete updates
 * {@code Version.implementation} and a version delete updates {@code Provider.version}, both under the class-level
 * update permission of the parent.
 */
class ProviderHostedDeleteTest extends ProviderHostedTestBase {


    @Test
    void versionWithPlatformsIsDeletedThroughJsonApi() {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        Implementation platform = platform(version, "linux", "amd64");

        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/provider/" + provider.getId() + "/version/" + version.getId())
                .then().log().ifValidationFails()
                .statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(versionRepository.findById(version.getId())).isEmpty();
        assertThat(implementationRepository.findById(platform.getId())).isEmpty();
        assertThat(providerRepository.findById(provider.getId())).isPresent();
    }

    @Test
    void providerWithVersionsIsDeletedThroughJsonApi() {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        Implementation platform = platform(version, "linux", "amd64");

        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/provider/" + provider.getId())
                .then().log().ifValidationFails()
                .statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(providerRepository.findById(provider.getId())).isEmpty();
        assertThat(versionRepository.findById(version.getId())).isEmpty();
        assertThat(implementationRepository.findById(platform.getId())).isEmpty();
    }

    @Test
    void platformIsDeletedThroughJsonApi() {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        Implementation platform = platform(version, "linux", "amd64");
        Implementation other = platform(version, "darwin", "arm64");

        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/provider/" + provider.getId() + "/version/"
                        + version.getId() + "/implementation/" + platform.getId())
                .then().log().ifValidationFails()
                .statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(implementationRepository.findById(platform.getId())).isEmpty();
        assertThat(implementationRepository.findById(other.getId())).isPresent();
        assertThat(versionRepository.findById(version.getId())).isPresent();
    }

    @Test
    void versionIsDeletedThroughGraphQl() {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        Implementation platform = platform(version, "linux", "amd64");

        graphQl("mutation { organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "provider(ids: [\"" + provider.getId() + "\"]) { edges { node { "
                + "version(op: DELETE, ids: [\"" + version.getId() + "\"]) { edges { node { id } } } } } } } } } }");

        assertThat(versionRepository.findById(version.getId())).isEmpty();
        assertThat(implementationRepository.findById(platform.getId())).isEmpty();
    }

    @Test
    void providerIsDeletedThroughGraphQl() {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        platform(version, "linux", "amd64");

        graphQl("mutation { organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "provider(op: DELETE, ids: [\"" + provider.getId() + "\"]) { edges { node { id } } } } } } }");

        assertThat(providerRepository.findById(provider.getId())).isEmpty();
        assertThat(versionRepository.findById(version.getId())).isEmpty();
    }

    private void graphQl(String mutation) {
        graphQl(generatePAT(MANAGER), mutation)
                .statusCode(HttpStatus.OK.value())
                .body("errors", org.hamcrest.Matchers.nullValue());
    }
}
