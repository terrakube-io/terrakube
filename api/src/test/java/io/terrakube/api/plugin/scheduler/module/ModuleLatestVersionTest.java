package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ModuleLatestVersionTest {

    private static final UUID MODULE_ID = UUID.fromString("d5513d4b-9a09-4e3b-8d1e-4cb2f28f8a83");

    private final ModuleRepository moduleRepository = mock(ModuleRepository.class);
    private final ModuleVersionRepository moduleVersionRepository = mock(ModuleVersionRepository.class);
    private final ModuleLatestVersion moduleLatestVersion =
            new ModuleLatestVersion(moduleRepository, moduleVersionRepository);

    @Test
    void writesTheNewestServedVersionFromThePreloadedList() {
        Module module = module("1.0.0");

        moduleLatestVersion.recalculate(module,
                List.of(version("1.0.0", VersionStatus.active), version("1.2.0", VersionStatus.deprecated),
                        version("2.0.0", VersionStatus.removed)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.2.0");
        verify(moduleRepository, never()).save(any());
        verifyNoInteractions(moduleVersionRepository);
    }

    @Test
    void ignoresCoreComponentsBeyondTheSemverParserLimit() {
        moduleLatestVersion.recalculate(module(null), List.of(
                version("2147483648.1.1", VersionStatus.active),
                version("2147483647.2147483648.1", VersionStatus.active),
                version("2147483647.2147483647.2147483648", VersionStatus.active),
                version("2147483647.2147483647.2147483647", VersionStatus.active)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "2147483647.2147483647.2147483647");
    }

    @Test
    void skipsTheWriteWhenTheLatestVersionIsUnchanged() {
        Module module = module("1.2.0");

        moduleLatestVersion.recalculate(module,
                List.of(version("1.0.0", VersionStatus.active), version("1.2.0", VersionStatus.active)));

        verifyNoInteractions(moduleRepository);
    }

    @Test
    void marksAModuleWithoutServedVersionsAsPending() {
        Module module = module(null);

        moduleLatestVersion.recalculate(module, List.of(version("1.0.0", VersionStatus.removed)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "Version pending");
        verify(moduleRepository, never()).save(any());
    }

    @Test
    void keepsStableAsTheDefaultWhenAFeatureBranchHasANewerBaseVersion() {
        moduleLatestVersion.recalculate(module("2.0.0-preview.pr42.g7a153fe"),
                List.of(version("2.0.0-preview.pr42.g7a153fe", VersionStatus.active),
                        version("1.9.0", VersionStatus.active), version("1.10.0", VersionStatus.active),
                        version("3.0.0", VersionStatus.removed)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.10.0");
    }

    @Test
    void ignoresPreviewsThatFollowAnUnchangedStableRelease() {
        moduleLatestVersion.recalculate(module("1.4.0"),
                List.of(version("1.4.0", VersionStatus.active), version("1.5.0-rc.1", VersionStatus.active)));

        verifyNoInteractions(moduleRepository);
    }

    @Test
    void fallsBackToNewestServedPrereleaseWhenThereIsNoStableRelease() {
        moduleLatestVersion.recalculate(module(null),
                List.of(version("1.0.0-rc.2", VersionStatus.active), version("1.0.0-rc.10", VersionStatus.active),
                        version("2.0.0", VersionStatus.removed), version("main", VersionStatus.active)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.0.0-rc.10");
    }

    @Test
    void usesTheSmallestOriginalSpellingWhenPrecedenceIsEqual() {
        moduleLatestVersion.recalculate(module(null),
                List.of(version("1.0.0+build-b", VersionStatus.active), version("1.0.0+build-a", VersionStatus.active),
                        version("2.0.0-beta.1", VersionStatus.active)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.0.0+build-a");
    }

    @Test
    void prefersTheUnadornedSpellingAndBreaksPrereleaseTiesInTheSameOrder() {
        moduleLatestVersion.recalculate(module(null),
                List.of(version("v1.0.0", VersionStatus.active), version("1.0.0+build-a", VersionStatus.active),
                        version("1.0.0", VersionStatus.active)));
        moduleLatestVersion.recalculate(module(null),
                List.of(version("2.0.0-rc.2+b", VersionStatus.active), version("2.0.0-rc.2+a", VersionStatus.active),
                        version("2.0.0-rc.1", VersionStatus.active)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.0.0");
        verify(moduleRepository).updateLatestVersion(MODULE_ID, "2.0.0-rc.2+a");
    }

    @Test
    void ignoresMalformedAndMissingVersionNumbers() {
        moduleLatestVersion.recalculate(module(null),
                List.of(version("branch/x", VersionStatus.active), version(null, VersionStatus.active),
                        version("1.0.1", VersionStatus.active)));

        verify(moduleRepository).updateLatestVersion(MODULE_ID, "1.0.1");
    }

    private static Module module(String latestVersion) {
        Organization organization = new Organization();
        organization.setName("org");
        Module module = new Module();
        module.setId(MODULE_ID);
        module.setName("module");
        module.setOrganization(organization);
        module.setLatestVersion(latestVersion);
        return module;
    }

    private static ModuleVersion version(String version, VersionStatus status) {
        ModuleVersion moduleVersion = new ModuleVersion();
        moduleVersion.setVersion(version);
        moduleVersion.setStatus(status);
        return moduleVersion;
    }
}
