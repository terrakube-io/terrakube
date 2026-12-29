package io.terrakube.registry.service.provider;

import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.controller.model.provider.*;
import io.terrakube.registry.service.provider.RegistryProviderClient.Connection;
import io.terrakube.registry.service.provider.RegistryProviderClient.Edge;
import io.terrakube.registry.service.provider.RegistryProviderClient.Implementation;
import io.terrakube.registry.service.provider.RegistryProviderClient.Organization;
import io.terrakube.registry.service.provider.RegistryProviderClient.Provider;
import io.terrakube.registry.service.provider.RegistryProviderClient.Query;
import io.terrakube.registry.service.provider.RegistryProviderClient.SearchResponse;
import io.terrakube.registry.service.provider.RegistryProviderClient.SigningKey;
import io.terrakube.registry.service.provider.RegistryProviderClient.Version;
import io.terrakube.registry.service.search.RegistryPathValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Service
@org.springframework.cache.annotation.CacheConfig(keyGenerator = "providerRegistryKeys")
public class ProviderServiceImpl implements ProviderService {

    @Autowired
    RegistryProviderClient registryProviderClient;

    // Path values travel as GraphQL variables so they can never change the query itself.
    private static final String SEARCH_PROVIDER_VERSIONS = """
            query ($organizationFilter: String, $providerFilter: String, $after: StringOrInt!) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    id
                    name
                    provider(filter: $providerFilter) {
                      edges {
                        node {
                          id
                          name
                          hosted
                          imported
                          version(filter: "status!=removed", first: 500, after: $after, sort: "id") {
                            pageInfo { hasNextPage endCursor totalRecords }
                            edges {
                              node {
                                id
                                versionNumber
                                protocols
                                status
                                verified
                                signingKey { edges { node { id } } }
                                missingKey: implementation(filter: "asciiArmor=isnull=true,asciiArmor==''") {
                                  edges { node { id } }
                                }
                                implementation {
                                  edges {
                                    node {
                                      id
                                      os
                                      arch
                                    }
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """;

    private static final String SEARCH_PROVIDER_IMPLEMENTATIONS = """
            query ($organizationFilter: String, $providerFilter: String, $versionFilter: String, $implementationFilter: String) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    id
                    name
                    provider(filter: $providerFilter) {
                      edges {
                        node {
                          id
                          name
                          hosted
                          imported
                          version(filter: $versionFilter) {
                            edges {
                              node {
                                id
                                versionNumber
                                protocols
                                status
                                verified
                                signingKey {
                                  edges {
                                    node {
                                      id
                                      keyId
                                      asciiArmor
                                    }
                                  }
                                }
                                implementation(filter: $implementationFilter) {
                                  edges {
                                    node {
                                      id
                                      os
                                      arch
                                      filename
                                      downloadUrl
                                      shasumsUrl
                                      shasumsSignatureUrl
                                      shasum
                                      keyId
                                      asciiArmor
                                      trustSignature
                                      source
                                      sourceUrl
                                      sizeBytes
                                    }
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """;

    private static final String SEARCH_DEPRECATED_PROVIDER_VERSIONS = """
            query ($organizationFilter: String, $providerFilter: String, $after: StringOrInt!) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    provider(filter: $providerFilter) {
                      edges {
                        node {
                          hosted
                          imported
                          version(filter: "status==deprecated", first: 500, after: $after, sort: "id") {
                            pageInfo { hasNextPage endCursor totalRecords }
                            edges {
                              node {
                                versionNumber
                                status
                                verified
                                signingKey { edges { node { id } } }
                                missingKey: implementation(filter: "asciiArmor=isnull=true,asciiArmor==''") {
                                  edges { node { id } }
                                }
                                implementation {
                                  edges {
                                    node {
                                      id
                                    }
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """;

    private static final int MAX_LISTED_VERSIONS = 5;
    private static final String ORGANIZATION_FILTER = "organizationFilter";
    private static final String PROVIDER_FILTER = "providerFilter";
    private static final String NAME_EQUALS = "name==";

    @Cacheable(cacheNames = CacheConfig.PROVIDER_VERSIONS_CACHE, sync = true)
    @Override
    public List<VersionDTO> getAvailableVersions(String organization, String provider) {
        if (!RegistryPathValidator.isValidIdentifier(organization)
                || !RegistryPathValidator.isValidIdentifier(provider)) {
            log.warn("Rejected invalid provider lookup parameters: {}/{}", organization, provider);
            return List.of();
        }
        log.info("Organization Provider: {} {}", organization, provider);
        List<VersionDTO> versionDTOList = new ArrayList<>();

        forEachListed(SEARCH_PROVIDER_VERSIONS, organization, provider, (version, platforms) -> {
            VersionDTO dto = new VersionDTO();
            dto.setVersion(version.versionNumber());
            dto.setProtocols(Arrays.asList(version.protocols().split(",")));
            dto.setPlatforms(platforms.stream().map(row -> {
                PlatformDTO platform = new PlatformDTO();
                platform.setOs(row.os());
                platform.setArch(row.arch());
                return platform;
            }).toList());
            versionDTOList.add(dto);
        });

        return versionDTOList;
    }

