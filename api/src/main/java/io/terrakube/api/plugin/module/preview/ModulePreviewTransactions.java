package io.terrakube.api.plugin.module.preview;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.module.ModuleAccessService;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.scheduler.module.ModuleLatestVersion;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import lombok.RequiredArgsConstructor;
import org.hibernate.Hibernate;
import org.semver4j.Semver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Recheck ownership, source and version after Git I/O and again after storage I/O. Neither
 * operation holds a database lock. Only the final transaction makes the archive installable.
 */
@Service
@RequiredArgsConstructor
public class ModulePreviewTransactions {
    private static final String NUMBER = "(?:0|[1-9][0-9]{0,8})";
    private static final Pattern PREVIEW = Pattern.compile(NUMBER + "\\." + NUMBER + "\\." + NUMBER
            + "-preview\\.[a-z](?:[a-z0-9-]{0,22}[a-z0-9])?\\.g[0-9a-f]{12}");
    private static final Pattern BRANCH = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_./-]{0,127}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final ModuleRepository modules;
    private final ModuleVersionRepository versions;
    private final ModuleAccessService access;
    private final AuthenticatedUser authenticatedUser;
    private final ModuleLatestVersion latest;
    private final RegistryChangeFeed registryChanges;

    @Value("${io.terrakube.token.issuer-uri:}")
    private String issuerUri;

    public record Source(UUID organizationId, UUID moduleId, String organizationName, String name, String provider,
                         @JsonIgnore String source, String folder, String tagPrefix, @JsonIgnore Vcs vcs,
                         @JsonIgnore Ssh ssh) {
        @Override
        public String toString() {
            return "Source[organizationId=" + organizationId + ", moduleId=" + moduleId + "]";
        }

        private boolean matches(Module module) {
            return Objects.equals(organizationName, module.getOrganization().getName())
                    && Objects.equals(name, module.getName()) && Objects.equals(provider, module.getProvider())
                    && Objects.equals(source, module.getSource()) && Objects.equals(folder, module.getFolder())
                    && Objects.equals(tagPrefix, module.getTagPrefix())
                    && Objects.equals(vcs == null ? null : vcs.getId(),
                            module.getVcs() == null ? null : module.getVcs().getId())
                    && Objects.equals(ssh == null ? null : ssh.getId(),
                            module.getSsh() == null ? null : module.getSsh().getId());
        }
    }

    public record Published(UUID id, String version, String commit, String sha256, boolean created) {
        private Published(ModuleVersion row, boolean created) {
            this(row.getId(), row.getVersion(), row.getCommit(), row.getPreviewSha256(), created);
        }
    }

    public static String version(String branch, String baseVersion, String label, String commit) {
        if (baseVersion == null || baseVersion.length() > 29 || label == null || label.length() > 24
                || commit == null || !COMMIT.matcher(commit).matches()) {
            throw invalid();
        }
        String version = baseVersion + "-preview." + label + ".g" + commit.substring(0, 12);
        validate(branch, version, commit);
        return version;
    }

    private static void validate(String branch, String version, String commit) {
        if (branch == null || !BRANCH.matcher(branch).matches() || branch.startsWith("refs/")
                || branch.contains("..") || branch.contains("//") || branch.contains("/.")
                || branch.endsWith(".lock") || branch.contains(".lock/")
                || branch.endsWith("/") || branch.endsWith(".")) {
            throw invalid();
        }
        if (commit == null || !COMMIT.matcher(commit).matches() || version == null || version.length() > 64
                || !PREVIEW.matcher(version).matches() || !version.endsWith(".g" + commit.substring(0, 12))) {
            throw invalid();
        }
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Source open(Authentication authentication, UUID organizationId, UUID moduleId) {
        Module module = authorizedModule(authentication, organizationId, moduleId, false);
        Hibernate.initialize(module.getVcs());
        Hibernate.initialize(module.getSsh());
        return new Source(organizationId, moduleId, module.getOrganization().getName(), module.getName(),
                module.getProvider(), module.getSource(), module.getFolder(), module.getTagPrefix(),
                module.getVcs(), module.getSsh());
    }

    /** Reject a stale source or a reserved version before sending any bytes to storage. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkUpload(Authentication authentication, Source source, String branch, String version,
                            String commit, String sha256) {
        Module module = currentSource(authentication, source, branch, version, commit, sha256);
        existing(module, branch, version, commit, sha256);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Published publish(Authentication authentication, Source source, String branch, String version,
                             String commit, String sha256) {
        Module module = currentSource(authentication, source, branch, version, commit, sha256);
        var existing = existing(module, branch, version, commit, sha256);
        if (existing.isPresent()) {
            return existing.get();
        }

        ModuleVersion row = new ModuleVersion();
        row.setModule(module);
        row.setVersion(version);
        row.setCommit(commit);
        row.setPreviewBranch(branch);
        row.setPreviewSha256(sha256);
        row.setStatus(VersionStatus.active);
        try {
            versions.saveAndFlush(row);
        } catch (DataIntegrityViolationException collision) {
            // The existing unique key also covers writes made outside the poller and publisher.
            throw conflict();
        }
        // A prerelease never replaces a stable default. Avoid reading the full version history
        // for every publish on modules which already have a stable release.
        Semver current = module.getLatestVersion() == null ? null : Semver.parse(module.getLatestVersion());
        if (current == null || !current.getPreRelease().isEmpty()) {
            latest.recalculate(module);
        }
        registryChanges.module(source.organizationName(), source.name(), source.provider());
        return new Published(row, true);
    }

    private Module currentSource(Authentication authentication, Source source, String branch, String version,
                                 String commit, String sha256) {
        validate(branch, version, commit);
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw invalid();
        }
        if (source == null) {
            throw unavailable();
        }
        Module module = authorizedModule(authentication, source.organizationId(), source.moduleId(), true);
        if (!source.matches(module)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The module changed. Reload it before publishing.");
        }
        return module;
    }

    private Optional<Published> existing(Module module, String branch, String version, String commit, String sha256) {
        return versions.lockVersionForPublication(module.getId(), version).map(row -> {
            if ((row.getStatus() == VersionStatus.active || row.getStatus() == VersionStatus.deprecated)
                    && row.getGitTag() == null && version.equals(row.getVersion()) && branch.equals(row.getPreviewBranch())
                    && commit.equals(row.getCommit()) && sha256.equals(row.getPreviewSha256())) {
                return new Published(row, false);
            }
            throw conflict();
        });
    }

    private Module authorizedModule(Authentication authentication, UUID orgId, UUID id, boolean lock) {
        if (orgId == null || id == null || !(authentication instanceof JwtAuthenticationToken jwt)
                || !jwt.isAuthenticated()
                || InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL
                || issuerUri == null || issuerUri.isBlank()
                || !issuerUri.equals(String.valueOf(jwt.getTokenAttributes().get("iss")))
                || jwt.getToken().getSubject() == null || jwt.getToken().getSubject().isBlank()
                || jwt.getToken().getExpiresAt() == null || !jwt.getToken().getExpiresAt().isAfter(Instant.now())
                || authenticatedUser.isServiceAccount(new User(jwt))) {
            throw unavailable();
        }
        if (lock) {
            modules.lockPreviewOwner(id).filter(orgId::equals).orElseThrow(ModulePreviewTransactions::unavailable);
        }
        Module module = modules.findPreviewSource(orgId, id).orElseThrow(ModulePreviewTransactions::unavailable);
        if (!access.hasManagePermission(authentication, orgId.toString(), id.toString())
                || module.getSource() == null || module.getSource().isBlank()) {
            throw unavailable();
        }

        Vcs vcs = module.getVcs();
        Ssh ssh = module.getSsh();
        if (vcs != null && (vcs.getId() == null || vcs.getOrganization() == null
                || !orgId.equals(vcs.getOrganization().getId())
                || !VcsApiUrlValidator.isAllowedGitSource(vcs, module.getSource()))) {
            throw unavailable();
        }
        if (ssh != null && (ssh.getId() == null || ssh.getOrganization() == null
                || !orgId.equals(ssh.getOrganization().getId()))) {
            throw unavailable();
        }
        return module;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Module unavailable.");
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid module preview branch, version or digest.");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "This module version is already reserved.");
    }
}
