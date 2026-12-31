package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.PgpTestKeys;
import io.terrakube.api.plugin.provider.publish.ProviderPublishException;
import io.terrakube.api.plugin.provider.publish.ProviderPublishService;
import io.terrakube.api.plugin.provider.publish.ReleaseFileName;
import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/** Publishing from a pipeline: a repeated or interrupted run completes the release without changing what is there. */
class ProviderPublishIdempotencyTest extends ProviderPublishTestBase {

    private static final String[] PLATFORMS = {"linux_amd64", "linux_arm64", "darwin_amd64", "darwin_arm64", "windows_amd64"};

    @MockitoSpyBean
    StorageTypeService storageTypeService;

    @Autowired
    ProviderPublishService publishService;

    private List<String> releaseOrder(TestRelease release) {
        List<String> order = new java.util.ArrayList<>(List.of(release.checksumsName(), release.signatureName(), release.manifestName()));
        for (String platform : PLATFORMS) {
            order.add(release.packageName(platform));
        }
        return order;
    }

    private List<ProviderPublishAction> events(Provider provider) {
        return eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(), provider.getName())
                .stream().map(event -> event.getAction()).toList();
    }

    @Test
    void interruptedRunIsCompletedAndRepeatedRunChangesNothing() {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.1.0", signer, PLATFORMS);
        List<String> order = releaseOrder(release);

        for (String file : order.subList(0, 6)) { // checksums, signature, manifest, three packages
            upload(release, file).statusCode(org.hamcrest.Matchers.anyOf(equalTo(201), equalTo(200)));
        }
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.1.0").orElseThrow();
        Map<String, java.util.UUID> rowsBefore = implementationRepository.findAllByVersionId(version.getId()).stream()
                .collect(Collectors.toMap(Implementation::getFilename, Implementation::getId));
        assertThat(rowsBefore).hasSize(3);

        for (String file : order) {
            boolean missing = file.endsWith("darwin_arm64.zip") || file.endsWith("windows_amd64.zip");
            upload(release, file).statusCode(missing ? HttpStatus.CREATED.value() : HttpStatus.OK.value())
                    .body("data.result", equalTo(missing ? "published" : "unchanged"));
        }
        List<Implementation> rows = implementationRepository.findAllByVersionId(version.getId());
        assertThat(rows).hasSize(5);
        rowsBefore.forEach((file, id) -> assertThat(rows).anySatisfy(row -> {
            assertThat(row.getFilename()).isEqualTo(file);
            assertThat(row.getId()).isEqualTo(id);
        }));
        assertThat(events(provider)).containsExactly(ProviderPublishAction.version_verified,
                ProviderPublishAction.platform_published, ProviderPublishAction.platform_published,
                ProviderPublishAction.platform_published, ProviderPublishAction.platform_published,
                ProviderPublishAction.platform_published);

        for (String file : order) {
            upload(release, file).statusCode(HttpStatus.OK.value()).body("data.result", equalTo("unchanged"));
        }
        assertThat(events(provider)).hasSize(6);
    }

    @Test
    void missingRowOrMissingObjectIsWrittenAgain() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.2.0", signer, "linux_amd64", "darwin_arm64");
        for (String file : List.of(release.checksumsName(), release.signatureName(), release.packageName("linux_amd64"),
                release.packageName("darwin_arm64"))) {
            upload(release, file).statusCode(HttpStatus.CREATED.value());
        }
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.2.0").orElseThrow();

        implementationRepository.delete(implementationRepository.findByVersionIdAndOsAndArch(version.getId(), "linux", "amd64").orElseThrow());
        upload(release, release.packageName("linux_amd64")).statusCode(HttpStatus.CREATED.value())
                .body("data.result", equalTo("published"));
        assertThat(implementationRepository.findByVersionIdAndOsAndArch(version.getId(), "linux", "amd64")).isPresent();

        Path object = stored(provider, version.getId().toString(), release.packageName("darwin_arm64"));
        Files.delete(object);
        Path checksums = stored(provider, version.getId().toString(), release.checksumsName());
        Files.delete(checksums);
        upload(release, release.packageName("darwin_arm64")).statusCode(HttpStatus.CREATED.value());
        assertThat(object).hasBinaryContent(release.file(release.packageName("darwin_arm64")));
        assertThat(checksums).hasBinaryContent(release.file(release.checksumsName()));
    }

    @Test
    void differentChecksumsOrSignatureIsRefused() {
        registeredSigner();
        PgpTestKeys second = PgpTestKeys.rsa("Second <second@simple.example>");
        register(second);
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.3.0", signer, "linux_amd64");
        TestRelease other = new TestRelease(provider.getName(), "1.3.0", signer, "linux_amd64", "darwin_arm64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());

        upload(other, other.checksumsName()).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("version_exists"))
                .body("errors[0].meta.file", equalTo(other.checksumsName()))
                .body("errors[0].detail", equalTo("Version 1.3.0 already exists with a different checksums file. "
                        + "Retry with the original file or publish changes under a new version."));
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        upload(generatePAT(MANAGER), provider.getName(), "1.3.0", release.signatureName(),
                second.sign(release.file(release.checksumsName())))
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("version_exists"))
                .body("errors[0].meta.file", equalTo(release.signatureName()))
                .body("errors[0].detail", equalTo("Version 1.3.0 already exists with a different signature. "
                        + "Retry with the original file or publish changes under a new version."));
        assertThat(versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.3.0").orElseThrow()
                .getSigningKey().getKeyId()).isEqualTo(signer.keyId());
    }

    @Test
    void removedVersionRefusesUploadsAndDeletedVersionCanBePublishedAgain() {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.4.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.4.0").orElseThrow();
        version.setStatus(VersionStatus.removed);
        versionRepository.saveAndFlush(version);

        upload(release, release.signatureName()).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("version_removed"))
                .body("errors[0].meta.file", equalTo(release.signatureName()))
                .body("errors[0].detail", equalTo("Version 1.4.0 is removed. Restore it to retry the original files. "
                        + "Publish changes under a new version."));
        upload(release, release.checksumsName()).statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].code", equalTo("version_removed"));

        versionRepository.delete(versionRepository.findById(version.getId()).orElseThrow());
        TestRelease rebuilt = new TestRelease(provider.getName(), "1.4.0", signer, "linux_amd64", "darwin_arm64");
        upload(rebuilt, rebuilt.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(rebuilt, rebuilt.signatureName()).statusCode(HttpStatus.CREATED.value());
        upload(rebuilt, rebuilt.packageName("linux_amd64")).statusCode(HttpStatus.CREATED.value());
        Version republished = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.4.0").orElseThrow();
        assertThat(republished.getId()).isNotEqualTo(version.getId());
        assertThat(stored(provider, republished.getId().toString(), rebuilt.packageName("linux_amd64")))
                .hasBinaryContent(rebuilt.file(rebuilt.packageName("linux_amd64")));
    }

    @Test
    void matchingBytesFollowedByAReadErrorAreNotPublishedAndCanBeRetried() {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.6.0-preview.42", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        String name = release.packageName("linux_amd64");
        ReleaseFileName file = ReleaseFileName.parse(provider.getName(), release.version, name);
        InputStream interrupted = new SequenceInputStream(new ByteArrayInputStream(release.file(name)), new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection lost before EOF");
            }
        });

        assertThatThrownBy(() -> publishService.publish(provider, release.version, file, interrupted))
                .isInstanceOfSatisfying(ProviderPublishException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getCode()).isEqualTo("incomplete_upload");
                });
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), release.version).orElseThrow();
        assertThat(implementationRepository.findAllByVersionId(version.getId())).isEmpty();
        Path object = stored(provider, version.getId().toString(), name);
        assertThat(object).doesNotExist();

        upload(release, name).statusCode(HttpStatus.CREATED.value());
        assertThat(object).hasBinaryContent(release.file(name));
    }

    @Test
    void failedStorageWriteLeavesNothingAndCanBeRetried() {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.5.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());

        doThrow(new StorageUnavailableException("bucket unavailable", new RuntimeException()))
                .doCallRealMethod()
                .when(storageTypeService).writeRegistryObject(argThat(key -> key != null && key.endsWith(".zip")), any(), anyString());
        upload(release, release.packageName("linux_amd64"))
                .statusCode(HttpStatus.SERVICE_UNAVAILABLE.value())
                .header("Retry-After", "5")
                .body("errors[0].code", equalTo("storage_unavailable"));
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.5.0").orElseThrow();
        assertThat(implementationRepository.findAllByVersionId(version.getId())).isEmpty();
        assertThat(events(provider)).containsExactly(ProviderPublishAction.version_verified);

        upload(release, release.packageName("linux_amd64")).statusCode(HttpStatus.CREATED.value());
        assertThat(implementationRepository.findAllByVersionId(version.getId())).hasSize(1);
        doCallRealMethod().when(storageTypeService).writeRegistryObject(anyString(), any(), anyString());
    }
}
