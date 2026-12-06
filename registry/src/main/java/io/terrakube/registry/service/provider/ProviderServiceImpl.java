package io.terrakube.registry.service.provider;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.controller.model.provider.*;
import io.terrakube.registry.service.search.RegistryPathValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class ProviderServiceImpl implements ProviderService {

    @Autowired
    TerrakubeClient terrakubeClient;

    // Path values travel as GraphQL variables so they can never change the query itself.
    private static final String SEARCH_PROVIDER_VERSIONS = "query ($organizationFilter: String, $providerFilter: String) { \n" +
            "  organization(filter: $organizationFilter) {\n" +
            "    edges {\n" +
            "      node {\n" +
            "        id\n" +
            "        name\n" +
            "        provider(filter: $providerFilter) {\n" +
            "            edges{\n" +
            "                node{\n" +
            "                    id\n" +
            "                    name\n" +
            "                    version(filter: \"status!=removed\"){\n" +
            "                        edges{\n" +
            "                            node{\n" +
            "                                id\n" +
            "                                versionNumber\n" +
            "                                protocols\n" +
            "                                implementation{\n" +
            "                                    edges{\n" +
            "                                        node{\n" +
            "                                            id\n" +
            "                                            os\n" +
            "                                            arch\n" +
            "                                        }\n" +
            "                                    }\n" +
            "                                }\n" +
            "                            }\n" +
            "                        }\n" +
            "                    }\n" +
            "                }\n" +
            "            }\n" +
            "        }\n" +
            "      }\n" +
            "    }\n" +
            "  }\n" +
            "}";

    private static final String SEARCH_PROVIDER_IMPLEMENTATIONS = "query ($organizationFilter: String, $providerFilter: String, $versionFilter: String, $implementationFilter: String) { \n" +
            "  organization(filter: $organizationFilter) {\n" +
            "    edges {\n" +
            "      node {\n" +
            "        id\n" +
            "        name\n" +
            "        provider(filter: $providerFilter) {\n" +
            "            edges{\n" +
            "                node{\n" +
            "                    id\n" +
            "                    name\n" +
            "                    version(filter: $versionFilter){\n" +
            "                        edges{\n" +
            "                            node{\n" +
            "                                id\n" +
            "                                versionNumber\n" +
            "                                protocols\n" +
            "                                implementation(filter: $implementationFilter){\n" +
            "                                    edges{\n" +
            "                                        node{\n" +
            "                                            id\n" +
            "                                            os\n" +
            "                                            arch\n" +
            "                                            filename\n" +
            "                                            downloadUrl\n" +
            "                                            shasumsUrl\n" +
            "                                            shasumsSignatureUrl\n" +
            "                                            shasum\n" +
            "                                            keyId\n" +
            "                                            asciiArmor\n" +
            "                                            trustSignature\n" +
            "                                            source\n" +
            "                                            sourceUrl\n" +
            "                                        }\n" +
            "                                    }\n" +
            "                                }\n" +
            "                            }\n" +
            "                        }\n" +
            "                    }\n" +
            "                }\n" +
            "            }\n" +
            "        }\n" +
            "      }\n" +
            "    }\n" +
            "  }\n" +
            "}";

    private static final String SEARCH_DEPRECATED_PROVIDER_VERSIONS = """
            query ($organizationFilter: String, $providerFilter: String) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    provider(filter: $providerFilter) {
                      edges {
                        node {
                          version(filter: "status==deprecated") {
                            edges {
                              node {
                                versionNumber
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

        GraphQLRequest query = new GraphQLRequest(SEARCH_PROVIDER_VERSIONS, Map.of(
                "organizationFilter", "name==" + organization,
                "providerFilter", "name==" + provider));
        terrakubeClient.searchOrganizationProviders(query).getData().getOrganization().getEdges().forEach(organizationEdge -> {
            organizationEdge.getNode().getProvider().getEdges().forEach(providerEdge -> {
                providerEdge.getNode().getVersion().getEdges().forEach(versionEdge -> {
                    VersionDTO versionDTO = new VersionDTO();
                    versionDTO.setVersion(versionEdge.getNode().getVersionNumber());
                    versionDTO.setProtocols(Arrays.asList(versionEdge.getNode().getProtocols().split(",")));
                    List<PlatformDTO> platformDTOList = new ArrayList<>();
                    versionEdge.getNode().getImplementation().getEdges().forEach(implementationEdge -> {
                        PlatformDTO platformDTO = new PlatformDTO();
                        platformDTO.setOs(implementationEdge.getNode().getOs());
                        platformDTO.setArch(implementationEdge.getNode().getArch());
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
        GraphQLRequest query = new GraphQLRequest(SEARCH_DEPRECATED_PROVIDER_VERSIONS, Map.of(
                "organizationFilter", "name==" + organization,
                "providerFilter", "name==" + provider));
        List<String> deprecated = terrakubeClient.searchOrganizationProviders(query).getData().getOrganization().getEdges().stream()
                .flatMap(organizationEdge -> organizationEdge.getNode().getProvider().getEdges().stream())
                .flatMap(providerEdge -> providerEdge.getNode().getVersion().getEdges().stream())
                .map(versionEdge -> versionEdge.getNode().getVersionNumber())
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
        GraphQLRequest query = new GraphQLRequest(SEARCH_PROVIDER_IMPLEMENTATIONS, Map.of(
                "organizationFilter", "name==" + organization,
                "providerFilter", "name==" + provider,
                "versionFilter", "versionNumber==" + version + ";status!=removed",
                "implementationFilter", "os==" + os + ";arch==" + arch));
        terrakubeClient.searchOrganizationProviders(query).getData().getOrganization().getEdges().forEach(organizationEdge -> {
            organizationEdge.getNode().getProvider().getEdges().forEach(providerEdge -> {
                providerEdge.getNode().getVersion().getEdges().forEach(versionEdge -> {
                    fileDTO.setProtocols(Arrays.asList(versionEdge.getNode().getProtocols().split(",")));
                    versionEdge.getNode().getImplementation().getEdges().forEach(implementationEdge -> {

                        fileDTO.setOs(implementationEdge.getNode().getOs());
                        fileDTO.setArch(implementationEdge.getNode().getArch());
                        fileDTO.setFilename(implementationEdge.getNode().getFilename());
                        fileDTO.setDownload_url(implementationEdge.getNode().getDownloadUrl());
                        fileDTO.setShasums_url(implementationEdge.getNode().getShasumsUrl());
                        fileDTO.setShasums_signature_url(implementationEdge.getNode().getShasumsSignatureUrl());
                        fileDTO.setShasum(implementationEdge.getNode().getShasum());

                        GpgPublicKeys gpgPublicKeys = new GpgPublicKeys();
                        gpgPublicKeys.setKey_id(implementationEdge.getNode().getKeyId());
                        gpgPublicKeys.setAscii_armor(implementationEdge.getNode().getAsciiArmor());
                        gpgPublicKeys.setTrust_signature(implementationEdge.getNode().getTrustSignature());
                        gpgPublicKeys.setSource(implementationEdge.getNode().getSource());
                        gpgPublicKeys.setSource_url(implementationEdge.getNode().getSourceUrl());

                        SigningKeys signingKeys = new SigningKeys();
                        signingKeys.setGpg_public_keys(List.of(gpgPublicKeys));

                        fileDTO.setSigning_keys(signingKeys);
                    });
                });
            });
        });

        return fileDTO;
    }
}
