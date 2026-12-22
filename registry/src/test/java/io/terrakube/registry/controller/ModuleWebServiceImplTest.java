package io.terrakube.registry.controller;

import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.model.module.ModuleDetailsDTO;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.ModuleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import io.terrakube.registry.service.module.ModuleAuthorizationService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Standalone MockMvc test (no full Spring context / WireMock) covering the module.zip endpoint's
// two branches added by the module-download resilience design: redirecting to a presigned S3 URL
// when the storage backend supports it, and mapping a storage failure to a retryable 503 rather
// than an opaque 500 or an ambiguous empty body.
class ModuleWebServiceImplTest {

    private ModuleService moduleService;
    private StorageService storageService;
    private ModuleAuthorizationService moduleAuthorizationService;
    private ModuleInspectorService moduleInspectorService;
    private ModuleWebServiceImpl controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        moduleService = mock(ModuleService.class);
        storageService = mock(StorageService.class);
        moduleAuthorizationService = mock(ModuleAuthorizationService.class);
        when(moduleAuthorizationService.isAuthorized(any(), any())).thenReturn(true);
        moduleInspectorService = mock(ModuleInspectorService.class);
        when(moduleService.isVersionRemoved("org", "module", "aws", "2.0.0")).thenReturn(true);

        controller = new ModuleWebServiceImpl();
        controller.moduleService = moduleService;
        controller.storageService = storageService;
        controller.moduleAuthorizationService = moduleAuthorizationService;
        controller.moduleInspectorService = moduleInspectorService;

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new StorageExceptionHandler())
                .build();
    }

    @Test
    void redirectsToPresignedUrlWhenStorageProvidesOne() throws Exception {
        URI presignedUrl = URI.create("https://test-bucket.s3.amazonaws.com/registry/org/module/aws/1.0.0/module.zip?X-Amz-Signature=redacted");
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0"))
                .thenReturn(Optional.of(presignedUrl));

        mockMvc.perform(get("/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", presignedUrl.toString()))
                .andExpect(header().string("Cache-Control", "no-store"));

        verify(storageService).getPresignedDownloadUrl("org", "module", "aws", "1.0.0");
        verifyNoMoreInteractions(storageService);
    }

    @Test
    void proxiesBytesWhenNoPresignedUrlAvailable() throws Exception {
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0"))
                .thenReturn(Optional.empty());
        byte[] zipBytes = "zip-content".getBytes();
        when(storageService.downloadModule("org", "module", "aws", "1.0.0")).thenReturn(zipBytes);

        mockMvc.perform(get("/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip"))
                .andExpect(status().isOk());

        verify(storageService).downloadModule("org", "module", "aws", "1.0.0");
    }

    // ShallowEtagHeaderFilter maps /terraform/modules/v1/* and would otherwise buffer the whole archive.
    @Test
    void zipIsNotBufferedByTheEtagFilter() throws Exception {
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0")).thenReturn(Optional.empty());
        when(storageService.downloadModule("org", "module", "aws", "1.0.0")).thenReturn("zip-content".getBytes());
        MockMvc filtered = MockMvcBuilders
                .standaloneSetup(new ModuleWebServiceImpl(moduleService, storageService, null, moduleAuthorizationService))
                .addFilters(new ShallowEtagHeaderFilter())
                .build();

        MvcResult result = filtered.perform(get("/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("ETag"))
                .andReturn();

        // The attribute ShallowEtagHeaderFilter.disableContentCaching sets.
        assertThat(result.getRequest().getAttribute(ShallowEtagHeaderFilter.class.getName() + ".STREAMING"))
                .isEqualTo(true);
    }

    @Test
    void returnsRetryableErrorWhenStorageUnavailable() throws Exception {
        when(storageService.getPresignedDownloadUrl(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new StorageUnavailableException("boom", new RuntimeException("s3 timeout")));

        mockMvc.perform(get("/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"));
    }

    @Test
    void detailsEndpointReturnsParsedModuleAndDefaultsSubmoduleToRoot() throws Exception {
        when(moduleInspectorService.details("org", "vpc", "aws", "1.0.0", ""))
                .thenReturn(new ModuleDetailsDTO(List.of("subnet"),
                        List.of(new ModuleDetailsDTO.Variable("cidr", "string", "VPC CIDR", "\"10.0.0.0/16\"")),
                        List.of(new ModuleDetailsDTO.Output("vpc_id", "The VPC id")),
                        List.of(new ModuleDetailsDTO.Resource("aws_vpc", "main")),
                        null));

        mockMvc.perform(get("/terraform/modules/v1/org/vpc/aws/1.0.0/details"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submodules[0]").value("subnet"))
                .andExpect(jsonPath("$.variables[0].name").value("cidr"))
                .andExpect(jsonPath("$.variables[0].defaultValue").value("\"10.0.0.0/16\""))
                .andExpect(jsonPath("$.outputs[0].description").value("The VPC id"))
                .andExpect(jsonPath("$.resources[0].type").value("aws_vpc"));

        verify(moduleInspectorService).details("org", "vpc", "aws", "1.0.0", "");
    }

    // Only removed versions are refused: a version this replica has not cached yet (just published) is served.
    @Test
    void servesDownloadPathForAvailableVersion() throws Exception {
        when(moduleService.getModuleVersionPath("org", "module", "aws", "1.0.0")).thenReturn("s3::path");

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Terraform-Get", "s3::path"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("ETag"));
        verify(moduleService, never()).getAvailableVersions(anyString(), anyString(), anyString());
    }

    private void enableDirectDownload() {
        OpenRegistryProperties properties = new OpenRegistryProperties();
        properties.setDirectStorageDownload(true);
        controller.openRegistryProperties = properties;
        controller.ticketService = mock(ModuleDownloadTicketService.class);
        when(controller.ticketService.generateTicket("org", "module", "aws", "1.0.0")).thenReturn("t1");
        when(moduleService.getModuleVersionPath("org", "module", "aws", "1.0.0"))
                .thenReturn("https://registry/module.zip");
    }

    @Test
    void directDownloadUsesPresignedUrlWithoutTicket() throws Exception {
        enableDirectDownload();
        URI presigned = URI.create("https://bucket.s3.amazonaws.com/registry/org/module/aws/1.0.0/module.zip?X-Amz-Signature=x");
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0")).thenReturn(Optional.of(presigned));

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Terraform-Get", presigned.toString()))
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(controller.ticketService, never()).generateTicket(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void directDownloadFallsBackToTicketUrlWhenPresignEmpty() throws Exception {
        enableDirectDownload();
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0")).thenReturn(Optional.empty());

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Terraform-Get", "https://registry/module.zip?ticket=t1"));
    }

    @Test
    void directDownloadFallsBackToTicketUrlWhenPresignFails() throws Exception {
        enableDirectDownload();
        when(storageService.getPresignedDownloadUrl("org", "module", "aws", "1.0.0"))
                .thenThrow(new StorageUnavailableException("boom", new RuntimeException()));

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Terraform-Get", "https://registry/module.zip?ticket=t1"));
    }

    @Test
    void directDownloadOffNeverPresigns() throws Exception {
        controller.openRegistryProperties = new OpenRegistryProperties();
        when(moduleService.getModuleVersionPath("org", "module", "aws", "1.0.0")).thenReturn("s3::path");

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(header().string("X-Terraform-Get", "s3::path"));
        verify(storageService, never()).getPresignedDownloadUrl(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void relativeDownloadUrlKeepsTicket() throws Exception {
        OpenRegistryProperties properties = new OpenRegistryProperties();
        properties.setRelativeDownloadUrls(true);
        controller.openRegistryProperties = properties;
        controller.ticketService = mock(ModuleDownloadTicketService.class);
        when(controller.ticketService.generateTicket("org", "module", "aws", "1.0.0")).thenReturn("t1");
        when(moduleService.getModuleVersionPath("org", "module", "aws", "1.0.0")).thenReturn("https://registry/module.zip");

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Terraform-Get",
                        "../../../../download/org/module/aws/1.0.0/module.zip?ticket=t1"));
    }

    @Test
    void removedVersionNeverPresigns() throws Exception {
        enableDirectDownload();
        when(moduleService.isVersionRemoved("org", "module", "aws", "1.0.0")).thenReturn(true);

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/download"))
                .andExpect(status().isNotFound());
        verify(storageService, never()).getPresignedDownloadUrl(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void removedVersionIsNotDownloadable() throws Exception {
        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/2.0.0/download"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/terraform/modules/v1/download/org/module/aws/2.0.0/module.zip"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/2.0.0/details"))
                .andExpect(status().isNotFound());
        verifyNoMoreInteractions(moduleInspectorService);
        verify(moduleService, never()).getModuleVersionPath(anyString(), anyString(), anyString(), anyString());
        verifyNoMoreInteractions(storageService);
        // Terraform only asks for a removed version when this replica's cached list still offers it.
        verify(moduleService, times(2)).evictAvailableVersions("org", "module", "aws");
    }

    @Test
    void unauthorizedAccessToDetailsIsForbidden() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), any())).thenReturn(false);

        mockMvc.perform(get("/terraform/modules/v1/org/module/aws/1.0.0/details"))
                .andExpect(status().isForbidden());

        verifyNoMoreInteractions(moduleInspectorService);
    }

    @Test
    void metadataIsPrivateAndAlwaysRevalidated() throws Exception {
        when(moduleService.getAvailableVersions("org", "module", "aws")).thenReturn(List.of("1.0.0"));
        when(moduleInspectorService.details("org", "module", "aws", "1.0.0", ""))
                .thenReturn(mock(ModuleDetailsDTO.class));

        for (String path : List.of("/terraform/modules/v1/org/module/aws/versions",
                "/terraform/modules/v1/org/module/aws/1.0.0/details")) {
            mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-cache, private"))
                    .andExpect(header().string("Vary", "Authorization"));
        }
    }
}
