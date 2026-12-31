package io.terrakube.registry.controller;

import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.model.module.ModuleDTO;
import io.terrakube.registry.controller.model.module.ModuleDetailsDTO;
import io.terrakube.registry.controller.model.module.VersionDTO;
import io.terrakube.registry.controller.model.module.VersionsDTO;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.service.module.ModuleService;
import io.terrakube.registry.service.module.ModulePreviewDownloads;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.SharedModuleAccess.Publication;
import io.terrakube.registry.service.module.SharedModuleAccess.Tag;
import io.terrakube.registry.service.module.SharedModuleDownloads;
import io.terrakube.registry.service.search.RegistryPathValidator;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/terraform/modules/v1")
public class ModuleWebServiceImpl {

    @Autowired
    ModuleService moduleService;

    @Autowired
    StorageService storageService;

    @Autowired(required = false)
    ModuleDownloadTicketService ticketService;

    @Autowired(required = false)
    ModuleAuthorizationService moduleAuthorizationService;

    @Autowired
    ModuleInspectorService moduleInspectorService;

    @Autowired
    SharedModuleDownloads sharedModules;

    @Autowired
    ModulePreviewDownloads previews;

    @Autowired(required = false)
    OpenRegistryProperties openRegistryProperties;

    public ModuleWebServiceImpl() {}

    public ModuleWebServiceImpl(ModuleService moduleService, StorageService storageService,
                                ModuleDownloadTicketService ticketService,
                                ModuleAuthorizationService moduleAuthorizationService) {
        this(moduleService, storageService, ticketService, moduleAuthorizationService, null);
    }

    public ModuleWebServiceImpl(ModuleService moduleService, StorageService storageService,
                                ModuleDownloadTicketService ticketService,
                                ModuleAuthorizationService moduleAuthorizationService,
                                ModuleInspectorService moduleInspectorService) {
        this.moduleService = moduleService;
        this.storageService = storageService;
        this.ticketService = ticketService;
        this.moduleAuthorizationService = moduleAuthorizationService;
        this.moduleInspectorService = moduleInspectorService;
    }

    @GetMapping(value = "/{organization}/{module}/{provider}/versions", produces = "application/json")
    public ResponseEntity<ModuleDTO> searchModuleVersions(
            @PathVariable String organization,
            @PathVariable String module,
            @PathVariable String provider,
            Authentication authentication) {
        if (!canReadOrganization(authentication, organization)) {
            if (sharedModules != null) {
                var versions = sharedModules.versions(authentication, new Address(organization, module, provider));
                if (versions.isPresent()) {
                    return versionList(versions.get());
                }
            }
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, module, provider)) {
            return ResponseEntity.notFound().build();
        }

