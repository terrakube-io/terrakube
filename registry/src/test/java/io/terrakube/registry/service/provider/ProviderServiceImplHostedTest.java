package io.terrakube.registry.service.provider;

import io.terrakube.registry.controller.model.provider.FileDTO;
import io.terrakube.registry.controller.model.provider.PlatformDTO;
import io.terrakube.registry.controller.model.provider.VersionDTO;
import io.terrakube.registry.service.provider.RegistryProviderClient.Connection;
import io.terrakube.registry.service.provider.RegistryProviderClient.Edge;
import io.terrakube.registry.service.provider.RegistryProviderClient.Implementation;
import io.terrakube.registry.service.provider.RegistryProviderClient.Organization;
import io.terrakube.registry.service.provider.RegistryProviderClient.PageInfo;
import io.terrakube.registry.service.provider.RegistryProviderClient.Provider;
import io.terrakube.registry.service.provider.RegistryProviderClient.Query;
import io.terrakube.registry.service.provider.RegistryProviderClient.SearchData;
import io.terrakube.registry.service.provider.RegistryProviderClient.SearchResponse;
import io.terrakube.registry.service.provider.RegistryProviderClient.SigningKey;
import io.terrakube.registry.service.provider.RegistryProviderClient.Version;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderServiceImplHostedTest {

    private static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String PROVIDER_ID = "ccde2641-b998-4ffe-8a67-bd434ba4b00a";
    private static final String VERSION_ID = "76a3f378-895f-45f1-85f1-37d9a360f311";
    private static final String PACKAGE = "terraform-provider-internal_1.0.0_linux_amd64.zip";
    private static final SigningKey KEY = new SigningKey("5c1e7f3a-0000-4000-8000-000000000001", "51852D87348FFC4C",
            "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\n-----END PGP PUBLIC KEY BLOCK-----");

    private RegistryProviderClient client;
    private ProviderServiceImpl providerService;

    @BeforeEach
    void setUp() {
        client = mock(RegistryProviderClient.class);
        providerService = new ProviderServiceImpl();
        providerService.registryProviderClient = client;
    }

    @Test
    void hostedVersionIsListedOnlyWhenVerifiedWithAPlatformAndNotRemoved() {
        respond(provider(true,
                version("1.0.0", "active", true, KEY, linuxAmd64()),
                version("1.1.0", "active", false, KEY, linuxAmd64()),
                version("1.2.0", "active", true, KEY),
                version("1.3.0", "removed", true, KEY, linuxAmd64()),
                version("1.3.1", "active", true, null, linuxAmd64()),
                version("1.4.0", "deprecated", true, KEY, linuxAmd64(), darwinArm64())));

        List<VersionDTO> versions = providerService.getAvailableVersions("simple", "internal");

        assertThat(versions).extracting(VersionDTO::getVersion).containsExactly("1.0.0", "1.4.0");
        assertThat(versions.get(1).getPlatforms()).extracting(PlatformDTO::getOs, PlatformDTO::getArch)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("linux", "amd64"),
                        org.assertj.core.groups.Tuple.tuple("darwin", "arm64"));
        assertThat(versions.get(0).getProtocols()).containsExactly("5.0", "6.0");
    }

    @Test
    void importedVersionsAndWarningsOnlyIncludePlatformsWithKeys() {
        Version empty = version("3.0.2", "deprecated", false, null);
        Version noKey = new Version(VERSION_ID, "3.0.3", "5.0", "deprecated", false, connection(),
                connection(darwinArm64()), connection(darwinArm64()));
        Version partial = new Version(VERSION_ID, "3.0.4", "5.0", "deprecated", false, connection(),
                connection(linuxAmd64(), darwinArm64()), connection(darwinArm64()));
        respond(imported(version("3.0.1", "active", false, null, linuxAmd64(), darwinArm64()),
                empty, noKey, partial, version("3.0.5", "removed", false, null, linuxAmd64())));

        List<VersionDTO> listed = providerService.getAvailableVersions("simple", "random");
        assertThat(listed).extracting(VersionDTO::getVersion).containsExactly("3.0.1", "3.0.4");
        assertThat(listed.get(0).getPlatforms()).hasSize(2);
        assertThat(listed.get(1).getPlatforms()).extracting(PlatformDTO::getOs).containsExactly("linux");

        respond(imported(empty, noKey, partial));
        assertThat(providerService.getWarnings("simple", "random"))
                .containsExactly("Version 3.0.4 of simple/random is deprecated. See the private registry for details.");
    }

    @Test
    void importDownloadsNeedAPackageWithAPublicKey() {
        respond(imported(version("3.0.2", "active", false, null)));
        assertThat(providerService.getFileInformation("simple", "random", "3.0.2", "linux", "amd64").getFilename()).isNull();
        for (String armor : new String[]{null, "", "  "}) {
            respond(imported(version("3.0.2", "active", false, null, upstream(armor))));
            FileDTO file = providerService.getFileInformation("simple", "random", "3.0.2", "linux", "amd64");
            assertThat(file.getDownload_url()).isNull();
            assertThat(file.getFilename()).isNull();
        }
        respond(imported(version("3.0.2", "active", false, null, upstream("public key"))));
        assertThat(providerService.getFileInformation("simple", "random", "3.0.2", "linux", "amd64").getFilename())
                .isEqualTo(PACKAGE);
    }

    @Test
    void pagesAdvanceEvenWhenEveryVersionOnTheFirstPageIsIncomplete() {
        SearchResponse first = page(new PageInfo(true, "2", 3), version("1.0.0", "deprecated", false, null),
                version("1.1.0", "deprecated", false, null));
        SearchResponse last = page(new PageInfo(false, "3", 3), version("1.2.0", "deprecated", false, null, linuxAmd64()));
        when(client.search(any())).thenReturn(first, last, first, last);

        assertThat(providerService.getAvailableVersions("simple", "random"))
                .extracting(VersionDTO::getVersion).containsExactly("1.2.0");
        assertThat(providerService.getWarnings("simple", "random"))
                .containsExactly("Version 1.2.0 of simple/random is deprecated. See the private registry for details.");
        ArgumentCaptor<Query> requests = ArgumentCaptor.forClass(Query.class);
        verify(client, times(4)).search(requests.capture());
        assertThat(requests.getAllValues()).extracting(q -> q.variables().get("after")).containsExactly("0", "2", "0", "2");
    }

    @Test
    void removingAnEarlierReleaseDoesNotCacheASkippedVersion() {
        // Removing 1.0.0 shifts 1.2.0 before the second request's offset of 2.
        when(client.search(any())).thenReturn(
                page(new PageInfo(true, "2", 4), version("1.0.0", "active", false, null, linuxAmd64()),
                        version("1.1.0", "active", false, null, linuxAmd64())),
                page(new PageInfo(false, "3", 3), version("1.3.0", "active", false, null, linuxAmd64())));

        assertThatThrownBy(() -> providerService.getAvailableVersions("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).search(any());
    }

    @Test
    void aChangedTotalOnAnIntermediateWarningsPageStopsPagination() {
        when(client.search(any())).thenReturn(
                page(new PageInfo(true, "1", 3), version("1.0.0", "deprecated", false, null, linuxAmd64())),
                page(new PageInfo(true, "2", 4), version("1.1.0", "deprecated", false, null, linuxAmd64())));

        assertThatThrownBy(() -> providerService.getWarnings("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).search(any());
    }

    @Test
    void aShortFinalPageDoesNotCacheAPartialList() {
        when(client.search(any())).thenReturn(
                page(new PageInfo(true, "1", 3), version("1.0.0", "active", false, null, linuxAmd64())),
                page(new PageInfo(false, "2", 3), version("1.1.0", "active", false, null, linuxAmd64())));

        assertThatThrownBy(() -> providerService.getAvailableVersions("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void repeatedPagesFailInsteadOfLoopingOrCachingAPartialList() {
        when(client.search(any())).thenReturn(page(new PageInfo(true, "1", 2),
                version("1.0.0", "active", false, null, linuxAmd64())));

        assertThatThrownBy(() -> providerService.getAvailableVersions("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).search(any());
    }

    @Test
    void nonAdvancingCursorFailsBeforeRequestingTheSamePage() {
        when(client.search(any())).thenReturn(page(new PageInfo(true, "0", 2),
                version("1.0.0", "deprecated", false, null, linuxAmd64())));

        assertThatThrownBy(() -> providerService.getWarnings("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
        verify(client).search(any());
    }

    @Test
    void aMissingSecondPageDoesNotCacheAPartialList() {
        when(client.search(any())).thenReturn(
                page(new PageInfo(true, "1", 2), version("1.0.0", "active", false, null, linuxAmd64())),
                new SearchResponse(new SearchData(connection())));

        assertThatThrownBy(() -> providerService.getAvailableVersions("simple", "random"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void manualProviderListsEveryVersionAsBefore() {
        respond(provider(false,
                version("3.0.1", "active", false, null, linuxAmd64()),
                version("3.0.2", "active", false, null)));

        assertThat(providerService.getAvailableVersions("simple", "random"))
                .extracting(VersionDTO::getVersion).containsExactly("3.0.1", "3.0.2");
        respond(provider(false, version("3.0.1", "active", false, null, upstream(null))));
        assertThat(providerService.getFileInformation("simple", "random", "3.0.1", "linux", "amd64").getFilename())
                .isEqualTo(PACKAGE);
    }

    @Test
    void hostedFileInformationCarriesNamesIdsAndSigningKeyButNoUrls() {
        respond(provider(true, version("1.0.0", "active", true, KEY, linuxAmd64())));

        FileDTO file = providerService.getFileInformation("simple", "internal", "1.0.0", "linux", "amd64");

        assertThat(file.isHosted()).isTrue();
        assertThat(file.getFilename()).isEqualTo(PACKAGE);
        assertThat(file.getShasum()).isEqualTo("41ab");
        assertThat(file.getOs()).isEqualTo("linux");
        assertThat(file.getArch()).isEqualTo("amd64");
        assertThat(file.getProtocols()).containsExactly("5.0", "6.0");
        assertThat(file.getOrganizationId()).isEqualTo(ORG_ID);
        assertThat(file.getProviderId()).isEqualTo(PROVIDER_ID);
        assertThat(file.getVersionId()).isEqualTo(VERSION_ID);
        assertThat(file.getShasumsFilename()).isEqualTo("terraform-provider-internal_1.0.0_SHA256SUMS");
        assertThat(file.getSigning_keys().getGpg_public_keys()).singleElement().satisfies(key -> {
            assertThat(key.getKey_id()).isEqualTo("51852D87348FFC4C");
            assertThat(key.getAscii_armor()).startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----");
        });
        // The cached value must never carry a URL (and so never a ticket): the controller adds them per request.
        assertThat(file.getDownload_url()).isNull();
        assertThat(file.getShasums_url()).isNull();
        assertThat(file.getShasums_signature_url()).isNull();
    }

    @Test
    void hostedFileOfAnUnlistedVersionIsNotOffered() {
        respond(provider(true, version("1.0.0", "active", false, KEY, linuxAmd64())));
        assertThat(providerService.getFileInformation("simple", "internal", "1.0.0", "linux", "amd64").getFilename()).isNull();

        respond(provider(true, version("1.0.0", "removed", true, KEY, linuxAmd64())));
        assertThat(providerService.getFileInformation("simple", "internal", "1.0.0", "linux", "amd64").getFilename()).isNull();

        respond(provider(true, version("1.0.0", "active", true, KEY)));
        assertThat(providerService.getFileInformation("simple", "internal", "1.0.0", "linux", "amd64").getFilename()).isNull();

        // Without a signing key the CLIs cannot check the release, so it is not offered either.
        respond(provider(true, version("1.0.0", "active", true, null, linuxAmd64())));
        assertThat(providerService.getFileInformation("simple", "internal", "1.0.0", "linux", "amd64").getFilename()).isNull();
    }

    @Test
    void deprecatedHostedVersionIsListedAndWarnedAbout() {
        respond(provider(true, version("1.4.0", "deprecated", true, KEY, linuxAmd64())));

        assertThat(providerService.getAvailableVersions("simple", "internal"))
                .extracting(VersionDTO::getVersion).containsExactly("1.4.0");
        assertThat(providerService.getFileInformation("simple", "internal", "1.4.0", "linux", "amd64").getFilename())
                .isEqualTo(PACKAGE);
        assertThat(providerService.getWarnings("simple", "internal"))
                .containsExactly("Version 1.4.0 of simple/internal is deprecated. See the private registry for details.");
    }

    @Test
    void deprecatedHostedVersionThatIsNotListedIsNotWarnedAbout() {
        respond(provider(true,
                version("1.4.0", "deprecated", false, KEY, linuxAmd64()),
                version("1.4.1", "deprecated", true, null, linuxAmd64()),
                version("1.5.0", "deprecated", true, KEY)));

        assertThat(providerService.getWarnings("simple", "internal")).isEmpty();
    }

    @Test
    void fileInformationOfAProviderThatIsNotHostedIsCopiedFromTheRow() {
        Implementation row = new Implementation("8c7fd5f4-d43f-4395-9b92-89c1dbcf6927", "linux", "amd64",
                "terraform-provider-random_3.0.1_linux_amd64.zip",
                "https://releases.example.com/random.zip", "https://releases.example.com/SHA256SUMS",
                "https://releases.example.com/SHA256SUMS.sig", "e385", "34365D9472D7468F", "armor", "5.0", "HashiCorp",
                "https://www.hashicorp.com/security.html", null);
        respond(provider(false, version("3.0.1", "active", false, null, row)));

        FileDTO file = providerService.getFileInformation("simple", "random", "3.0.1", "linux", "amd64");

        assertThat(file.isHosted()).isFalse();
        assertThat(file.getFilename()).isEqualTo("terraform-provider-random_3.0.1_linux_amd64.zip");
        assertThat(file.getDownload_url()).isEqualTo("https://releases.example.com/random.zip");
        assertThat(file.getShasums_url()).isEqualTo("https://releases.example.com/SHA256SUMS");
        assertThat(file.getShasums_signature_url()).isEqualTo("https://releases.example.com/SHA256SUMS.sig");
        assertThat(file.getSigning_keys().getGpg_public_keys()).singleElement().satisfies(key -> {
            assertThat(key.getKey_id()).isEqualTo("34365D9472D7468F");
            assertThat(key.getTrust_signature()).isEqualTo("5.0");
            assertThat(key.getSource()).isEqualTo("HashiCorp");
        });
    }

    // A GraphQL error has no data; failing keeps the empty answer out of the 60 s cache.
    @Test
    void responseWithoutDataFails() {
        when(client.search(any())).thenReturn(new SearchResponse(null));

        assertThatThrownBy(() -> providerService.getAvailableVersions("simple", "internal"))
                .isInstanceOf(IllegalStateException.class);
    }

    private void respond(Provider provider) {
        Organization organization = new Organization(ORG_ID, "simple", connection(provider));
        when(client.search(any())).thenReturn(new SearchResponse(new SearchData(connection(organization))));
    }

    private static SearchResponse page(PageInfo page, Version... versions) {
        Provider provider = new Provider(PROVIDER_ID, "random", false, true, new Connection<>(connection(versions).edges(), page));
        Organization organization = new Organization(ORG_ID, "simple", connection(provider));
        return new SearchResponse(new SearchData(connection(organization)));
    }

    private static Provider imported(Version... versions) {
        return new Provider(PROVIDER_ID, "random", false, true, connection(versions));
    }

    private static Implementation upstream(String armor) {
        return new Implementation("platform", "linux", "amd64", PACKAGE, "https://example.com/random.zip",
                "https://example.com/sums", "https://example.com/sums.sig", "41ab", "ABCD", armor, null, null, null, null);
    }

    private static Provider provider(boolean hosted, Version... versions) {
        return new Provider(PROVIDER_ID, hosted ? "internal" : "random", hosted, false, connection(versions));
    }

    private static Version version(String number, String status, boolean verified, SigningKey key,
            Implementation... implementations) {
        return new Version(VERSION_ID, number, "5.0,6.0", status, verified,
                key == null ? connection() : connection(key), connection(implementations), connection());
    }

    private static Implementation linuxAmd64() {
        return new Implementation("8c7fd5f4-d43f-4395-9b92-89c1dbcf6927", "linux", "amd64", PACKAGE,
                null, null, null, "41ab", null, null, null, null, null, 1024L);
    }

    private static Implementation darwinArm64() {
        return new Implementation("9c7fd5f4-d43f-4395-9b92-89c1dbcf6927", "darwin", "arm64",
                "terraform-provider-internal_1.0.0_darwin_arm64.zip", null, null, null, "52bc", null, null, null, null,
                null, 2048L);
    }

    @SafeVarargs
    private static <T> Connection<T> connection(T... nodes) {
        return new Connection<>(Arrays.stream(nodes).map(Edge::new).toList(), null);
    }
}
