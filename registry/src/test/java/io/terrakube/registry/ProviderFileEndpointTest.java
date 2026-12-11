package io.terrakube.registry;

import io.restassured.response.Response;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.controller.model.provider.FileDTO;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import org.apache.commons.io.FileUtils;
import org.apache.http.HttpStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** A hosted provider served end to end on local storage: the ticketed download response and the file endpoint. */
class ProviderFileEndpointTest extends OpenRegistryApplicationTests {

    private static final String GRAPHQL_ENDPOINT = "/graphql/api/v1";
    private static final String DOWNLOAD = "/terraform/providers/v1/simple/internal/1.0.0/download/linux/amd64";
    private static final String PACKAGE = "terraform-provider-internal_1.0.0_linux_amd64.zip";
    private static final String SHASUMS = "terraform-provider-internal_1.0.0_SHA256SUMS";
    private static final String SIGNATURE = "terraform-provider-internal_1.0.0_SHA256SUMS.sig";
    private static final String KEY_ID = "51852D87348FFC4C";
    private static final String ARMOR = "-----BEGIN PGP PUBLIC KEY BLOCK-----\\n\\n-----END PGP PUBLIC KEY BLOCK-----";

    private final String organizationId = UUID.randomUUID().toString();
    private final String providerId = UUID.randomUUID().toString();
    private final String versionId = UUID.randomUUID().toString();
    private final byte[] packageBytes = "provider-package-bytes".getBytes(StandardCharsets.UTF_8);
    private final byte[] shasumsBytes = ("41ab  " + PACKAGE + "\n").getBytes(StandardCharsets.UTF_8);
    private final byte[] signatureBytes = {0x01, 0x02, 0x03};
    private Path organizationDir;

    @Autowired
    CacheManager cacheManager;

    @MockitoSpyBean
    StorageService storageService;

    @Value("${io.terrakube.token.internal}")
    String internalSecret;

    @MockitoSpyBean
    ModuleDownloadTicketService ticketService;

