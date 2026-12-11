package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Deleting hosted rows deletes their files after the commit, and records who did it. */
class ProviderHostedStorageCleanupTest extends ProviderPublishTestBase {

    private Version publish(Provider provider, String number, String... platforms) throws Exception {
        registeredSigner();
        TestRelease release = new TestRelease(provider.getName(), number, signer, platforms);
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        for (String platform : platforms) {
            upload(release, release.packageName(platform)).statusCode(HttpStatus.CREATED.value());
        }
        return versionRepository.findByProviderIdAndVersionNumber(provider.getId(), number).orElseThrow();
    }

    private Path versionDirectory(Provider provider, Version version) {
        return stored(provider, version.getId().toString(), "x").getParent();
    }

    private List<ProviderPublishAction> events(Provider provider) {
        return eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(), provider.getName())
                .stream().map(event -> event.getAction()).toList();
    }

    @Test
    void deletingAVersionDeletesItsFilesAfterTheCommit() throws Exception {
        Provider provider = hostedProvider();
        Version deleted = publish(provider, "1.0.0", "linux_amd64");
        Version kept = publish(provider, "1.1.0", "linux_amd64");
        assertThat(versionDirectory(provider, deleted)).isDirectory();

        jsonApi(generatePAT(MANAGER), "DELETE", versionPath(deleted), null).statusCode(HttpStatus.NO_CONTENT.value());

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(versionDirectory(provider, deleted)).doesNotExist());
        assertThat(versionDirectory(provider, kept)).isDirectory();
        assertThat(events(provider)).endsWith(ProviderPublishAction.version_deleted);
    }

    @Test
    void deletingAProviderDeletesAllItsFiles() throws Exception {
        Provider provider = hostedProvider();
        Version version = publish(provider, "1.0.0", "linux_amd64", "darwin_arm64");
        Path providerDirectory = versionDirectory(provider, version).getParent();

        jsonApi(generatePAT(MANAGER), "DELETE", providerPath(provider), null).statusCode(HttpStatus.NO_CONTENT.value());

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(providerDirectory).doesNotExist());
        assertThat(providerRepository.findById(provider.getId())).isEmpty();
        // The events stay after the provider is gone.
        assertThat(events(provider)).endsWith(ProviderPublishAction.provider_deleted);
    }

    @Test
    void deletingAPlatformKeepsItsFile() throws Exception {
        Provider provider = hostedProvider();
        Version version = publish(provider, "1.0.0", "linux_amd64", "darwin_arm64");
        Implementation platform = implementationRepository.findByVersionIdAndOsAndArch(version.getId(), "linux", "amd64").orElseThrow();
        Path file = stored(provider, version.getId().toString(), platform.getFilename());

        jsonApi(generatePAT(MANAGER), "DELETE", platformPath(platform), null).statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(implementationRepository.findById(platform.getId())).isEmpty();
        assertThat(events(provider)).endsWith(ProviderPublishAction.platform_deleted);
        // Nothing is scheduled to delete it: the file is still there a while later.
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(file).exists());
    }

    @Test
    void deletingAProviderThatIsNotHostedRecordsNothing() {
        Provider provider = provider(false);
        version(provider, "1.0.0");
        jsonApi(generatePAT(MANAGER), "DELETE", providerPath(provider), null).statusCode(HttpStatus.NO_CONTENT.value());
        assertThat(providerRepository.findById(provider.getId())).isEmpty();
        assertThat(events(provider)).isEmpty();
    }
}
