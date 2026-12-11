package io.terrakube.api;

import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.quartz.TriggerKey;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Rows of a hosted provider are written by the publish service only: no Elide client, internal tokens included, can
 * create versions or platforms under it or change what identifies them. The same requests keep working for a
 * provider that is not hosted.
 */
class ProviderHostedPermissionTest extends ProviderHostedTestBase {

    private static String versionBody(String number) {
        return "{\"data\":{\"type\":\"version\",\"attributes\":{\"versionNumber\":\"" + number + "\",\"protocols\":\"5.0\"}}}";
    }

    private static String platformBody() {
        return "{\"data\":{\"type\":\"implementation\",\"attributes\":{\"os\":\"linux\",\"arch\":\"arm64\","
                + "\"filename\":\"f.zip\",\"downloadUrl\":\"https://e/x.zip\",\"shasumsUrl\":\"https://e/s\","
                + "\"shasumsSignatureUrl\":\"https://e/s.sig\",\"shasum\":\"" + "1".repeat(64) + "\",\"keyId\":\"K\","
                + "\"trustSignature\":\"\",\"source\":\"s\",\"sourceUrl\":\"https://e\"}}}";
    }

    private static String patch(String type, UUID id, String attributes) {
        return "{\"data\":{\"type\":\"" + type + "\",\"id\":\"" + id + "\",\"attributes\":{" + attributes + "}}}";
    }

    @Test
    void versionCannotBeCreatedUnderHostedProvider() {
        Provider provider = hostedProvider();
        for (String token : new String[]{generatePAT(MANAGER), generatePAT("TERRAKUBE_ADMIN"), generateRegistryToken()}) {
            jsonApi(token, "POST", providerPath(provider) + "/version", versionBody("9.9.9"))
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
        graphQl(generatePAT(MANAGER), "mutation { organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "provider(ids: [\"" + provider.getId() + "\"]) { edges { node { "
                + "version(op: UPSERT, data: {versionNumber: \"9.9.9\", protocols: \"5.0\"}) { edges { node { id } } } } } } } } } }")
                .body("errors", notNullValue());
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }

    @Test
    void platformCannotBeCreatedOrChangedUnderHostedProvider() {
        Version version = version(hostedProvider(), "1.0.0");
        Implementation platform = platform(version, "linux", "amd64");
        for (String token : new String[]{generatePAT(MANAGER), generatePAT("TERRAKUBE_ADMIN"), generateRegistryToken()}) {
            jsonApi(token, "POST", versionPath(version) + "/implementation", platformBody())
                    .statusCode(HttpStatus.FORBIDDEN.value());
            jsonApi(token, "PATCH", platformPath(platform), patch("implementation", platform.getId(),
                    "\"filename\":\"evil.zip\",\"shasum\":\"" + "2".repeat(64) + "\""))
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
        jsonApi(generatePAT(MANAGER), "PATCH", platformPath(platform), patch("implementation", platform.getId(),
                "\"sizeBytes\":1")).statusCode(HttpStatus.FORBIDDEN.value());
        graphQl(generateRegistryToken(), "mutation { implementation(op: UPSERT, data: {os: \"linux\", arch: \"arm64\", "
                + "filename: \"f.zip\", shasum: \"x\", version: {id: \"" + version.getId() + "\"}}) { edges { node { id } } } }")
                .body("errors", notNullValue());

        Implementation stored = implementationRepository.findById(platform.getId()).orElseThrow();
        assertThat(stored.getFilename()).isEqualTo(platform.getFilename());
        assertThat(stored.getShasum()).isEqualTo(platform.getShasum());
        assertThat(implementationRepository.findAllByVersionId(version.getId())).hasSize(1);
    }

    @Test
    void hostedPlatformCannotBeDetachedOrAttached() {
        Version hosted = version(hostedProvider(), "1.0.0");
        Implementation platform = platform(hosted, "linux", "amd64");
        jsonApi(generatePAT(MANAGER), "PATCH", platformPath(platform) + "/relationships/version", "{\"data\":null}")
                .statusCode(org.hamcrest.Matchers.anyOf(org.hamcrest.Matchers.equalTo(400), org.hamcrest.Matchers.equalTo(403)));
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(hosted) + "/relationships/implementation",
                "{\"data\":[]}")
                .statusCode(org.hamcrest.Matchers.anyOf(org.hamcrest.Matchers.equalTo(400), org.hamcrest.Matchers.equalTo(403)));
        assertThat(implementationRepository.findById(platform.getId()).orElseThrow().getVersion().getId()).isEqualTo(hosted.getId());
    }

    @Test
    void hostedProtocolsMustLookLikeTheManifest() {
        Version version = version(hostedProvider(), "1.0.0");
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version), patch("version", version.getId(), "\"protocols\":\"6.0;rm -rf\""))
                .statusCode(HttpStatus.BAD_REQUEST.value());
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version), patch("version", version.getId(), "\"protocols\":\"5.0,6.0\""))
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void renameCannotCollideWithAnotherProviderInAnyCase() {
        Provider hosted = hostedProvider();
        Provider plain = provider(false);
        jsonApi(generatePAT(MANAGER), "PATCH", providerPath(plain), patch("provider", plain.getId(),
                "\"name\":\"" + hosted.getName().toUpperCase() + "\"")).statusCode(HttpStatus.CONFLICT.value());
    }

