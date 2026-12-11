package io.terrakube.api.plugin.provider.publish;

import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.provider.Provider;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Publishing endpoint for hosted providers (docs/ops/registry-provider-publishing.md). One release file per {@code PUT}, raw body,
 * named as release tooling names it. Everything that can be checked without the body is checked first, in this
 * order: path values, declared size, the caller's permission, the provider; only then is the body read.
 */
@RestController
@RequestMapping("/provider/v1")
@RequiredArgsConstructor
public class ProviderPublishController {

    private static final Pattern ORGANIZATION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    private final ProviderPublishAccess access;
    private final ProviderPublishService publishService;
    private final ProviderDocumentationService documentationService;
    private final ProviderRepository providerRepository;

    @PutMapping(value = "/organization/{organization}/provider/{provider}/version/{version}/file/{filename:.+}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> uploadFile(@PathVariable("organization") String organizationName,
                                                          @PathVariable("provider") String providerName,
                                                          @PathVariable("version") String versionNumber,
                                                          @PathVariable("filename") String fileName,
                                                          HttpServletRequest request,
                                                          Authentication authentication) throws IOException {
        validatePath(organizationName, providerName, versionNumber);
        ReleaseFileName file = ReleaseFileName.parse(providerName, versionNumber, fileName);
        long limit = publishService.limitFor(file.role());
        if (request.getContentLengthLong() > limit) {
            throw ProviderPublishException.tooLarge("file_too_large", limit, fileName, fileName);
        }
        Provider provider = hostedProvider(access.authorize(authentication, organizationName), providerName);

        ProviderPublishService.Outcome outcome = publishService.publish(provider, versionNumber, file, request.getInputStream());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("provider", providerName);
        data.put("version", versionNumber);
        data.put("file", fileName);
        data.put("role", file.role().name().toLowerCase(java.util.Locale.ROOT));
        if (file.os() != null) {
            data.put("os", file.os());
            data.put("arch", file.arch());
        }
        data.put("sizeBytes", outcome.sizeBytes());
        data.put("result", outcome.result().name());
        data.put("versionState", outcome.versionState().name());
        data.put("warnings", outcome.warnings());
        return ResponseEntity.status(outcome.status()).body(Map.of("data", data));
    }

    /** Uploads or replaces the documentation set of a version: a zip archive of the docs directory. */
    @PutMapping(value = "/organization/{organization}/provider/{provider}/version/{version}/documentation",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> uploadDocumentation(@PathVariable("organization") String organizationName,
                                                                   @PathVariable("provider") String providerName,
                                                                   @PathVariable("version") String versionNumber,
                                                                   HttpServletRequest request,
                                                                   Authentication authentication) throws IOException {
        validatePath(organizationName, providerName, versionNumber);
        long limit = documentationService.archiveLimit();
        if (request.getContentLengthLong() > limit) {
            throw new ProviderPublishException(HttpStatus.CONTENT_TOO_LARGE, "documentation_too_large",
                    "The archive is larger than the limit of " + ProviderPublishException.humanBytes(limit) + " ("
                            + limit + " bytes).", null);
        }
        Provider provider = hostedProvider(access.authorize(authentication, organizationName), providerName);

        ProviderDocumentationService.Result result =
                documentationService.publish(provider, versionNumber, request.getInputStream());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("provider", providerName);
        data.put("version", versionNumber);
        data.put("pageCount", result.pageCount());
        data.put("totalBytes", result.totalBytes());
        data.put("skipped", result.skipped());
        return ResponseEntity.status(result.replaced() ? HttpStatus.OK : HttpStatus.CREATED).body(Map.of("data", data));
    }

    static void validatePath(String organizationName, String providerName, String versionNumber) {
        if (organizationName == null || !ORGANIZATION.matcher(organizationName).matches()) {
            throw ProviderPublishException.badRequest("invalid_name",
                    "\"" + organizationName + "\" is not a valid organization name.", null);
        }
        if (!ProviderNames.isValidHostedName(providerName)) {
            throw ProviderPublishException.badRequest("invalid_name",
                    "\"" + providerName + "\" is not a valid provider name. " + ProviderNames.hostedNameRule(), null);
        }
        if (!ReleaseFileName.isValidVersion(versionNumber)) {
            throw ProviderPublishException.badRequest("invalid_version", "\"" + versionNumber
                    + "\" is not a semantic version such as 1.2.3 (no leading v, at most "
                    + ReleaseFileName.MAX_VERSION_LENGTH + " characters).", null);
        }
    }

    Provider hostedProvider(Organization organization, String providerName) {
        Provider provider = providerRepository.findByOrganizationIdAndName(organization.getId(), providerName)
                .orElseThrow(() -> new ProviderPublishException(HttpStatus.NOT_FOUND, "provider_not_found",
                        "Organization " + organization.getName() + " has no provider named " + providerName
                                + ". Create it as a custom provider first.", null));
        if (!provider.isHosted()) {
            throw ProviderPublishException.conflict("provider_not_hosted", "Provider " + providerName
                    + " is not a custom provider: its files are not stored by Terrakube.", null);
        }
        return provider;
    }
}
