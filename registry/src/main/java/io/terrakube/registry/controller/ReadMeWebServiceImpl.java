package io.terrakube.registry.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.module.SharedModuleAccess.Publication;
import io.terrakube.registry.service.module.SharedModuleDownloads;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.registry.controller.model.ReadMe;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleService;
import io.terrakube.registry.service.module.ModulePreviewDownloads;
import io.terrakube.registry.service.ReadMeServiceImpl;
import io.terrakube.registry.service.search.RegistryPathValidator;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;

@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/terraform/readme/v1")
public class ReadMeWebServiceImpl {

    private final ModuleService moduleService;
    private final ReadMeServiceImpl readMeService;
    private final StorageService storageService;
    private final ModuleAuthorizationService moduleAuthorizationService;

    @Autowired
    SharedModuleDownloads sharedModules;

    @Autowired
    ModulePreviewDownloads previews;

    @GetMapping(value = "/{organization}/{module}/{provider}/{version}/download", produces = "application/json")
    public ResponseEntity<ReadMe> getModuleVersionPath(
            @PathVariable String organization,
            @PathVariable String module,
            @PathVariable String provider,
            @PathVariable String version,
            Authentication authentication) {
        if (moduleAuthorizationService == null || !moduleAuthorizationService.isAuthorized(authentication, organization)) {
            if (sharedModules != null) {
                var archive = sharedModules.archive(authentication, new Address(organization, module, provider), version);
                if (archive.isPresent()) {
                    ReadMe shared = new ReadMe();
                    shared.setContent(ModuleInspectorService.inspectArchive(archive.get(), "").readme());
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(shared);
                }
            }
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, module, provider)
                || !RegistryPathValidator.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }

        if (previews != null) {
            var archive = previews.archive(authentication, new Address(organization, module, provider), version);
            if (archive.isPresent()) {
                ReadMe preview = new ReadMe();
                preview.setContent(ModuleInspectorService.inspectArchive(new ByteArrayInputStream(archive.get()), "").readme());
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(preview);
            }
        }
        Publication publication = sharedModules == null
                ? new Publication(moduleService.isVersionRemoved(organization, module, provider, version), null)
                : sharedModules.publication(new Address(organization, module, provider), version);
        if (publication.removed()) {
            // Terraform picked it from this replica's cached list; refresh the list so the next run picks another.
            moduleService.evictAvailableVersions(organization, module, provider);
            return ResponseEntity.notFound().build();
        }
        ReadMe readMe = new ReadMe();
        if (publication.tag() != null) {
            readMe.setUrl(sharedModules.publisherUrl(publication.tag()));
            readMe.setContent(ModuleInspectorService.inspectArchive(
                    sharedModules.publisherArchive(publication.tag()), "").readme());
            return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization").body(readMe);
        }
        String moduleURL = moduleService.getModuleVersionPath(organization, module, provider, version);
        readMe.setUrl(moduleURL);
        readMe.setContent(readMeService.getContent(new ByteArrayInputStream(storageService.downloadModule(organization, module, provider, version))));
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization").body(readMe);
    }
}
