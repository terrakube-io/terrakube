package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.semver4j.Semver;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** Prefer the newest served stable release. Keep preview-only modules usable until their first release. */
@Slf4j
@Component
@AllArgsConstructor
public class ModuleLatestVersion {

    private final ModuleRepository moduleRepository;
    private final ModuleVersionRepository moduleVersionRepository;

    public void recalculate(Module module) {
        recalculate(module, () -> moduleVersionRepository.findAllByModuleId(module.getId()));
    }

    /** Uses {@code versions} as the module's full version list, so a caller that already loaded it skips the query. */
    public void recalculate(Module module, List<ModuleVersion> versions) {
        recalculate(module, () -> versions);
    }

    private void recalculate(Module module, Supplier<List<ModuleVersion>> versions) {
        try {
            String latestVersion = newestServedVersion(versions.get());
            if (Objects.equals(latestVersion, module.getLatestVersion())) {
                return;
            }
            // A targeted UPDATE instead of an entity save: the module was loaded before this write, and
            // saving it would also write a field the API changed in between (e.g. description) back to
            // its older value. Not calling module.setLatestVersion(...) is intentional too, so a managed
            // Module is not dirtied and flushed back at transaction commit.
            log.info("Latest module {}/{} version {}", module.getOrganization().getName(), module.getName(), latestVersion);
            moduleRepository.updateLatestVersion(module.getId(), latestVersion);
        } catch (Exception e) {
            // Broad catch is intentional: a bad version string must not stop the refresh job or a version update.
            log.error("Failed to calculate latest module version {}/{}", module.getOrganization().getName(), module.getName(), e);
        }
    }

    private static String newestServedVersion(List<ModuleVersion> versions) {
        Selection selection = new Selection();
        for (ModuleVersion version : versions) {
            selection.accept(version.getVersion(), version.getStatus() == VersionStatus.removed);
        }
        return selection.latest();
    }

    // Shared with the offline upgrade. Only retain the best row, even when a module spans many
    // pages. Break equal SemVer precedence by the smallest original spelling, independent of
    // database collation and repository order. This matches the registry's install selector.
    static final class Selection {
        private Semver best;
        private String latest = "Version pending";

        void accept(String version, boolean removed) {
            if (removed || version == null) {
                return;
            }
            Semver candidate = Semver.parse(version);
            if (candidate != null && (best == null || preferred(candidate, version))) {
                best = candidate;
                latest = version;
            }
        }

        String latest() {
            return latest;
        }

        // The pending placeholder has no corresponding row in version history.
        String selectedVersion() {
            return best == null ? null : latest;
        }

        private boolean preferred(Semver candidate, String spelling) {
            boolean stable = candidate.getPreRelease().isEmpty();
            if (stable != best.getPreRelease().isEmpty()) {
                return stable;
            }
            int precedence = candidate.compareTo(best);
            return precedence > 0 || (precedence == 0 && spelling.compareTo(latest) < 0);
        }
    }
}
