package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.PgpTestKeys;
import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

class ProviderPublishControllerTest extends ProviderPublishTestBase {

    @Test
    void releaseIsPublishedInOrder() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64", "darwin_arm64");

        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value())
                .body("data.role", equalTo("checksums"))
                .body("data.result", equalTo("stored"))
                .body("data.versionState", equalTo("draft"));
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value())
                .body("data.result", equalTo("verified"))
                .body("data.versionState", equalTo("verified"));
        upload(release, release.manifestName()).statusCode(HttpStatus.CREATED.value())
                .body("data.role", equalTo("manifest"))
                .body("data.versionState", equalTo("verified"));
        upload(release, release.packageName("linux_amd64")).statusCode(HttpStatus.CREATED.value())
                .body("data.role", equalTo("package"))
                .body("data.os", equalTo("linux"))
                .body("data.arch", equalTo("amd64"))
                .body("data.result", equalTo("published"))
                .body("data.versionState", equalTo("published"))
                .body("data.sizeBytes", equalTo(release.file(release.packageName("linux_amd64")).length))
                .body("data.warnings[0]", containsString("60 seconds"));

        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.0.0").orElseThrow();
        assertThat(version.isVerified()).isTrue();
        assertThat(version.getSigningKey().getKeyId()).isEqualTo(signer.keyId());
        assertThat(version.getProtocols()).isEqualTo("6.0");
        assertThat(version.getCreatedBy()).isEqualTo("test@terrakube.io");
        Implementation platform = implementationRepository.findByVersionIdAndOsAndArch(version.getId(), "linux", "amd64").orElseThrow();
        assertThat(platform.getFilename()).isEqualTo(release.packageName("linux_amd64"));
        assertThat(platform.getShasum()).isEqualTo(TestRelease.sha256(release.file(release.packageName("linux_amd64"))));
        assertThat(platform.getSizeBytes()).isEqualTo(release.file(release.packageName("linux_amd64")).length);
        assertThat(platform.getDownloadUrl()).isNull();

        String versionId = version.getId().toString();
        assertThat(stored(provider, versionId, release.checksumsName())).hasBinaryContent(release.file(release.checksumsName()));
        assertThat(stored(provider, versionId, release.signatureName())).hasBinaryContent(release.file(release.signatureName()));
        assertThat(stored(provider, versionId, release.packageName("linux_amd64")))
                .hasBinaryContent(release.file(release.packageName("linux_amd64")));
        assertThat(stored(provider, versionId, release.packageName("darwin_arm64"))).doesNotExist();
        assertThat(eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(), provider.getName()))
                .extracting("action")
                .containsExactly(ProviderPublishAction.version_verified, ProviderPublishAction.platform_published);
    }

    @Test
    void callersWithoutPublishRightsAreRefusedAndNothingIsStored() {
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64");
        byte[] checksums = release.file(release.checksumsName());

        // Without a bearer token the API's security chain refuses the PUT itself (403, before the controller).
        upload(null, provider.getName(), "1.0.0", release.checksumsName(), checksums).statusCode(HttpStatus.FORBIDDEN.value());
        upload(generatePAT(VIEWER), provider.getName(), "1.0.0", release.checksumsName(), checksums)
                .statusCode(HttpStatus.FORBIDDEN.value())
                .body("errors[0].code", equalTo("forbidden"));
        upload(generatePAT("FAKE_DEVELOPERS"), provider.getName(), "1.0.0", release.checksumsName(), checksums)
                .statusCode(HttpStatus.FORBIDDEN.value());
        for (String internal : new String[]{generateRegistryToken(), generateExecutorToken(), generateSystemToken()}) {
            upload(internal, provider.getName(), "1.0.0", release.checksumsName(), checksums)
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
        upload(generatePAT(MANAGER), provider.getName(), "1.0.0", release.checksumsName(), checksums)
                .statusCode(HttpStatus.CREATED.value());
        assertThat(versionRepository.findAllByProviderId(provider.getId())).hasSize(1);
    }

    @Test
    void unknownOrganizationLooksLikeAForbiddenOne() {
        given().header("Authorization", "Bearer " + generatePAT(MANAGER)).contentType("application/octet-stream")
                .body(new byte[]{1})
                .when().put("/provider/v1/organization/no-such-org/provider/x/version/1.0.0/file/terraform-provider-x_1.0.0_SHA256SUMS")
                .then().statusCode(HttpStatus.FORBIDDEN.value())
                .body("errors[0].detail", containsString("no-such-org"));
    }

    private static io.restassured.specification.RequestSpecification given() {
        return io.restassured.RestAssured.given();
    }

    @Test
    void providerMustExistAndBeHosted() {
        String token = generatePAT(MANAGER);
        upload(token, "nothing-here", "1.0.0", "terraform-provider-nothing-here_1.0.0_SHA256SUMS", new byte[]{1})
                .statusCode(HttpStatus.NOT_FOUND.value())
                .body("errors[0].code", equalTo("provider_not_found"));
        Provider plain = provider(false);
        upload(token, plain.getName(), "1.0.0", "terraform-provider-" + plain.getName() + "_1.0.0_SHA256SUMS", new byte[]{1})
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("provider_not_hosted"));
    }

    @Test
    void pathValuesAreCheckedBeforeAnything() {
        String token = generatePAT(MANAGER);
        upload(token, "Bad_Name", "1.0.0", "terraform-provider-Bad_Name_1.0.0_SHA256SUMS", new byte[]{1})
                .statusCode(HttpStatus.BAD_REQUEST.value()).body("errors[0].code", equalTo("invalid_name"));
        upload(token, "x", "v1.0.0", "terraform-provider-x_v1.0.0_SHA256SUMS", new byte[]{1})
                .statusCode(HttpStatus.BAD_REQUEST.value()).body("errors[0].code", equalTo("invalid_version"));
        upload(token, "x", "1.0.0", "terraform-provider-x_1.0.0_beos_m68k.zip", new byte[]{1})
                .statusCode(HttpStatus.BAD_REQUEST.value()).body("errors[0].code", equalTo("unknown_platform"))
                .body("errors[0].meta.file", equalTo("terraform-provider-x_1.0.0_beos_m68k.zip"));
        upload(token, "x", "1.0.0", "notes.txt", new byte[]{1})
                .statusCode(HttpStatus.BAD_REQUEST.value()).body("errors[0].code", equalTo("unexpected_file_name"));
        // Before the permission check: a viewer gets the same answer for a malformed path.
        upload(generatePAT(VIEWER), "x", "1.0.0", "notes.txt", new byte[]{1}).statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void filesThatComeTooEarlyAreRefused() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.0.1", signer, "linux_amd64");

        upload(release, release.signatureName()).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("checksums_required"))
                .body("errors[0].detail", containsString(release.checksumsName()));
        upload(release, release.packageName("linux_amd64")).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("checksums_required"));
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.packageName("linux_amd64")).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("checksums_required"));
        upload(release, release.manifestName()).statusCode(HttpStatus.CONFLICT.value());
        assertThat(implementationRepository.findAllByVersionId(
                versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.0.1").orElseThrow().getId())).isEmpty();
    }

    @Test
    void signaturesThatDoNotVerifyAreRefusedAndCanBeRetried() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "2.0.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());

        PgpTestKeys stranger = PgpTestKeys.rsa("Stranger <x@e>");
        upload(generatePAT(MANAGER), provider.getName(), "2.0.0", release.signatureName(),
                stranger.sign(release.file(release.checksumsName())))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("signing_key_unknown"))
                .body("errors[0].detail", containsString(stranger.keyId()));
        upload(generatePAT(MANAGER), provider.getName(), "2.0.0", release.signatureName(),
                signer.signArmored(release.file(release.checksumsName())))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("signature_armored"));
        upload(generatePAT(MANAGER), provider.getName(), "2.0.0", release.signatureName(),
                signer.sign("other".getBytes(StandardCharsets.US_ASCII)))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("signature_invalid"));
        assertThat(versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "2.0.0").orElseThrow().isVerified()).isFalse();

        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value())
                .body("data.result", equalTo("verified"));
    }

    @Test
    void packagesAreCheckedAgainstTheSignedChecksums() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "3.0.0", signer, "linux_amd64", "darwin_arm64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());

        byte[] tampered = Arrays.copyOf(release.file(release.packageName("darwin_arm64")),
                release.file(release.packageName("darwin_arm64")).length + 1);
        upload(generatePAT(MANAGER), provider.getName(), "3.0.0", release.packageName("darwin_arm64"), tampered)
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("checksum_mismatch"))
                .body("errors[0].detail", containsString(TestRelease.sha256(release.file(release.packageName("darwin_arm64")))));
        upload(generatePAT(MANAGER), provider.getName(), "3.0.0", release.packageName("windows_amd64"),
                TestRelease.zip("terraform-provider-" + provider.getName() + "_v3.0.0.exe", "w"))
                .statusCode(HttpStatus.UNPROCESSABLE_CONTENT.value())
                .body("errors[0].code", equalTo("not_in_checksums"));

        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "3.0.0").orElseThrow();
        assertThat(implementationRepository.findAllByVersionId(version.getId())).isEmpty();
        assertThat(stored(provider, version.getId().toString(), release.packageName("darwin_arm64"))).doesNotExist();
    }

    @Test
    void declaredSizeOverTheLimitIsRefusedBeforeReading() {
        Provider provider = hostedProvider();
        byte[] big = new byte[1024 * 1024 + 1];
        upload(generatePAT(MANAGER), provider.getName(), "1.0.0", "terraform-provider-" + provider.getName() + "_1.0.0_SHA256SUMS", big)
                .statusCode(HttpStatus.CONTENT_TOO_LARGE.value())
                .body("errors[0].code", equalTo("file_too_large"))
                .body("errors[0].detail", containsString("1 MiB"));
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }

    @Test
    void bodyThatEndsEarlyIsRefusedAndNothingIsStored() throws Exception {
        Provider provider = hostedProvider();
        String path = fileUrl(provider.getName(), "1.0.0", "terraform-provider-" + provider.getName() + "_1.0.0_SHA256SUMS");
        String response;
        try (Socket socket = new Socket("localhost", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("PUT " + path + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + generatePAT(MANAGER)
                    + "\r\nContent-Type: application/octet-stream\r\nContent-Length: 1000\r\nConnection: close\r\n\r\n"
                    + "a".repeat(64)).getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.shutdownOutput();
            InputStream in = socket.getInputStream();
            response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // The publish service refuses it as incomplete_upload; after a failed read Tomcat answers through its error
        // page, so only the status reaches the client (which has usually gone by then anyway).
        assertThat(response).startsWith("HTTP/1.1 400");
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }

    @Test
    void emptyWarningsWhenNothingToSay() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "4.0.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value()).body("data.warnings", empty());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value()).body("data.warnings", empty());
        jsonApi(generatePAT(VIEWER), "GET", providerPath(provider) + "/version", null)
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.verified", hasItem(true));
    }
}
