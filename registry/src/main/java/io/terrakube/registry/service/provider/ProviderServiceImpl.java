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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

@Slf4j
@Service
@org.springframework.cache.annotation.CacheConfig(keyGenerator = "providerRegistryKeys")
public class ProviderServiceImpl implements ProviderService {

    @Autowired
    RegistryProviderClient registryProviderClient;

    // Path values travel as GraphQL variables so they can never change the query itself.
    private static final String SEARCH_PROVIDER_VERSIONS = """
            query ($organizationFilter: String, $providerFilter: String) {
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
                          version(filter: "status!=removed") {
                            edges {
                              node {
                                id
                                versionNumber
                                protocols
                                status
                                verified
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
            query ($organizationFilter: String, $providerFilter: String) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    provider(filter: $providerFilter) {
                      edges {
                        node {
                          hosted
                          version(filter: "status==deprecated") {
                            edges {
                              node {
                                versionNumber
                                status
                                verified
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

        search(SEARCH_PROVIDER_VERSIONS, Map.of(
                ORGANIZATION_FILTER, NAME_EQUALS + organization,
                PROVIDER_FILTER, NAME_EQUALS + provider)).forEach(organizationNode -> {
            nodes(organizationNode.provider()).forEach(providerNode -> {
                nodes(providerNode.version()).filter(versionNode -> isListed(providerNode, versionNode)).forEach(versionNode -> {
                    VersionDTO versionDTO = new VersionDTO();
                    versionDTO.setVersion(versionNode.versionNumber());
                    versionDTO.setProtocols(Arrays.asList(versionNode.protocols().split(",")));
                    List<PlatformDTO> platformDTOList = new ArrayList<>();
                    nodes(versionNode.implementation()).forEach(implementationNode -> {
                        PlatformDTO platformDTO = new PlatformDTO();
                        platformDTO.setOs(implementationNode.os());
                        platformDTO.setArch(implementationNode.arch());
                        platformDTOList.add(platformDTO);
                    });
                    versionDTO.setPlatforms(platformDTOList);
                    versionDTOList.add(versionDTO);
                });
            });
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
        List<String> deprecated = search(SEARCH_DEPRECATED_PROVIDER_VERSIONS, Map.of(
                ORGANIZATION_FILTER, NAME_EQUALS + organization,
                PROVIDER_FILTER, NAME_EQUALS + provider))
                .flatMap(organizationNode -> nodes(organizationNode.provider()))
                .flatMap(providerNode -> nodes(providerNode.version()).filter(versionNode -> isListed(providerNode, versionNode)))
                .map(Version::versionNumber)
                .toList();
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
                    if (providerNode.hosted()) {
                        setHostedFile(fileDTO, organizationNode, providerNode, versionNode);
                    } else {
                        setFile(fileDTO, versionNode);
                    }
                });
            });
        });

        return fileDTO;
    }

    private static void setFile(FileDTO fileDTO, Version versionNode) {
        fileDTO.setProtocols(Arrays.asList(versionNode.protocols().split(",")));
        nodes(versionNode.implementation()).forEach(implementationNode -> {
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
        if (!isListed(providerNode, versionNode) || signingKey == null || implementationNode == null) {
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

    /** Every version of a provider that is not hosted; a hosted one only when verified, published and not removed. */
    private static boolean isListed(Provider providerNode, Version versionNode) {
        if (!providerNode.hosted()) {
            return true;
        }
        return versionNode.verified()
                && !"removed".equals(versionNode.status())
                && nodes(versionNode.implementation()).findAny().isPresent();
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