        return versionList(moduleService.getAvailableVersions(organization, module, provider));
    }

    private boolean canReadOrganization(Authentication authentication, String organization) {
        return moduleAuthorizationService != null && moduleAuthorizationService.isAuthorized(authentication, organization);
    }

    private Publication publication(String organization, String module, String provider, String version) {
        return sharedModules == null
                ? new Publication(moduleService.isVersionRemoved(organization, module, provider, version), null)
                : sharedModules.publication(new Address(organization, module, provider), version);
    }

    private ResponseEntity<ModuleDTO> versionList(List<String> versions) {
        VersionsDTO versionsDTO = new VersionsDTO();
        List<VersionDTO> versionDTOList = new ArrayList<>();
        for (String availableVersion : versions) {
            VersionDTO version = new VersionDTO();
            version.setVersion(availableVersion);

            versionDTOList.add(version);
        }
        versionsDTO.setVersions(versionDTOList);
        ModuleDTO moduleDTO = new ModuleDTO();
        moduleDTO.setModules(Arrays.asList(versionsDTO));
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization").body(moduleDTO);
    }

    @GetMapping(value = "/{organization}/{module}/{provider}/{version}/download", produces = "application/json")
    public ResponseEntity<ModuleDTO> getModuleVersionPath(
            @PathVariable String organization,
            @PathVariable String module,
            @PathVariable String provider,
            @PathVariable String version,
            Authentication authentication) {
        if (!canReadOrganization(authentication, organization)) {
            if (sharedModules != null) {
                var path = sharedModules.downloadPath(authentication, new Address(organization, module, provider), version);
                if (path.isPresent()) {
                    return downloadResponse(path.get(), organization, module, provider);
                }
            }
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, module, provider)
                || !RegistryPathValidator.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }

        if (previews != null) {
            var path = previews.downloadPath(authentication, new Address(organization, module, provider), version);
            if (path.isPresent()) {
                return downloadResponse(path.get(), organization, module, provider);
            }
        }
        Publication publication = publication(organization, module, provider, version);
        if (publication.removed()) {
            // Terraform picked it from this replica's cached list; refresh the list so the next run picks another.
            moduleService.evictAvailableVersions(organization, module, provider);
            return ResponseEntity.notFound().build();
        }

        if (publication.tag() != null) {
            Tag tag = publication.tag();
            sharedModules.preparePublisher(tag);
            String location = directStorageUrl(organization, module, provider, version, tag)
                    .map(URI::toString).orElseGet(() -> sharedModules.publisherTicketUrl(tag));
            return downloadResponse(location, organization, module, provider);
        }
        String downloadPath = moduleService.getModuleVersionPath(organization, module, provider, version);
        Optional<URI> directUrl = directStorageUrl(organization, module, provider, version, null);
        if (directUrl.isPresent()) {
            downloadPath = directUrl.get().toString();
        } else if (ticketService != null) {
            String ticket = ticketService.generateTicket(organization, module, provider, version);
            downloadPath = downloadPath.contains("?") ?
                    downloadPath + "&ticket=" + ticket :
                    downloadPath + "?ticket=" + ticket;
        }

        return downloadResponse(downloadPath, organization, module, provider);
    }

    private ResponseEntity<ModuleDTO> downloadResponse(String downloadPath, String organization,
            String module, String provider) {
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.set("X-Terraform-Get", downloadPath);
        responseHeaders.set("Access-Control-Expose-Headers", "X-Terraform-Get");
        moduleService.updateModuleDownloadCount(organization, module, provider);
        return ResponseEntity.noContent().headers(responseHeaders).cacheControl(CacheControl.noStore()).build();
    }

    /** Presigned storage URL for X-Terraform-Get, only when enabled; empty keeps the ticket flow. */
    private Optional<URI> directStorageUrl(String organization, String module, String provider, String version, Tag tag) {
        if (openRegistryProperties == null || !openRegistryProperties.isDirectStorageDownload()) {
            return Optional.empty();
        }
        try {
            return tag == null ? storageService.getPresignedDownloadUrl(organization, module, provider, version)
                    : storageService.presignObject(tag.key());
        } catch (StorageUnavailableException e) {
            log.warn("Presign failed for {}/{}/{}/{}, falling back to the registry download URL",
                    organization, module, provider, version);
            return Optional.empty();
        }
    }

    /** Inputs, outputs, resources and submodules of one module version, parsed server-side. */
    @GetMapping(value = "/{organization}/{module}/{provider}/{version}/details", produces = "application/json")
    public ResponseEntity<ModuleDetailsDTO> getModuleDetails(@PathVariable String organization, @PathVariable String module, @PathVariable String provider, @PathVariable String version,
                                                             @RequestParam(required = false, defaultValue = "") String submodule,
                                                             Authentication authentication) {
        if (!canReadOrganization(authentication, organization)) {
            if (sharedModules != null) {
                var zip = sharedModules.archive(authentication, new Address(organization, module, provider), version);
                if (zip.isPresent()) {
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                            .body(ModuleInspectorService.inspectArchive(zip.get(), submodule));
                }
            }
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, module, provider)
                || !RegistryPathValidator.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }

        if (previews != null) {
            var zip = previews.archive(authentication, new Address(organization, module, provider), version);
            if (zip.isPresent()) {
                return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(ModuleInspectorService.inspectArchive(new ByteArrayInputStream(zip.get()), submodule));
            }
        }
        Publication publication = publication(organization, module, provider, version);
        if (publication.removed()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization")
                .body(publication.tag() == null
                        ? moduleInspectorService.details(organization, module, provider, version, submodule)
                        : sharedModules.publisherDetails(organization, module, provider, publication.tag(), submodule));
    }

    @GetMapping(value = "/download/{organizationName}/{moduleName}/{providerName}/{version}/module.zip")
    public ResponseEntity<?> getModuleZip(
            @PathVariable String organizationName,
            @PathVariable String moduleName,
            @PathVariable String providerName,
            @PathVariable String version,
            @RequestParam(name = "ticket", required = false) String ticket,
            Authentication authentication,
            HttpServletRequest request) {
        // The ETag filter maps this path too; without this it would hold the whole archive in memory.
        ShallowEtagHeaderFilter.disableContentCaching(request);

        var address = new Address(organizationName, moduleName, providerName);
        if (ticket != null && ticket.startsWith("preview.")) {
            return previewArchive(previews == null ? Optional.empty() : previews.redeem(ticket, address, version));
        }
        if (ticket != null && ticket.startsWith("tag.")) {
            var tag = sharedModules == null ? Optional.<Tag>empty() : sharedModules.redeemPublisher(ticket, address, version);
            return tag.isPresent() ? publisherZip(tag.get()) : ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (ticket != null && ticket.startsWith("shared.")) {
            return sharedArchive(sharedModules == null ? Optional.empty() : sharedModules.redeem(ticket,
                    new Address(organizationName, moduleName, providerName), version));
        }
        if (ticket != null && !ticket.isBlank()) {
            if (ticketService == null || !ticketService.validateTicket(ticket, organizationName, moduleName, providerName, version)) {
                log.warn("Invalid, expired, or version-mismatched download ticket for {}/{}/{}/{}",
                        organizationName, moduleName, providerName, version);
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
        } else {
            if (!canReadOrganization(authentication, organizationName)) {
                return sharedArchive(sharedModules == null ? Optional.empty() : sharedModules.archive(authentication,
                        new Address(organizationName, moduleName, providerName), version));
            }
        }
        if (!RegistryPathValidator.isValidIdentifiers(organizationName, moduleName, providerName)
                || !RegistryPathValidator.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }

        if (previews != null) {
            if (ticket == null || ticket.isBlank()) {
                var zip = previews.archive(authentication, address, version);
                if (zip.isPresent()) {
                    return previewArchive(zip);
                }
            } else if (previews.isSnapshot(address, version)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
        }
        Publication publication = publication(organizationName, moduleName, providerName, version);
        if (publication.removed()) {
            // Terraform picked it from this replica's cached list; refresh the list so the next run picks another.
            moduleService.evictAvailableVersions(organizationName, moduleName, providerName);
            return ResponseEntity.notFound().build();
        }
        if (publication.tag() != null) {
            return publisherZip(publication.tag());
        }
        Optional<URI> presignedDownloadUrl = storageService.getPresignedDownloadUrl(organizationName, moduleName, providerName, version);
        if (presignedDownloadUrl.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).location(presignedDownloadUrl.get())
                    .cacheControl(CacheControl.noStore()).build();
        }

        byte[] data = storageService.downloadModule(organizationName, moduleName, providerName, version);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM).body(data);
    }

    private ResponseEntity<?> publisherZip(Tag tag) {
        sharedModules.preparePublisher(tag);
        var presigned = storageService.presignObject(tag.key());
        if (presigned.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).location(presigned.get())
                    .cacheControl(CacheControl.noStore()).build();
        }
        return sharedArchive(Optional.of(sharedModules.publisherArchive(tag)));
    }

    private ResponseEntity<byte[]> previewArchive(Optional<byte[]> archive) {
        return archive.map(data -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(data))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.FORBIDDEN).build());
    }

    private ResponseEntity<InputStreamResource> sharedArchive(Optional<InputStream> archive) {
        return archive.map(data -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(new InputStreamResource(data)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.FORBIDDEN).build());
    }
}
