package io.terrakube.registry.controller;

import io.terrakube.registry.controller.model.provider.FileDTO;
import io.terrakube.registry.controller.model.provider.VersionsDTO;
import io.terrakube.registry.controller.model.provider.VersionDTO;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.service.provider.ProviderService;
import io.terrakube.registry.service.search.RegistryPathValidator;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@RestController
@RequestMapping("/terraform/providers/v1")
public class ProviderWebServiceImpl {

    // The standard release file names: the package, the checksums file and its detached signature.
    // Name and version hold no underscore, so splitting at the first two is unambiguous; each piece is checked on its own.
    private static final Pattern RELEASE_FILE = Pattern.compile("terraform-provider-([^_]++)_([^_]++)_(.++)");
    private static final Pattern PROVIDER_NAME = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?");
    private static final Pattern RELEASE_SUFFIX = Pattern.compile("[a-z0-9]++_[a-z0-9]++\\.zip|SHA256SUMS(?:\\.sig)?+");
    // Semantic Versioning 2.0.0: MAJOR.MINOR.PATCH, then optional -pre-release and +build, each dot-separated identifiers.
    private static final Pattern VERSION_CORE = Pattern.compile("(?:0|[1-9]\\d*+)\\.(?:0|[1-9]\\d*+)\\.(?:0|[1-9]\\d*+)");
    private static final Pattern VERSION_IDENTIFIERS = Pattern.compile("[0-9A-Za-z-]++(?:\\.[0-9A-Za-z-]++)*+");
    private static final int MAX_FILENAME_LENGTH = 255;

    private final ProviderService providerService;
    private final ModuleAuthorizationService moduleAuthorizationService;
    private final StorageService storageService;
    private final ModuleDownloadTicketService ticketService;

    // A missing authorization or ticket service is not a startup error: the endpoints answer 403/503 instead.
    public ProviderWebServiceImpl(ProviderService providerService, @Nullable ModuleAuthorizationService moduleAuthorizationService,
            StorageService storageService, @Nullable ModuleDownloadTicketService ticketService) {
        this.providerService = providerService;
        this.moduleAuthorizationService = moduleAuthorizationService;
        this.storageService = storageService;
        this.ticketService = ticketService;
    }

    @GetMapping(value = "/{organization}/{provider}/versions", produces = "application/json")
    public ResponseEntity<VersionsDTO> searchModuleVersions(
            @PathVariable String organization,
            @PathVariable String provider,
            Authentication authentication) {
        if (moduleAuthorizationService == null || !moduleAuthorizationService.isAuthorized(authentication, organization)) {
            log.warn("Unauthorized access to provider versions for {}/{}", organization, provider);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, provider)) {
            return ResponseEntity.notFound().build();
        }
        List<VersionDTO> versionDTOList = providerService.getAvailableVersions(organization, provider);
        VersionsDTO versionsDTO = new VersionsDTO();
        versionsDTO.setVersions(versionDTOList);
        // Warnings are informational: failing to load them must never break terraform init (and is not cached).
        try {
            versionsDTO.setWarnings(providerService.getWarnings(organization, provider));
        } catch (RuntimeException e) {
            log.warn("Failed to load version warnings for provider {}/{}: {}", organization, provider, e.getMessage());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization").body(versionsDTO);
    }

    @GetMapping(value = "/{organization}/{provider}/{version}/download/{os}/{arch}", produces = "application/json")
    public ResponseEntity<FileDTO> getModuleVersionPath(
            @PathVariable String organization,
            @PathVariable String provider,
            @PathVariable String version,
            @PathVariable String os,
            @PathVariable String arch,
            Authentication authentication) {
        if (moduleAuthorizationService == null || !moduleAuthorizationService.isAuthorized(authentication, organization)) {
            log.warn("Unauthorized access to provider download for {}/{}/{}", organization, provider, version);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!RegistryPathValidator.isValidIdentifiers(organization, provider, os, arch)
                || !RegistryPathValidator.isValidVersion(version)) {
            return ResponseEntity.notFound().build();
        }
        FileDTO fileDTO = providerService.getFileInformation(organization, provider, version, os, arch);
        if (fileDTO.getFilename() == null) {
            return ResponseEntity.notFound().build();
        }
        if (fileDTO.isHosted()) {
            if (ticketService == null) {
                log.error("No ticket service: cannot serve hosted provider {}/{}/{}", organization, provider, version);
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
            }
            // no-store: the URLs carry tickets, which are made here, after the cached lookup.
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(withTicketedUrls(fileDTO));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).varyBy("Authorization").body(fileDTO);
    }