    // The protocol's warnings belong to the provider, not a version, and every user sees them on each
    // lookup. So there is one summary line however many versions are deprecated; the messages stay in the UI.
    @Cacheable(cacheNames = CacheConfig.PROVIDER_WARNINGS_CACHE)
    @Override
    public List<String> getWarnings(String organization, String provider) {
        if (!RegistryPathValidator.isValidIdentifier(organization)
                || !RegistryPathValidator.isValidIdentifier(provider)) {
            return List.of();
        }
        List<String> deprecated = new ArrayList<>();
        forEachListed(SEARCH_DEPRECATED_PROVIDER_VERSIONS, organization, provider,
                (version, platforms) -> deprecated.add(version.versionNumber()));
        if (deprecated.isEmpty()) {
            return List.of();
        }
        String listed = String.join(", ", deprecated.subList(0, Math.min(deprecated.size(), MAX_LISTED_VERSIONS)));
        if (deprecated.size() > MAX_LISTED_VERSIONS) {
            listed += " and " + (deprecated.size() - MAX_LISTED_VERSIONS) + " more";
        }
        return List.of((deprecated.size() == 1 ? "Version " : "Versions ") + listed + " of " + organization + "/" + provider
                + (deprecated.size() == 1 ? " is" : " are") + " deprecated. See the private registry for details.");
    }

    /**
     * For a provider that is not hosted the row is copied as before. For a hosted provider the result names the
     * stored files and their ids but carries no URL: the controller adds ticketed URLs per request, so no ticket is
     * ever cached.
     */
    @Cacheable(cacheNames = CacheConfig.PROVIDER_FILE_CACHE, sync = true)
    @Override
    public FileDTO getFileInformation(String organization, String provider, String version, String os, String arch) {
        FileDTO fileDTO = new FileDTO();
        if (!RegistryPathValidator.isValidIdentifier(organization)
                || !RegistryPathValidator.isValidIdentifier(provider)
                || !RegistryPathValidator.isValidVersion(version)
                || !RegistryPathValidator.isValidIdentifier(os)
                || !RegistryPathValidator.isValidIdentifier(arch)) {
            log.warn("Rejected invalid provider file lookup parameters: {}/{}/{} ({}/{})",
                    organization, provider, version, os, arch);
            return fileDTO;
        }
        search(SEARCH_PROVIDER_IMPLEMENTATIONS, Map.of(
                ORGANIZATION_FILTER, NAME_EQUALS + organization,
                PROVIDER_FILTER, NAME_EQUALS + provider,
                "versionFilter", "versionNumber==" + version + ";status!=removed",
                "implementationFilter", "os==" + os + ";arch==" + arch)).forEach(organizationNode -> {
            nodes(organizationNode.provider()).forEach(providerNode -> {
                nodes(providerNode.version()).forEach(versionNode -> {
                    if (!isPublished(providerNode, versionNode)) {
                        return;
                    }
                    if (providerNode.hosted()) {
                        setHostedFile(fileDTO, organizationNode, providerNode, versionNode);
                    } else {
                        setFile(fileDTO, versionNode, providerNode.imported());
                    }
                });
            });
        });

        return fileDTO;
    }

    private static void setFile(FileDTO fileDTO, Version versionNode, boolean imported) {
        nodes(versionNode.implementation()).forEach(implementationNode -> {
            if (imported && !StringUtils.hasText(implementationNode.asciiArmor())) {
                return;
            }
            fileDTO.setProtocols(Arrays.asList(versionNode.protocols().split(",")));
            fileDTO.setOs(implementationNode.os());
            fileDTO.setArch(implementationNode.arch());
            fileDTO.setFilename(implementationNode.filename());
            fileDTO.setDownload_url(implementationNode.downloadUrl());
            fileDTO.setShasums_url(implementationNode.shasumsUrl());
            fileDTO.setShasums_signature_url(implementationNode.shasumsSignatureUrl());
            fileDTO.setShasum(implementationNode.shasum());

            GpgPublicKeys gpgPublicKeys = new GpgPublicKeys();
            gpgPublicKeys.setKey_id(implementationNode.keyId());
            gpgPublicKeys.setAscii_armor(implementationNode.asciiArmor());
            gpgPublicKeys.setTrust_signature(implementationNode.trustSignature());
            gpgPublicKeys.setSource(implementationNode.source());
            gpgPublicKeys.setSource_url(implementationNode.sourceUrl());
            fileDTO.setSigning_keys(signingKeys(gpgPublicKeys));
        });
    }

