package io.terrakube.api;

import io.terrakube.api.repository.ProviderDocumentationPageRepository;
import io.terrakube.api.repository.ProviderDocumentationRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

class ProviderDocumentationControllerTest extends ProviderPublishTestBase {

    @Autowired
    ProviderDocumentationRepository documentationRepository;

    @Autowired
    ProviderDocumentationPageRepository pageRepository;

    private static byte[] docs(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static Map<String, String> firstSet() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("index.md", "---\npage_title: \"Overview\"\n---\n# internal\n\nSee [widget](resources/widget.md).\n");
        files.put("resources/widget.md", "---\npage_title: \"internal_widget\"\nsubcategory: \"Widgets\"\n---\n# internal_widget\n");
        files.put("guides/start.md", "---\npage_title: \"Getting started\"\n---\n# Getting started\n");
        files.put("images/diagram.png", "png");
        return files;
    }

    private io.restassured.response.ValidatableResponse uploadDocs(String token, Provider provider, String version, byte[] archive) {
        return given().header("Authorization", "Bearer " + token).contentType("application/zip").body(archive)
                .when().put("/provider/v1/organization/" + ORGANIZATION_NAME + "/provider/" + provider.getName()
                        + "/version/" + version + "/documentation")
                .then().log().ifValidationFails();
    }

    private String documentationPath(Version version) {
        return versionPath(version) + "/documentation";
    }

    @Test
    void setIsCreatedReadAndReplacedInOneStep() throws Exception {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");

        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(firstSet()))
                .statusCode(HttpStatus.CREATED.value())
                .body("data.pageCount", equalTo(3))
                .body("data.skipped", hasSize(1))
                .body("data.skipped[0].file", equalTo("images/diagram.png"));

        String documentationId = jsonApi(generatePAT(VIEWER), "GET", documentationPath(version), null)
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.pageCount", equalTo(3))
                .body("data.attributes.navigation", containsString("\"slug\":\"widget\""))
                .body("data.attributes.createdBy", equalTo("test@terrakube.io"))
                .extract().path("data.id");
        jsonApi(generatePAT(VIEWER), "GET", documentationPath(version) + "/" + documentationId
                + "/page?filter[provider_documentation_page]=kind==resource;slug==widget", null)
                .statusCode(HttpStatus.OK.value())
                .body("data", hasSize(1))
                .body("data[0].attributes.title", equalTo("internal_widget"))
                .body("data[0].attributes.subcategory", equalTo("Widgets"))
                .body("data[0].attributes.content", equalTo("# internal_widget\n"));

        Map<String, String> second = new LinkedHashMap<>();
        second.put("index.md", "# rewritten\n");
        second.put("resources/gadget.md", "# gadget\n");
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(second))
                .statusCode(HttpStatus.OK.value())
                .body("data.pageCount", equalTo(2));
        UUID id = UUID.fromString(documentationId);
        assertThat(pageRepository.findAllByDocumentationId(id)).extracting(page -> page.getKind() + "/" + page.getSlug())
                .containsExactlyInAnyOrder("overview/index", "resource/gadget");
        assertThat(documentationRepository.findById(id).orElseThrow().getPageCount()).isEqualTo(2);
        assertThat(eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(), provider.getName()))
                .extracting("action").containsExactly(ProviderPublishAction.documentation_published,
                        ProviderPublishAction.documentation_published);
    }

    @Test
    void managersDeleteTheSetAndViewersCannot() throws Exception {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(firstSet())).statusCode(HttpStatus.CREATED.value());
        String id = jsonApi(generatePAT(VIEWER), "GET", documentationPath(version), null).extract().path("data.id");

        jsonApi(generatePAT(VIEWER), "DELETE", documentationPath(version) + "/" + id, null).statusCode(HttpStatus.FORBIDDEN.value());
        uploadDocs(generatePAT(VIEWER), provider, "1.0.0", docs(firstSet())).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT(MANAGER), "DELETE", documentationPath(version) + "/" + id, null).statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(documentationRepository.findById(UUID.fromString(id))).isEmpty();
        assertThat(pageRepository.findAllByDocumentationId(UUID.fromString(id))).isEmpty();
        await().untilAsserted(() -> assertThat(eventRepository
                .findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(), provider.getName()))
                .extracting("action").endsWith(ProviderPublishAction.documentation_deleted));
        // A new set can be published after a delete.
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(firstSet())).statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void removedVersionHidesItsDocumentation() throws Exception {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(firstSet())).statusCode(HttpStatus.CREATED.value());
        version = versionRepository.findById(version.getId()).orElseThrow();
        version.setStatus(VersionStatus.removed);
        versionRepository.saveAndFlush(version);

        int status = jsonApi(generatePAT(VIEWER), "GET", documentationPath(version), null).extract().statusCode();
        String body = jsonApi(generatePAT(VIEWER), "GET", documentationPath(version), null).extract().asString();
        assertThat(status == 403 || status == 404 || (status == 200 && !body.contains("navigation")))
                .as("status %s body %s", status, body).isTrue();
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(firstSet()))
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("version_removed"));
    }

    @Test
    void faultySetChangesNothingAndUnknownVersionIsNotFound() throws Exception {
        Provider provider = hostedProvider();
        Version version = version(provider, "1.0.0");
        platform(version, "linux", "amd64");
        Map<String, String> noPages = new LinkedHashMap<>();
        noPages.put("README.md", "# readme\n");
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", docs(noPages))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("no_documentation_pages"));
        uploadDocs(generatePAT(MANAGER), provider, "1.0.0", "not a zip".getBytes(StandardCharsets.UTF_8))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("not_a_zip_archive"));
        uploadDocs(generatePAT(MANAGER), provider, "9.9.9", docs(firstSet()))
                .statusCode(HttpStatus.NOT_FOUND.value())
                .body("errors[0].code", equalTo("version_not_found"));
        assertThat(versionRepository.findById(version.getId()).orElseThrow().getDocumentation()).isNull();
        assertThat(implementationRepository.findAllByVersionId(version.getId())).hasSize(1);
    }

    @Test
    void draftVersionAcceptsDocumentationAndDeletingTheVersionDeletesIt() throws Exception {
        Provider provider = hostedProvider();
        Version draft = version(provider, "2.0.0");
        draft.setVerified(false);
        versionRepository.saveAndFlush(draft);
        uploadDocs(generatePAT(MANAGER), provider, "2.0.0", docs(firstSet())).statusCode(HttpStatus.CREATED.value());
        String id = jsonApi(generatePAT(MANAGER), "GET", documentationPath(draft), null).extract().path("data.id");

        jsonApi(generatePAT(MANAGER), "DELETE", versionPath(draft), null).statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(documentationRepository.findById(UUID.fromString(id))).isEmpty();
        assertThat(pageRepository.findAllByDocumentationId(UUID.fromString(id))).isEmpty();
    }
}
