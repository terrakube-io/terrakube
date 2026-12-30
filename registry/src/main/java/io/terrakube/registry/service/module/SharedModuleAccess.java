package io.terrakube.registry.service.module;

import io.terrakube.client.security.CallerType;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Grant;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.PublishedModule;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Publisher;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;
import io.terrakube.registry.service.search.RegistryPathValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Additional read-only access to one publisher's stable module releases. Never use this decision for
 * providers, a whole organisation, a cache hit on a different module, or any API management action.
 * Elide returns only grants with an enabled publisher and consumer. No positive decision is cached.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SharedModuleAccess {

    private static final String LIST_RELEASES = "status!=removed";
    private static final String TOTAL = "pageInfo { totalRecords }";
    private static final String SEARCH = """
            query ($owner: String, $module: String, $release: String, $grant: String,
                   $grantAfter: StringOrInt!, $grantLimit: StringOrInt!, $after: StringOrInt!) {
              organization(filter: $owner) { edges { node {
                id name
                module(filter: $module) { edges { node {
                  id name provider tagPrefix folder
                  share(filter: $grant, sort: "id", first: $grantLimit, after: $grantAfter) {
                    %s
                    edges { node { id consumerId } }
                  }
                  version(filter: $release, sort: "id", first: 500, after: $after) {
                    %s
                    edges { node { id version status gitTag commit } }
                  }
                } } }
              } } }
            }
            """;

    // No prerelease suffix. A hyphen in build metadata does not make a version a prerelease.
    private static final String PART = "(?:0|[1-9]\\d*)";
    private static final Pattern STABLE = Pattern.compile(PART + "\\." + PART + "\\." + PART);
    private static final Pattern BUILD_IDENTIFIER = Pattern.compile("[0-9A-Za-z-]+");
    private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-f]{40}");

    private final RegistryModuleCatalogClient client;
    private final ModuleAuthorizationService authorization;
    private final ModuleArchiveHistory history;

    /**
     * One archive per published Git object. Two grants can share the bytes, never the capability
     * to read them. Include the folder because a monorepo can publish different trees at one tag.
     */
    public record Tag(Address address, UUID publisherId, UUID moduleId, UUID releaseId, String version,
                      String gitTag, String commit, String folder) {
        String binding() {
            return digest(String.join("/", publisherId.toString(), moduleId.toString(), releaseId.toString(),
                    commit, Objects.requireNonNullElse(folder, "")));
        }

        public String key() {
            return "shared-modules/" + binding() + "/module.zip";
        }

        boolean sameArchive(Tag other) {
            return other != null && address.equals(other.address) && version.equals(other.version)
                    && binding().equals(other.binding());
        }
    }

    public record Release(Tag tag, UUID grantId, UUID consumerId) {
        String binding() {
            return digest(String.join("/", tag.binding(), grantId.toString(), consumerId.toString()));
        }
    }

    private static String digest(String identity) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The publisher may use a legacy path, a pinned object, or no archive for a removed version. */
    public record Publication(boolean removed, Tag tag) {
        static final Publication REMOVED = new Publication(true, null);
        static final Publication LEGACY = new Publication(false, null);
    }

    /**
     * Cache only a publisher's archive choice, never a grant or an access decision. One exact lookup
     * replaces the removed-status query for stable versions. An event rotates this address's key
     * even when a lookup or clone was still running on this replica.
     */
    @Cacheable(keyGenerator = "moduleRegistryKeys", cacheNames = CacheConfig.MODULE_PUBLICATION_CACHE, sync = true)
    public Optional<Publication> publication(String organization, String module, String provider, String version) {
        return currentPublication(new Address(organization, module, provider), version);
    }

    Optional<Publication> currentPublication(Address address, String version) {
        if (!address.valid() || !stable(version)) {
            return Optional.empty();
        }
        try {
            return Optional.of(read(address, "version==" + version, null, 0, 1, 0)
                    .map(catalog -> catalog.publication(version, history)).orElse(Publication.REMOVED));
        } catch (RuntimeException ex) {
            // A partial catalogue must not cause a fallback to the publisher's old name-only ZIP.
            throw new StorageUnavailableException("Could not confirm the published module version", ex);
        }
    }

    public Optional<List<String>> versions(Authentication authentication, Address address) {
        return authorized(authentication, address, null).map(releases -> releases.stream().map(r -> r.tag().version()).toList());
    }

    public Optional<Release> resolve(Authentication authentication, Address address, String version) {
        if (!stable(version)) {
            return Optional.empty();
        }
        return authorized(authentication, address, version).flatMap(SharedModuleAccess::only);
    }

    private Optional<List<Release>> authorized(Authentication authentication, Address address, String version) {
        if (!address.valid()) {
            return Optional.empty();
        }
        try {
            String filter = version == null ? LIST_RELEASES : "version==" + version + ";status!=removed";
            return authorization.moduleReader(authentication).flatMap(caller -> {
                // A runner already names its consuming organisation. Never probe unrelated grants.
                String consumer = caller.getCallerType() == CallerType.WORKSPACE_EXECUTOR
                        ? "consumerId==" + UUID.fromString(caller.getOrganizationId()) : null;
                var membership = new SharedModuleMembership(client, caller.getEffectiveGroups(),
                        (grant, teams) -> authorization.hasLiveMembership(caller, grant.consumerId().toString(), teams));
                return select(address, filter, consumer, (catalog, grants) -> membership.find(grants))
                        .map(selection -> releases(selection, version));
            });
        } catch (RuntimeException ex) {
            log.warn("Unable to confirm shared module access for {}", address);
            return Optional.empty();
        }
    }

    private record Selection(Catalog catalog, Grant grant) {}

    // Stop as soon as a live membership or an opaque ticket binding matches. Do not retain the decision.
    private Optional<Selection> select(Address address, String filter, String grantFilter,
                                       BiFunction<Catalog, List<Grant>, Optional<Grant>> eligible) {
        var seen = new HashSet<UUID>();
        var grants = new ModuleVersions.Pages();
        Catalog first = null;
        while (true) {
            int limit = grantFilter == null ? ModuleVersions.PAGE_SIZE : 1;
            var page = read(address, filter, grantFilter, grants.offset(), limit, 0);
            if (page.isEmpty()) {
                return Optional.empty();
            }
            Catalog catalog = page.get();
            if (first == null) {
                first = catalog;
            } else if (!first.sameSource(catalog)) {
                throw ModuleVersions.incomplete();
            }
            boolean more = grantFilter == null && grants.advance(catalog.module().share());
            var candidates = catalog.grants();
            for (var grant : candidates) {
                if (!seen.add(grant.id())) {
                    throw ModuleVersions.incomplete();
                }
            }
            var matched = eligible.apply(catalog, candidates);
            if (matched.isPresent() || !more) {
                return matched.map(grant -> new Selection(catalog, grant));
            }
        }
    }

    private List<Release> releases(Selection selection, String version) {
        var grant = selection.grant();
        var first = selection.catalog();
        var page = first;
        var releases = new ArrayList<Release>();
        var pages = new ModuleVersions.Pages();
        var ids = new HashSet<UUID>();
        var names = new HashSet<String>();
        while (true) {
            // Count raw rows. A whole page can be previews, removed tags or malformed imports.
            var rows = nodes(page.module().version());
            boolean more = version == null && pages.advance(page.module().version());
            for (var row : rows) {
                if (row.id() == null || !ids.add(row.id()) || !names.add(row.version())) {
                    throw ModuleVersions.incomplete();
                }
            }
            for (var row : page.releases(version)) {
                releases.add(page.bind(grant, row));
            }
            if (!more) {
                return releases;
            }
            // Recheck only the selected grant on later pages. A revoke/regrant changes its ID.
            page = read(first.address(), LIST_RELEASES, "id==" + grant.id(), 0, 1, pages.offset())
                    .orElseThrow(ModuleVersions::incomplete);
            if (!first.sameSource(page) || !page.grants().equals(List.of(grant))) {
                throw ModuleVersions.incomplete();
            }
        }
    }

    /** The caller has already presented a valid, short-lived capability for this path and binding. */
    Optional<Release> redeem(Address address, String version, String binding) {
        return redeem(address, version, binding, null);
    }

    Optional<Release> redeem(Address address, String version, String binding, UUID grantId) {
        if (!address.valid() || !stable(version)) {
            return Optional.empty();
        }
        try {
            String selector = grantId == null ? null : "id==" + grantId;
            return select(address, "version==" + version + ";status!=removed", selector,
                    (catalog, grants) -> only(catalog.releases(version)).flatMap(row -> grants.stream()
                            .filter(grant -> catalog.bind(grant, row).binding().equals(binding)).findFirst()))
                    .flatMap(selection -> only(releases(selection, version)));
        } catch (RuntimeException ex) {
            log.warn("Unable to recheck a shared module ticket for {}", address);
            return Optional.empty();
        }
    }

    private Optional<Catalog> read(Address address, String filter, String grantFilter, int grantAfter,
                                   int grantLimit, int after) {
        // Count only the relationships being paged. Exact lookups and grant presence checks need no count.
        String query = SEARCH.formatted(grantFilter == null && grantLimit > 1 ? TOTAL : "",
                LIST_RELEASES.equals(filter) ? TOTAL : "");
        // Elide rejects an omitted filter variable even when GraphQL declares it nullable.
        var response = client.search(new Query(query, Map.of(
                "owner", "name==" + address.organization(),
                "module", "name==" + address.module() + ";provider==" + address.provider(),
                "release", filter,
                "grant", Objects.requireNonNullElse(grantFilter, "id=isnull=false"),
                "grantAfter", Integer.toString(grantAfter),
                "grantLimit", Integer.toString(grantLimit),
                "after", Integer.toString(after))));
        if (response == null || response.data() == null || (response.errors() != null && !response.errors().isEmpty())) {
            throw new StorageUnavailableException("Incomplete module catalogue", null);
        }
        return only(nodes(response.data().organization()))
                .filter(owner -> owner.id() != null && address.organization().equals(owner.name()))
                .flatMap(owner -> only(nodes(owner.module()))
                        .filter(m -> m.id() != null && m.share() != null && m.share().edges() != null
                                && m.version() != null && m.version().edges() != null
                                && m.share().edges().size() <= grantLimit && m.version().edges().size() <= ModuleVersions.PAGE_SIZE
                                && address.module().equals(m.name()) && address.provider().equals(m.provider()))
                        .map(m -> new Catalog(address, owner, m)));
    }

    private record Catalog(Address address, Publisher publisher, PublishedModule module) {
        boolean sameSource(Catalog other) {
            return publisher.id().equals(other.publisher.id()) && module.id().equals(other.module.id())
                    && Objects.equals(module.folder(), other.module.folder())
                    && Objects.equals(module.tagPrefix(), other.module.tagPrefix());
        }

        List<Grant> grants() {
            return nodes(module.share()).stream().filter(g -> g.id() != null && g.consumerId() != null
                    && !publisher.id().equals(g.consumerId())).toList();
        }

        List<RegistryModuleCatalogClient.Release> releases(String version) {
            return nodes(module.version()).stream()
                    .filter(v -> version == null || version.equals(v.version()))
                    .filter(v -> v.id() != null && stable(v.version())
                            && served(v)
                            && v.commit() != null && OBJECT_ID.matcher(v.commit()).matches()
                            && matchingTag(v))
                    .toList();
        }

        Publication publication(String version, ModuleArchiveHistory history) {
            var rows = nodes(module.version()).stream().filter(v -> version.equals(v.version())).toList();
            if (rows.size() > 1 || rows.stream().anyMatch(v -> !served(v))) {
                return Publication.REMOVED;
            }
            // Existing installations with no sharing keep their warm (possibly offline) archives.
            if (module.share().edges().isEmpty() && !history.previouslyShared(address.organization(),
                    address.module(), address.provider(), publisher.id(), module.id())) {
                return Publication.LEGACY;
            }
            return only(releases(version)).map(v -> new Publication(false, tag(v))).orElse(Publication.REMOVED);
        }

        private Tag tag(RegistryModuleCatalogClient.Release v) {
            return new Tag(address, publisher.id(), module.id(), v.id(), v.version(), v.gitTag(), v.commit(), module.folder());
        }

        Release bind(Grant grant, RegistryModuleCatalogClient.Release v) {
            return new Release(tag(v), grant.id(), grant.consumerId());
        }

        private static boolean served(RegistryModuleCatalogClient.Release version) {
            return "active".equals(version.status()) || "deprecated".equals(version.status());
        }

        private boolean matchingTag(RegistryModuleCatalogClient.Release v) {
            String prefix = Objects.requireNonNullElse(module.tagPrefix(), "");
            return (prefix + v.version()).equals(v.gitTag()) || (prefix + "v" + v.version()).equals(v.gitTag());
        }
    }

    private static boolean stable(String version) {
        if (!RegistryPathValidator.isValidVersion(version)) {
            return false;
        }
        int build = version.indexOf('+');
        if (build < 0) {
            return STABLE.matcher(version).matches();
        }
        return STABLE.matcher(version.substring(0, build)).matches()
                && Arrays.stream(version.substring(build + 1).split("\\.", -1))
                        .allMatch(identifier -> BUILD_IDENTIFIER.matcher(identifier).matches());
    }

    private static <T> Optional<T> only(List<T> items) {
        return items.size() == 1 ? Optional.ofNullable(items.getFirst()) : Optional.empty();
    }

    private static <T> List<T> nodes(Connection<T> connection) {
        if (connection == null || connection.edges() == null) {
            return List.of();
        }
        return connection.edges().stream().map(RegistryModuleCatalogClient.Edge::node).toList();
    }
}
