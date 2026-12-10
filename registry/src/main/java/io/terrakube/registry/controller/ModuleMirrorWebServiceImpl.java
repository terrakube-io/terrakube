package io.terrakube.registry.controller;

import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.model.module.ModuleDTO;
import io.terrakube.registry.controller.model.module.VersionDTO;
import io.terrakube.registry.controller.model.module.VersionsDTO;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.mirror.MirrorBusyException;
import io.terrakube.registry.service.mirror.MirrorUpstreamException;
import io.terrakube.registry.service.mirror.ModuleMirrorService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.ShallowEtagHeaderFilter;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Module registry protocol for the modules of an upstream registry, scoped to one organization. Point the upstream
 * host's {@code modules.v1} at {@code <registry>/terraform/modules/mirror/v1/<org>/<hostname>/}.
 * See docs/ops/registry-module-mirror.md.
 */
@Slf4j
@RestController
@RequestMapping("/terraform/modules/mirror/v1/{organization}/{hostname}/{namespace}/{name}/{provider}")
public class ModuleMirrorWebServiceImpl {

    private final ModuleMirrorService mirrorService;
    private final StorageService storageService;
    private final ModuleDownloadTicketService ticketService;
    private final ModuleAuthorizationService moduleAuthorizationService;
    private final OpenRegistryProperties openRegistryProperties;

    public ModuleMirrorWebServiceImpl(ModuleMirrorService mirrorService, StorageService storageService,
            ModuleDownloadTicketService ticketService, ModuleAuthorizationService moduleAuthorizationService,
            OpenRegistryProperties openRegistryProperties) {
        this.mirrorService = mirrorService;
        this.storageService = storageService;
        this.ticketService = ticketService;
        this.moduleAuthorizationService = moduleAuthorizationService;
        this.openRegistryProperties = openRegistryProperties;
    }

    @GetMapping(value = "/versions", produces = "application/json")
    public ResponseEntity<ModuleDTO> versions(@PathVariable String organization, @PathVariable String hostname,
            @PathVariable String namespace, @PathVariable String name, @PathVariable String provider,
            Authentication authentication) {
        if (!mirrorService.isEnabled() || !ModuleMirrorService.isValidModule(hostname, namespace, name, provider)) {
            return ResponseEntity.notFound().build();
        }
        if (!isAuthorized(authentication, organization)) {
            log.warn("Unauthorized module mirror versions request for {}/{}/{}/{}/{}", organization, hostname, namespace, name, provider);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Optional<List<String>> versions = mirrorService.versions(hostname, namespace, name, provider);
        if (versions.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        VersionsDTO versionsDTO = new VersionsDTO();
        versionsDTO.setVersions(versions.get().stream().map(value -> {
            VersionDTO version = new VersionDTO();
            version.setVersion(value);
            return version;
        }).toList());
        ModuleDTO body = new ModuleDTO();
        body.setModules(List.of(versionsDTO));
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).body(body);
    }

    @GetMapping("/{version}/download")
    public ResponseEntity<Void> download(@PathVariable String organization, @PathVariable String hostname,
            @PathVariable String namespace, @PathVariable String name, @PathVariable String provider,
            @PathVariable String version, Authentication authentication) {
        if (!mirrorService.isEnabled() || !ModuleMirrorService.isValidModule(hostname, namespace, name, provider)
                || !ModuleMirrorService.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }
        if (!isAuthorized(authentication, organization)) {
            log.warn("Unauthorized module mirror download request for {}/{}/{}/{}/{}/{}", organization, hostname,
                    namespace, name, provider, version);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Optional<String> subdir = mirrorService.ensureStored(hostname, namespace, name, provider, version);
        if (subdir.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        // Absolute, like the module.zip URL of published modules: a subdirectory goes after the archive path
        // (go-getter's "archive.zip//subdir?query" form), and relative resolution would collapse its "//".
        String url = openRegistryProperties.getHostname() + "/terraform/modules/mirror/v1/"
                + UriUtils.encodePathSegment(organization, StandardCharsets.UTF_8) + "/"
                + hostname + "/" + namespace + "/" + name + "/" + provider + "/" + version + "/module.zip"
                + (subdir.get().isEmpty() ? "" : "//" + subdir.get())
                + "?ticket=" + ticketService.generateModuleMirrorTicket(organization, hostname, namespace, name, provider, version);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Terraform-Get", url);
        headers.set("Access-Control-Expose-Headers", "X-Terraform-Get");
        return ResponseEntity.noContent().headers(headers).cacheControl(CacheControl.noStore()).build();
    }

    /** Public in the security chain because clients send no credentials here; needs a ticket or an authorized token. */
    @GetMapping("/{version}/module.zip")
    public ResponseEntity<Resource> archive(@PathVariable String organization, @PathVariable String hostname,
            @PathVariable String namespace, @PathVariable String name, @PathVariable String provider,
            @PathVariable String version, @RequestParam(name = "ticket", required = false) String ticket,
            Authentication authentication, HttpServletRequest request) {
        ShallowEtagHeaderFilter.disableContentCaching(request);
        if (!mirrorService.isEnabled() || !ModuleMirrorService.isValidModule(hostname, namespace, name, provider)
                || !ModuleMirrorService.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }
        boolean allowed = ticket != null && !ticket.isBlank()
                ? ticketService.validateModuleMirrorTicket(ticket, organization, hostname, namespace, name, provider, version)
                : isAuthorized(authentication, organization);
        if (!allowed) {
            log.warn("Rejected module mirror archive request for {}/{}/{}/{}/{}/{}", organization, hostname, namespace,
                    name, provider, version);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String key = mirrorService.archiveKey(hostname, namespace, name, provider, version);
        Optional<URI> presigned = storageService.presignObject(key);
        if (presigned.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).location(presigned.get()).cacheControl(CacheControl.noStore()).build();
        }
        return storageService.readObject(key)
                .<ResponseEntity<Resource>>map(in -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .contentType(MediaType.parseMediaType("application/zip")).body(new InputStreamResource(in)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @ExceptionHandler(MirrorUpstreamException.class)
    public ResponseEntity<Void> upstreamFailed(MirrorUpstreamException exception) {
        log.warn("Module mirror upstream failure: {}", exception.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }

    @ExceptionHandler(MirrorBusyException.class)
    public ResponseEntity<Void> busy(MirrorBusyException exception) {
        log.warn("Module mirror busy: {}", exception.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "10").build();
    }

    private boolean isAuthorized(Authentication authentication, String organization) {
        return moduleAuthorizationService.isAuthorized(authentication, organization);
    }
}
