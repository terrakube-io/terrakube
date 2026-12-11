package io.terrakube.api;

import io.restassured.response.ValidatableResponse;
import io.terrakube.api.repository.ProviderImplementationRepository;
import io.terrakube.api.repository.ProviderPublishEventRepository;
import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.repository.ProviderSigningKeyRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.mockito.Mockito.when;

/** Data helpers for tests of hosted providers in the demo organization "simple". */
abstract class ProviderHostedTestBase extends ServerApplicationTests {

    static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    static final String ORGANIZATION_NAME = "simple";
    /** Has "manage providers" in the organization. */
    static final String MANAGER = "TERRAKUBE_DEVELOPERS";
    /** Member of the organization without "manage providers". */
    static final String VIEWER = "PROJECT_TEAM_MEMBER";
    static final String JSON_API = "application/vnd.api+json";

    @Autowired
    ProviderRepository providerRepository;

    @Autowired
    ProviderVersionRepository versionRepository;

    @Autowired
    ProviderImplementationRepository implementationRepository;

    @Autowired
    ProviderSigningKeyRepository signingKeyRepository;

    @Autowired
    ProviderPublishEventRepository eventRepository;

    @BeforeEach
    void mockRedis() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    Organization organization() {
        return organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
    }

    static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    Provider provider(boolean hosted) {
        Provider provider = new Provider();
        provider.setName(uniqueName(hosted ? "hosted" : "plain"));
        provider.setOrganization(organization());
        provider.setHosted(hosted);
        return providerRepository.saveAndFlush(provider);
    }

    Provider hostedProvider() {
        return provider(true);
    }

    Version version(Provider provider, String number) {
        Version version = new Version();
        version.setProvider(provider);
        version.setVersionNumber(number);
        version.setProtocols("5.0");
        version.setVerified(provider.isHosted());
        return versionRepository.saveAndFlush(version);
    }

    Implementation platform(Version version, String os, String arch) {
        Implementation platform = new Implementation();
        platform.setVersion(version);
        platform.setOs(os);
        platform.setArch(arch);
        platform.setFilename("terraform-provider-" + version.getProvider().getName() + "_" + version.getVersionNumber()
                + "_" + os + "_" + arch + ".zip");
        platform.setShasum("0".repeat(64));
        if (!version.getProvider().isHosted()) {
            platform.setDownloadUrl("https://example.com/p.zip");
            platform.setShasumsUrl("https://example.com/SHA256SUMS");
            platform.setShasumsSignatureUrl("https://example.com/SHA256SUMS.sig");
            platform.setKeyId("ABCDEF0123456789");
            platform.setTrustSignature("");
            platform.setSource("test");
            platform.setSourceUrl("https://example.com");
        } else {
            platform.setSizeBytes(42L);
        }
        return implementationRepository.saveAndFlush(platform);
    }

    String providerPath(Provider provider) {
        return "/api/v1/organization/" + ORGANIZATION_ID + "/provider/" + provider.getId();
    }

    String versionPath(Version version) {
        return providerPath(version.getProvider()) + "/version/" + version.getId();
    }

    String platformPath(Implementation platform) {
        return versionPath(platform.getVersion()) + "/implementation/" + platform.getId();
    }

    ValidatableResponse jsonApi(String token, String method, String path, String body) {
        var request = given().headers("Authorization", "Bearer " + token);
        if (body != null) {
            // A DELETE with a JSON:API content type and no body is read as a relationship removal: send none.
            request = request.contentType(JSON_API).body(body);
        }
        return request.when().request(method, path).then().log().ifValidationFails();
    }

    ValidatableResponse graphQl(String token, String query) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/json")
                .body("{ \"query\": \"" + query.replace("\"", "\\\"") + "\" }")
                .when()
                .post("/graphql/api/v1")
                .then().log().ifValidationFails();
    }
}