    /**
     * One stored release file of a hosted provider. Public in the security chain because the CLIs send no
     * credentials here: the ticket authorizes the request. Stateless: the path is the storage key, so there
     * is no lookup, and without a valid ticket storage is not touched.
     */
    @GetMapping("/files/{organizationId}/{providerId}/{versionId}/{filename}")
    public ResponseEntity<Resource> getProviderFile(
            @PathVariable String organizationId,
            @PathVariable String providerId,
            @PathVariable String versionId,
            @PathVariable String filename,
            @RequestParam(name = "ticket", required = false) String ticket,
            HttpServletRequest request) {
        // The ETag filter maps this path too; without this it would hold the whole package in memory.
        ShallowEtagHeaderFilter.disableContentCaching(request);

        if (!isUuid(organizationId) || !isUuid(providerId) || !isUuid(versionId) || !isReleaseFile(filename)) {
            return ResponseEntity.notFound().build();
        }
        if (ticketService == null
                || !ticketService.validateProviderFileTicket(ticket, organizationId, providerId, versionId, filename)) {
            log.warn("Rejected provider file request without a valid ticket for {}/{}/{}/{}",
                    organizationId, providerId, versionId, filename);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        String key = String.join("/", "providers", organizationId, providerId, versionId, filename);
        Optional<URI> presigned = storageService.presignObject(key);
        if (presigned.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND).location(presigned.get()).cacheControl(CacheControl.noStore()).build();
        }
        return storageService.readObject(key)
                .<ResponseEntity<Resource>>map(in -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .contentType(contentType(filename)).body(new InputStreamResource(in)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // A copy, so the cached value never holds a ticket. The URLs are relative to .../{version}/download/{os}/{arch}.
    private FileDTO withTicketedUrls(FileDTO cached) {
        FileDTO response = new FileDTO();
        response.setProtocols(cached.getProtocols());
        response.setOs(cached.getOs());
        response.setArch(cached.getArch());
        response.setFilename(cached.getFilename());
        response.setShasum(cached.getShasum());
        response.setSigning_keys(cached.getSigning_keys());
        response.setDownload_url(ticketedUrl(cached, cached.getFilename()));
        response.setShasums_url(ticketedUrl(cached, cached.getShasumsFilename()));
        response.setShasums_signature_url(ticketedUrl(cached, cached.getShasumsFilename() + ".sig"));
        return response;
    }

    private String ticketedUrl(FileDTO file, String filename) {
        String ticket = ticketService.createProviderFileTicket(file.getOrganizationId(), file.getProviderId(),
                file.getVersionId(), filename);
        return "../../../../../files/" + file.getOrganizationId() + "/" + file.getProviderId() + "/"
                + file.getVersionId() + "/" + filename + "?ticket=" + ticket;
    }

    private static boolean isUuid(String value) {
        try {
            // Only the canonical lowercase form: it is the one in the storage key and the ticket.
            return value != null && UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static boolean isReleaseFile(String filename) {
        if (filename == null || filename.length() > MAX_FILENAME_LENGTH) {
            return false;
        }
        Matcher parts = RELEASE_FILE.matcher(filename);
        return parts.matches()
                && PROVIDER_NAME.matcher(parts.group(1)).matches()
                && isSemanticVersion(parts.group(2))
                && RELEASE_SUFFIX.matcher(parts.group(3)).matches();
    }

    // The pre-release cannot hold a '+', so the first '+' starts the build; the core holds no '-'.
    private static boolean isSemanticVersion(String version) {
        int plus = version.indexOf('+');
        String withoutBuild = plus < 0 ? version : version.substring(0, plus);
        int dash = withoutBuild.indexOf('-');
        String core = dash < 0 ? withoutBuild : withoutBuild.substring(0, dash);
        return VERSION_CORE.matcher(core).matches()
                && (dash < 0 || VERSION_IDENTIFIERS.matcher(withoutBuild.substring(dash + 1)).matches())
                && (plus < 0 || VERSION_IDENTIFIERS.matcher(version.substring(plus + 1)).matches());
    }

    private static MediaType contentType(String filename) {
        if (filename.endsWith(".zip")) {
            return MediaType.parseMediaType("application/zip");
        }
        if (filename.endsWith("_SHA256SUMS")) {
            return MediaType.TEXT_PLAIN;
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