    @BeforeAll
    void writeReleaseFiles() throws IOException {
        organizationDir = Path.of(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot", "local", "providers", organizationId);
        Path versionDir = organizationDir.resolve(providerId).resolve(versionId);
        Files.createDirectories(versionDir);
        Files.write(versionDir.resolve(PACKAGE), packageBytes);
        Files.write(versionDir.resolve(SHASUMS), shasumsBytes);
        Files.write(versionDir.resolve(SIGNATURE), signatureBytes);
    }

    @AfterAll
    void deleteReleaseFiles() throws IOException {
        FileUtils.deleteDirectory(organizationDir.toFile());
    }

    @BeforeEach
    void stubApi() {
        wireMockServer.resetAll();
        cacheManager.getCache(CacheConfig.PROVIDER_FILE_CACHE).clear();
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("implementation(filter"))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(hostedImplementation())));
    }

    @Test
    void downloadResponseHasRelativeTicketedUrlsAndTheSigningKey() {
        Response download = given().get(DOWNLOAD);

        assertThat(download.statusCode()).isEqualTo(HttpStatus.SC_OK);
        assertThat(download.header("Cache-Control")).isEqualTo("no-store");
        assertThat(download.header("ETag")).isNull();
        String prefix = "../../../../../files/" + organizationId + "/" + providerId + "/" + versionId + "/";
        assertThat(download.jsonPath().getString("download_url")).startsWith(prefix + PACKAGE + "?ticket=");
        assertThat(download.jsonPath().getString("shasums_url")).startsWith(prefix + SHASUMS + "?ticket=");
        assertThat(download.jsonPath().getString("shasums_signature_url")).startsWith(prefix + SIGNATURE + "?ticket=");
        assertThat(download.jsonPath().getString("filename")).isEqualTo(PACKAGE);
        assertThat(download.jsonPath().getString("shasum")).isEqualTo("41ab");
        assertThat(download.jsonPath().getList("protocols")).containsExactly("6.0");
        assertThat(download.jsonPath().getString("signing_keys.gpg_public_keys[0].key_id")).isEqualTo(KEY_ID);
        assertThat(download.jsonPath().getString("signing_keys.gpg_public_keys[0].ascii_armor"))
                .startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----");
        assertThat(download.asString()).doesNotContain("organizationId", "versionId", "hosted", "shasumsFilename");
    }

    @Test
    void eachUrlResolvesToTheFileEndpointAndReturnsTheStoredBytes() {
        Response download = given().get(DOWNLOAD);

        assertFile(download.jsonPath().getString("download_url"), PACKAGE, packageBytes, "application/zip");
        assertFile(download.jsonPath().getString("shasums_url"), SHASUMS, shasumsBytes, "text/plain");
        assertFile(download.jsonPath().getString("shasums_signature_url"), SIGNATURE, signatureBytes, "application/octet-stream");
    }

    // The 60 s cache holds the lookup; every response still gets fresh tickets of its own. Counted on the
    // spy rather than compared: tickets made in the same second are identical strings.
    @Test
    void ticketsAreCreatedPerRequestAfterTheCachedLookup() {
        assertThat(given().get(DOWNLOAD).statusCode()).isEqualTo(HttpStatus.SC_OK);
        assertThat(given().get(DOWNLOAD).statusCode()).isEqualTo(HttpStatus.SC_OK);

        for (String filename : new String[]{PACKAGE, SHASUMS, SIGNATURE}) {
            verify(ticketService, times(2)).createProviderFileTicket(organizationId, providerId, versionId, filename);
        }
        @SuppressWarnings("unchecked")
        com.github.benmanes.caffeine.cache.Cache<Object, Object> cached = (com.github.benmanes.caffeine.cache.Cache<Object, Object>)
                cacheManager.getCache(CacheConfig.PROVIDER_FILE_CACHE).getNativeCache();
        assertThat(cached.asMap().values()).singleElement().isInstanceOfSatisfying(FileDTO.class, file -> {
            assertThat(file.getDownload_url()).isNull();
            assertThat(file.getShasums_url()).isNull();
            assertThat(file.getShasums_signature_url()).isNull();
        });
        wireMockServer.verify(1, com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlPathEqualTo(GRAPHQL_ENDPOINT)));
    }

    @Test
    void missingForeignOrExpiredTicketIs403WithoutReadingStorage() {
        String other = ticketService.createProviderFileTicket(organizationId, providerId, versionId, SHASUMS);
        String expired = new ModuleDownloadTicketService(internalSecret, -10)
                .createProviderFileTicket(organizationId, providerId, versionId, PACKAGE);

        assertThat(fileStatus(PACKAGE, null)).isEqualTo(HttpStatus.SC_FORBIDDEN);
        assertThat(fileStatus(PACKAGE, "")).isEqualTo(HttpStatus.SC_FORBIDDEN);
        assertThat(fileStatus(PACKAGE, "123.abcd")).isEqualTo(HttpStatus.SC_FORBIDDEN);
        assertThat(fileStatus(PACKAGE, other)).isEqualTo(HttpStatus.SC_FORBIDDEN);
        assertThat(fileStatus(PACKAGE, expired)).isEqualTo(HttpStatus.SC_FORBIDDEN);

        verify(storageService, never()).readObject(anyString());
        verify(storageService, never()).presignObject(anyString());
    }

    @Test
    void invalidPathValuesAre404BeforeTheTicketCheck() {
        String ticket = ticketService.createProviderFileTicket(organizationId, providerId, versionId, PACKAGE);

        assertThat(given().urlEncodingEnabled(false)
                .get("/terraform/providers/v1/files/not-a-uuid/" + providerId + "/" + versionId + "/" + PACKAGE)
                .statusCode()).isEqualTo(HttpStatus.SC_NOT_FOUND);
        assertThat(given().urlEncodingEnabled(false)
                .get("/terraform/providers/v1/files/" + organizationId.toUpperCase() + "/" + providerId + "/" + versionId + "/" + PACKAGE)
                .statusCode()).isEqualTo(HttpStatus.SC_NOT_FOUND);
        for (String name : new String[]{"module.zip", "terraform-provider-internal_1.0.0_manifest.json",
                "terraform-provider-Internal_1.0.0_linux_amd64.zip", "terraform-provider-internal_v1.0.0_SHA256SUMS",
                "terraform-provider-internal_1.0.0_linux_amd64.tar.gz", "terraform-provider-internal_1.0.0_SHA256SUMS.72D7468F.sig"}) {
            assertThat(fileStatus(name, ticket)).as(name).isEqualTo(HttpStatus.SC_NOT_FOUND);
        }

        verify(storageService, never()).readObject(anyString());
    }

    // A release file name passes the name check and stops at the ticket check: 403, not 404.
    @ParameterizedTest
    @MethodSource("acceptedReleaseFiles")
    void acceptedReleaseFileNameReachesTheTicketCheck(String name) {
        assertThat(fileStatus(name, null)).isEqualTo(HttpStatus.SC_FORBIDDEN);
    }

    @ParameterizedTest
    @MethodSource("rejectedReleaseFiles")
    void rejectedReleaseFileNameIs404(String name) {
        assertThat(fileStatus(name, null)).isEqualTo(HttpStatus.SC_NOT_FOUND);
    }

    static Stream<String> acceptedReleaseFiles() {
        return Stream.of(PACKAGE, SHASUMS, SIGNATURE,
                "terraform-provider-a_0.0.0_SHA256SUMS",
                "terraform-provider-my-provider_10.20.30_darwin_arm64.zip",
                "terraform-provider-" + "a".repeat(32) + "_1.0.0_SHA256SUMS",
                "terraform-provider-internal_1.0.0-alpha.1_SHA256SUMS",
                "terraform-provider-internal_1.0.0-0.3.7_SHA256SUMS",
                "terraform-provider-internal_1.0.0-x-y-z.--_SHA256SUMS",
                "terraform-provider-internal_1.0.0+20130313144700_SHA256SUMS",
                "terraform-provider-internal_1.0.0+build-1_SHA256SUMS.sig",
                "terraform-provider-internal_1.0.0-beta+exp.sha.5114f85_linux_amd64.zip",
                // Exactly the 255-character limit.
                "terraform-provider-x_1.0.0+" + "a".repeat(217) + "_SHA256SUMS");
    }

    static Stream<String> rejectedReleaseFiles() {
        return Stream.of(
                "terraform-provider-_1.0.0_SHA256SUMS",
                "terraform-provider--a_1.0.0_SHA256SUMS",
                "terraform-provider-a-_1.0.0_SHA256SUMS",
                "terraform-provider-" + "a".repeat(33) + "_1.0.0_SHA256SUMS",
                "terraform-provider-a_b_1.0.0_SHA256SUMS",
                "terraform-provider-internal_01.0.0_SHA256SUMS",
                "terraform-provider-internal_1.00.0_SHA256SUMS",
                "terraform-provider-internal_1.0_SHA256SUMS",
                "terraform-provider-internal_1.0.0.0_SHA256SUMS",
                "terraform-provider-internal_1.0.0-_SHA256SUMS",
                "terraform-provider-internal_1.0.0+_SHA256SUMS",
                "terraform-provider-internal_1.0.0-a..b_SHA256SUMS",
                "terraform-provider-internal_1.0.0-+b_SHA256SUMS",
                "terraform-provider-internal_1.0.0+a+b_SHA256SUMS",
                "terraform-provider-internal_1.0.0-a_b_SHA256SUMS",
                "terraform-provider-internal_1.0.0_linux_amd64_x.zip",
                "terraform-provider-internal_1.0.0_linux.zip",
                "terraform-provider-internal_1.0.0_SHA256SUMS.sig.sig",
                "terraform-provider-internal_1.0.0_sha256sums",
                // One character over the limit.
                "terraform-provider-x_1.0.0+" + "a".repeat(218) + "_SHA256SUMS");
    }

    @Test
    void missingObjectIs404() {
        String missing = "terraform-provider-internal_1.0.0_darwin_arm64.zip";
        String ticket = ticketService.createProviderFileTicket(organizationId, providerId, versionId, missing);

        assertThat(fileStatus(missing, ticket)).isEqualTo(HttpStatus.SC_NOT_FOUND);
    }

    private void assertFile(String relativeUrl, String filename, byte[] expected, String contentType) {
        // The CLIs resolve each URL against the download response, as for any relative reference.
        URI resolved = URI.create(DOWNLOAD).resolve(relativeUrl);
        assertThat(resolved.getPath()).isEqualTo("/terraform/providers/v1/files/" + organizationId + "/" + providerId
                + "/" + versionId + "/" + filename);

        Response file = given().urlEncodingEnabled(false).get(resolved.toString());
        assertThat(file.statusCode()).isEqualTo(HttpStatus.SC_OK);
        assertThat(file.header("Cache-Control")).isEqualTo("no-store");
        assertThat(file.contentType()).startsWith(contentType);
        assertThat(file.asByteArray()).isEqualTo(expected);
    }

    private int fileStatus(String filename, String ticket) {
        String path = "/terraform/providers/v1/files/" + organizationId + "/" + providerId + "/" + versionId + "/" + filename;
        return given().urlEncodingEnabled(false).get(ticket == null ? path : path + "?ticket=" + ticket).statusCode();
    }

    private String hostedImplementation() {
        return """
                {"data":{"organization":{"edges":[{"node":{"id":"%s","name":"simple","provider":{"edges":[{"node":{
                  "id":"%s","name":"internal","hosted":true,"version":{"edges":[{"node":{
                    "id":"%s","versionNumber":"1.0.0","protocols":"6.0","status":"active","verified":true,
                    "signingKey":{"edges":[{"node":{"id":"5c1e7f3a-0000-4000-8000-000000000001","keyId":"%s","asciiArmor":"%s"}}]},
                    "implementation":{"edges":[{"node":{"id":"8c7fd5f4-d43f-4395-9b92-89c1dbcf6927","os":"linux","arch":"amd64",
                      "filename":"%s","downloadUrl":null,"shasumsUrl":null,"shasumsSignatureUrl":null,"shasum":"41ab",
                      "keyId":null,"asciiArmor":null,"trustSignature":null,"source":null,"sourceUrl":null,"sizeBytes":22}}]}
                  }}]}
                }}]}}}]}}}
                """.formatted(organizationId, providerId, versionId, KEY_ID, ARMOR, PACKAGE);
    }
}
