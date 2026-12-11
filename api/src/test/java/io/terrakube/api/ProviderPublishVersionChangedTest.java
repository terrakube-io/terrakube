package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.ProviderDocumentationService;
import io.terrakube.api.plugin.provider.publish.ProviderPublishException;
import io.terrakube.api.plugin.provider.publish.ProviderPublishService;
import io.terrakube.api.plugin.provider.publish.ReleaseFileName;
import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A version removed or deleted while a package or documentation archive is being received: the request is checked
 * again under the version lock and refused with a publish error, never a server error, and nothing is recorded.
 */
class ProviderPublishVersionChangedTest extends ProviderPublishTestBase {

    private static final String VERSION = "1.0.0";
    private static final String PLATFORM = "linux_amd64";

    @Autowired
    ProviderPublishService publishService;

    @Autowired
    ProviderDocumentationService documentationService;

    /** The content, running {@code atEnd} once the service has read all of it: after its first check of the version. */
    private static InputStream body(byte[] content, Runnable atEnd) {
        return new SequenceInputStream(new ByteArrayInputStream(content), new InputStream() {
            private boolean ended;

            @Override
            public int read() {
                if (!ended) {
                    ended = true;
                    atEnd.run();
                }
                return -1;
            }
        });
    }

    private void remove(UUID versionId) {
        Version version = versionRepository.findById(versionId).orElseThrow();
        version.setStatus(VersionStatus.removed);
        versionRepository.saveAndFlush(version);
    }

    private TestRelease verifiedRelease(Provider provider) {
        registeredSigner();
        TestRelease release = new TestRelease(provider.getName(), VERSION, signer, PLATFORM);
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        return release;
    }

    private ProviderPublishException publishPackage(Provider provider, TestRelease release, Runnable atEnd) {
        String name = release.packageName(PLATFORM);
        ReleaseFileName file = ReleaseFileName.parse(provider.getName(), VERSION, name);
        InputStream content = body(release.file(name), atEnd);
        ProviderPublishException refused = catchThrowableOfType(ProviderPublishException.class,
                () -> publishService.publish(provider, VERSION, file, content));
        assertThat(refused).as("the upload is refused").isNotNull();
        return refused;
    }

    @Test
    void packageOfAVersionRemovedDuringTheUploadIsRefused() {
        Provider provider = hostedProvider();
        TestRelease release = verifiedRelease(provider);
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), VERSION).orElseThrow();

        ProviderPublishException refused = publishPackage(provider, release, () -> remove(version.getId()));

        assertThat(refused.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getCode()).isEqualTo("version_removed");
        assertThat(implementationRepository.findAllByVersionId(version.getId())).isEmpty();
        assertThat(eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(),
                provider.getName())).extracting(ProviderPublishEvent::getAction)
                .containsExactly(ProviderPublishAction.version_verified);
    }

    @Test
    void packageOfAVersionDeletedDuringTheUploadIsRefusedAndLeavesNoFile() {
        Provider provider = hostedProvider();
        TestRelease release = verifiedRelease(provider);
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), VERSION).orElseThrow();

        ProviderPublishException refused = publishPackage(provider, release,
                () -> versionRepository.delete(versionRepository.findById(version.getId()).orElseThrow()));

        assertThat(refused.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getCode()).isEqualTo("checksums_required");
        assertThat(stored(provider, version.getId().toString(), release.packageName(PLATFORM))).doesNotExist();
        assertThat(stored(provider, version.getId().toString(), release.checksumsName()).getParent()).doesNotExist();
    }

    @Test
    void documentationOfAVersionRemovedOrDeletedDuringTheUploadIsRefused() {
        Provider provider = hostedProvider();
        Version removed = version(provider, VERSION);
        Version deleted = version(provider, "2.0.0");
        byte[] archive = TestRelease.zip("index.md", "# Overview\n");

        assertThatThrownBy(() -> documentationService.publish(provider, VERSION,
                body(archive, () -> remove(removed.getId()))))
                .isInstanceOfSatisfying(ProviderPublishException.class, refused -> {
                    assertThat(refused.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(refused.getCode()).isEqualTo("version_removed");
                });
        assertThat(versionRepository.findById(removed.getId()).orElseThrow().getDocumentation()).isNull();

        assertThatThrownBy(() -> documentationService.publish(provider, "2.0.0",
                body(archive, () -> versionRepository.delete(versionRepository.findById(deleted.getId()).orElseThrow()))))
                .isInstanceOfSatisfying(ProviderPublishException.class, refused -> {
                    assertThat(refused.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(refused.getCode()).isEqualTo("version_not_found");
                });
    }
}