    @Test
    void onlyManagersMayDeleteHostedPlatforms() {
        Implementation platform = platform(version(hostedProvider(), "1.0.0"), "linux", "amd64");
        jsonApi(generateRegistryToken(), "DELETE", platformPath(platform), null).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT(VIEWER), "DELETE", platformPath(platform), null).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT(MANAGER), "DELETE", platformPath(platform), null).statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void hostedVersionAllowsOnlyStatusMessageAndProtocols() {
        Version version = version(hostedProvider(), "1.0.0");
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version), patch("version", version.getId(),
                "\"status\":\"deprecated\",\"deprecationMessage\":\"Use 2.0.0\",\"protocols\":\"6.0\""))
                .statusCode(HttpStatus.NO_CONTENT.value());
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version), patch("version", version.getId(),
                "\"versionNumber\":\"1.0.1\"")).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version), patch("version", version.getId(),
                "\"verified\":false")).statusCode(HttpStatus.FORBIDDEN.value());

        Version stored = versionRepository.findById(version.getId()).orElseThrow();
        assertThat(stored.getVersionNumber()).isEqualTo("1.0.0");
        assertThat(stored.getProtocols()).isEqualTo("6.0");
        assertThat(stored.getDeprecationMessage()).isEqualTo("Use 2.0.0");
        assertThat(stored.isVerified()).isTrue();
    }

    @Test
    void hostedProviderCannotBeRenamedOrImported() throws Exception {
        Provider provider = hostedProvider();
        String token = generatePAT(MANAGER);
        jsonApi(token, "PATCH", providerPath(provider), patch("provider", provider.getId(), "\"name\":\"renamed\""))
                .statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(token, "PATCH", providerPath(provider), patch("provider", provider.getId(),
                "\"imported\":true,\"registryNamespace\":\"hashicorp\"")).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(token, "PATCH", providerPath(provider), patch("provider", provider.getId(), "\"hosted\":false"))
                .statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(token, "PATCH", providerPath(provider), patch("provider", provider.getId(), "\"description\":\"ok\""))
                .statusCode(HttpStatus.NO_CONTENT.value());

        Provider stored = providerRepository.findById(provider.getId()).orElseThrow();
        assertThat(stored.getName()).isEqualTo(provider.getName());
        assertThat(stored.isImported()).isFalse();
        assertThat(stored.isHosted()).isTrue();
        assertThat(scheduler.getTrigger(TriggerKey.triggerKey("TerrakubeV2_ProviderRefresh_" + provider.getId()))).isNull();
    }

    @Test
    void providerThatIsNotHostedKeepsWorking() {
        Provider provider = provider(false);
        String token = generatePAT(MANAGER);
        String versionId = jsonApi(token, "POST", providerPath(provider) + "/version", versionBody("1.0.0"))
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");
        jsonApi(token, "POST", providerPath(provider) + "/version/" + versionId + "/implementation", platformBody())
                .statusCode(HttpStatus.CREATED.value());
        jsonApi(token, "PATCH", providerPath(provider), patch("provider", provider.getId(), "\"name\":\"" + uniqueName("renamed") + "\""))
                .statusCode(HttpStatus.NO_CONTENT.value());
        Version version = versionRepository.findById(UUID.fromString(versionId)).orElseThrow();
        jsonApi(token, "PATCH", versionPath(version), patch("version", version.getId(), "\"versionNumber\":\"1.0.1\""))
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void hostedProviderRulesOnCreate() {
        String token = generatePAT(MANAGER);
        String name = uniqueName("custom");
        jsonApi(token, "POST", "/api/v1/organization/" + ORGANIZATION_ID + "/provider",
                "{\"data\":{\"type\":\"provider\",\"attributes\":{\"name\":\"" + name + "\",\"hosted\":true}}}")
                .statusCode(HttpStatus.CREATED.value())
                .body("data.attributes.hosted", equalTo(true));
        await().untilAsserted(() -> assertThat(eventRepository
                .findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(UUID.fromString(ORGANIZATION_ID), name))
                .extracting("action").containsExactly(ProviderPublishAction.provider_created));

        jsonApi(token, "POST", "/api/v1/organization/" + ORGANIZATION_ID + "/provider",
                "{\"data\":{\"type\":\"provider\",\"attributes\":{\"name\":\"" + name.toUpperCase() + "\"}}}")
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].detail", containsString("already has a provider named"));
        jsonApi(token, "POST", "/api/v1/organization/" + ORGANIZATION_ID + "/provider",
                "{\"data\":{\"type\":\"provider\",\"attributes\":{\"name\":\"Bad_Name\",\"hosted\":true}}}")
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString("is not a valid provider name"));
        jsonApi(token, "POST", "/api/v1/organization/" + ORGANIZATION_ID + "/provider",
                "{\"data\":{\"type\":\"provider\",\"attributes\":{\"name\":\"" + uniqueName("both")
                        + "\",\"hosted\":true,\"imported\":true,\"registryNamespace\":\"hashicorp\"}}}")
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void versionCannotMoveToAnotherProvider() {
        Provider plain = provider(false);
        Version version = version(plain, "1.0.0");
        Provider other = provider(false);
        jsonApi(generatePAT(MANAGER), "PATCH", versionPath(version) + "/relationships/provider",
                "{\"data\":{\"type\":\"provider\",\"id\":\"" + other.getId() + "\"}}")
                .statusCode(HttpStatus.BAD_REQUEST.value());
        assertThat(versionRepository.findById(version.getId()).orElseThrow().getProvider().getId()).isEqualTo(plain.getId());
    }
}
