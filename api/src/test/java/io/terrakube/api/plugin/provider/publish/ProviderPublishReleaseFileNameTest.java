package io.terrakube.api.plugin.provider.publish;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderPublishReleaseFileNameTest {

    @Test
    void standardNamesMapToTheirRole() {
        assertThat(ReleaseFileName.parse("internal", "1.0.0", "terraform-provider-internal_1.0.0_SHA256SUMS").role())
                .isEqualTo(ReleaseFileName.Role.CHECKSUMS);
        assertThat(ReleaseFileName.parse("internal", "1.0.0", "terraform-provider-internal_1.0.0_SHA256SUMS.sig").role())
                .isEqualTo(ReleaseFileName.Role.SIGNATURE);
        assertThat(ReleaseFileName.parse("internal", "1.0.0", "terraform-provider-internal_1.0.0_manifest.json").role())
                .isEqualTo(ReleaseFileName.Role.MANIFEST);
        ReleaseFileName pkg = ReleaseFileName.parse("my-cloud", "2.1.0-rc.1+build.5",
                "terraform-provider-my-cloud_2.1.0-rc.1+build.5_linux_amd64.zip");
        assertThat(pkg.role()).isEqualTo(ReleaseFileName.Role.PACKAGE);
        assertThat(pkg.os()).isEqualTo("linux");
        assertThat(pkg.arch()).isEqualTo("amd64");
        assertThat(ReleaseFileName.packageName("my-cloud", "2.1.0-rc.1+build.5", "linux", "amd64")).isEqualTo(pkg.fileName());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "terraform-provider-other_1.0.0_linux_amd64.zip",
            "terraform-provider-internal_1.0.1_linux_amd64.zip",
            "terraform-provider-internal_1.0.0_linux_amd64.tar.gz",
            "terraform-provider-internal_1.0.0_SHA256SUMS.asc",
            "../terraform-provider-internal_1.0.0_SHA256SUMS",
            "terraform-provider-internal_1.0.0_linux_amd64.zip/../x",
            "terraform-provider-internal_1.0.0_Linux_AMD64.zip",
            "README.md",
            ""})
    void otherNamesAreRefused(String fileName) {
        assertThatThrownBy(() -> ReleaseFileName.parse("internal", "1.0.0", fileName))
                .isInstanceOf(ProviderPublishException.class)
                .satisfies(e -> {
                    ProviderPublishException p = (ProviderPublishException) e;
                    assertThat(p.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(p.getCode()).isEqualTo("unexpected_file_name");
                    assertThat(p.getMessage()).contains("terraform-provider-internal_1.0.0_SHA256SUMS");
                });
    }

    @Test
    void unknownPlatformIsRefusedWithTheKnownLists() {
        assertThatThrownBy(() -> ReleaseFileName.parse("internal", "1.0.0", "terraform-provider-internal_1.0.0_beos_m68k.zip"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("beos_m68k is not a known platform")
                .hasMessageContaining("linux")
                .extracting("code").isEqualTo("unknown_platform");
    }

    @Test
    void knownPlatformListsMatchResearchD15() {
        assertThat(ReleaseFileName.OPERATING_SYSTEMS).containsExactlyInAnyOrder(
                "aix", "darwin", "dragonfly", "freebsd", "illumos", "linux", "netbsd", "openbsd", "solaris", "windows");
        assertThat(ReleaseFileName.ARCHITECTURES).containsExactlyInAnyOrder(
                "386", "amd64", "arm", "arm64", "loong64", "mips", "mips64", "mips64le", "mipsle", "ppc64", "ppc64le",
                "riscv64", "s390x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0.0", "0.0.1", "10.20.30", "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0+20130313144700", "1.0.0-beta+exp.sha.5114f85",
            "1.0.0-0", "1.0.0-0a.1", "1.0.0-x.7.z.92", "1.0.0-rc.1+build.01"})
    void semanticVersionsAreValid(String version) {
        assertThat(ReleaseFileName.isValidVersion(version)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1.0.0", "1.0", "1", "01.0.0", "1.0.0-", "1.0.0+", "1.0.0_1", "1.0.0/..", "latest", "",
            "1.0.0-01", "1.0.0-rc.01", "1.0.0-rc..1", "1.0.0-rc.1.", "1.0.0+build..1"})
    void otherVersionsAreInvalid(String version) {
        assertThat(ReleaseFileName.isValidVersion(version)).isFalse();
        assertThat(ReleaseFileName.isValidVersion("1.0.0-" + "a".repeat(64))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"internal", "my-cloud", "a", "x9", "abcdefghijklmnopqrstuvwxyz012345"})
    void hostedNamesFollowTheRule(String name) {
        assertThat(ProviderNames.isValidHostedName(name)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Internal", "my_cloud", "-x", "x-", "abcdefghijklmnopqrstuvwxyz0123456", "a.b", "", " "})
    void otherNamesBreakTheRule(String name) {
        assertThat(ProviderNames.isValidHostedName(name)).isFalse();
    }
}