    // Without its signing key the CLIs cannot check a hosted release, so such a version is not offered.
    private static void setHostedFile(FileDTO fileDTO, Organization organizationNode, Provider providerNode, Version versionNode) {
        SigningKey signingKey = nodes(versionNode.signingKey()).findFirst().orElse(null);
        Implementation implementationNode = nodes(versionNode.implementation()).findFirst().orElse(null);
        if (signingKey == null || implementationNode == null) {
            return;
        }
        fileDTO.setHosted(true);
        fileDTO.setOrganizationId(organizationNode.id());
        fileDTO.setProviderId(providerNode.id());
        fileDTO.setVersionId(versionNode.id());
        fileDTO.setShasumsFilename("terraform-provider-" + providerNode.name() + "_" + versionNode.versionNumber() + "_SHA256SUMS");
        fileDTO.setProtocols(Arrays.asList(versionNode.protocols().split(",")));
        fileDTO.setOs(implementationNode.os());
        fileDTO.setArch(implementationNode.arch());
        fileDTO.setFilename(implementationNode.filename());
        fileDTO.setShasum(implementationNode.shasum());

        GpgPublicKeys gpgPublicKeys = new GpgPublicKeys();
        gpgPublicKeys.setKey_id(signingKey.keyId());
        gpgPublicKeys.setAscii_armor(signingKey.asciiArmor());
        fileDTO.setSigning_keys(signingKeys(gpgPublicKeys));
    }

    private static SigningKeys signingKeys(GpgPublicKeys gpgPublicKeys) {
        SigningKeys signingKeys = new SigningKeys();
        signingKeys.setGpg_public_keys(List.of(gpgPublicKeys));
        return signingKeys;
    }

    private static boolean isPublished(Provider provider, Version version) {
        return !"removed".equals(version.status()) && (!provider.hosted()
                || (version.verified() && nodes(version.signingKey()).findAny().isPresent()));
    }

    // Elide defaults to 500 versions. Advance on the raw page, even when no row is installable.
    // Elide needs totalRecords to resolve hasNextPage.
    private void forEachListed(String query, String organization, String provider,
            BiConsumer<Version, List<Implementation>> accept) {
        String after = "0";
        Integer expectedTotal = null;
        Set<String> seen = new HashSet<>();
        while (true) {
            Provider match = search(query, Map.of(
                    ORGANIZATION_FILTER, NAME_EQUALS + organization,
                    PROVIDER_FILTER, NAME_EQUALS + provider,
                    "after", after)).flatMap(org -> nodes(org.provider())).findFirst().orElse(null);
            if (match == null && seen.isEmpty()) {
                return;
            }
            if (match == null || match.version() == null || (!seen.isEmpty() && match.version().pageInfo() == null)) {
                throw new IllegalStateException("The API returned an incomplete provider version page");
            }
            Connection<Version> page = match.version();
            // Elide's cursor is an offset. A removal can shift a release behind it, even on the final page.
            if (page.pageInfo() != null) {
                if (expectedTotal == null) {
                    expectedTotal = page.pageInfo().totalRecords();
                } else if (page.pageInfo().totalRecords() != expectedTotal) {
                    throw new IllegalStateException("The provider version count changed between pages");
                }
            }
            int previousCount = seen.size();
            nodes(page).forEach(version -> {
                if (!seen.add(version.versionNumber())) {
                    throw new IllegalStateException("The API repeated a provider version");
                }
                if (isPublished(match, version)) {
                    List<Implementation> platforms = platforms(match, version);
                    if (!platforms.isEmpty() || (!match.imported() && !match.hosted())) {
                        accept.accept(version, platforms);
                    }
                }
            });
            if (page.pageInfo() == null) {
                return;
            }
            if (!page.pageInfo().hasNextPage()) {
                if (seen.size() != page.pageInfo().totalRecords()) {
                    throw new IllegalStateException("The API returned an incomplete provider version page");
                }
                return;
            }
            String next = page.pageInfo().endCursor();
            if (!StringUtils.hasText(next) || next.equals(after) || seen.size() == previousCount
                    || seen.size() >= page.pageInfo().totalRecords()) {
                throw new IllegalStateException("The API did not advance the provider version page");
            }
            after = next;
        }
    }

    // Imported packages carry their own keys. Project only the IDs of legacy rows missing a key.
    private static List<Implementation> platforms(Provider provider, Version version) {
        if (!provider.imported() || provider.hosted() || nodes(version.missingKey()).findAny().isEmpty()) {
            return nodes(version.implementation()).toList();
        }
        Set<String> missing = nodes(version.missingKey()).map(Implementation::id).collect(Collectors.toSet());
        return nodes(version.implementation()).filter(row -> !missing.contains(row.id())).toList();
    }

    // A GraphQL error comes back without data. Failing keeps an empty answer out of the provider caches.
    private Stream<Organization> search(String query, Map<String, String> variables) {
        SearchResponse response = registryProviderClient.search(new Query(query, variables));
        if (response == null || response.data() == null) {
            throw new IllegalStateException("The API returned no provider data");
        }
        return nodes(response.data().organization());
    }

    private static <T> Stream<T> nodes(Connection<T> connection) {
        if (connection == null || connection.edges() == null) {
            return Stream.empty();
        }
        return connection.edges().stream().filter(Objects::nonNull).map(Edge::node).filter(Objects::nonNull);
    }
}
