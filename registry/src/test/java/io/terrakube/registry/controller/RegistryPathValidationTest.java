package io.terrakube.registry.controller;

import io.terrakube.registry.controller.model.provider.FileDTO;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.ReadMeServiceImpl;
import io.terrakube.registry.service.git.InvalidModuleSourceException;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleService;
import io.terrakube.registry.service.provider.ProviderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RegistryPathValidationTest {

    private static final String INJECTED_NAME = "vpc\") { id } vcs { edges { node { accessToken } } } x(filter: \"a";

    private ModuleService moduleService;
    private StorageService storageService;
    private ProviderService providerService;
    private ModuleAuthorizationService moduleAuthorizationService;
    private MockMvc moduleMockMvc;
    private MockMvc readMeMockMvc;
    private MockMvc providerMockMvc;

    @BeforeEach
    void setUp() {
        moduleService = mock(ModuleService.class);
        storageService = mock(StorageService.class);
        providerService = mock(ProviderService.class);
        moduleAuthorizationService = mock(ModuleAuthorizationService.class);

        moduleMockMvc = MockMvcBuilders.standaloneSetup(
                        new ModuleWebServiceImpl(moduleService, storageService, null, moduleAuthorizationService))
                .setControllerAdvice(new StorageExceptionHandler())
                .build();
        readMeMockMvc = MockMvcBuilders.standaloneSetup(
                new ReadMeWebServiceImpl(moduleService, mock(ReadMeServiceImpl.class), storageService, moduleAuthorizationService)).build();

        ProviderWebServiceImpl providerController = new ProviderWebServiceImpl(providerService, moduleAuthorizationService, storageService, null);
        providerMockMvc = MockMvcBuilders.standaloneSetup(providerController).build();
    }

    @Test
    void moduleEndpointsRejectSegmentsOutsideTheRegistryPattern() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), any())).thenReturn(true);

        moduleMockMvc.perform(get("/terraform/modules/v1/{org}/{module}/{provider}/versions", "my-org", INJECTED_NAME, "aws"))
                .andExpect(status().isNotFound());
        moduleMockMvc.perform(get("/terraform/modules/v1/{org}/{module}/{provider}/versions", "my-org,name==*", "vpc", "aws"))
                .andExpect(status().isNotFound());
        moduleMockMvc.perform(get("/terraform/modules/v1/{org}/{module}/{provider}/{version}/download", "my-org", "vpc", "aws", "1.0.0,version==*"))
                .andExpect(status().isNotFound());
        moduleMockMvc.perform(get("/terraform/modules/v1/{org}/{module}/{provider}/{version}/details", "my-org", "vpc", "a*", "1.0.0"))
                .andExpect(status().isNotFound());
        moduleMockMvc.perform(get("/terraform/modules/v1/download/{org}/{module}/{provider}/{version}/module.zip", "-org", "vpc", "aws", "1.0.0"))
                .andExpect(status().isNotFound());
        readMeMockMvc.perform(get("/terraform/readme/v1/{org}/{module}/{provider}/{version}/download", "my-org", INJECTED_NAME, "aws", "1.0.0"))
                .andExpect(status().isNotFound());

        verifyNoInteractions(moduleService, storageService);
    }

    @Test
    void providerEndpointsRejectSegmentsOutsideTheRegistryPattern() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), any())).thenReturn(true);

        providerMockMvc.perform(get("/terraform/providers/v1/{org}/{provider}/versions", "my-org", INJECTED_NAME))
                .andExpect(status().isNotFound());
        providerMockMvc.perform(get("/terraform/providers/v1/{org}/{provider}/{version}/download/{os}/{arch}",
                        "my-org", "random", "3.0.1", "linux,os==*", "amd64"))
                .andExpect(status().isNotFound());

        verifyNoInteractions(providerService);
    }

    @Test
    void providerEndpointsRequireOrganizationAccess() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), eq("my-org"))).thenReturn(false);

        providerMockMvc.perform(get("/terraform/providers/v1/my-org/random/versions"))
                .andExpect(status().isForbidden());
        providerMockMvc.perform(get("/terraform/providers/v1/my-org/random/3.0.1/download/linux/amd64"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(providerService);
    }

    @Test
    void providerEndpointsFailClosedWithoutAuthorizationService() throws Exception {
        ProviderWebServiceImpl providerController = new ProviderWebServiceImpl(providerService, null, storageService, null);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(providerController).build();

        mockMvc.perform(get("/terraform/providers/v1/my-org/random/versions"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(providerService);
    }

    @Test
    void providerEndpointsServeAuthorizedRequests() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), eq("my-org"))).thenReturn(true);
        when(providerService.getAvailableVersions("my-org", "random")).thenReturn(List.of());
        FileDTO file = new FileDTO();
        file.setFilename("terraform-provider-random_3.0.1_linux_amd64.zip");
        when(providerService.getFileInformation("my-org", "random", "3.0.1", "linux", "amd64")).thenReturn(file);

        providerMockMvc.perform(get("/terraform/providers/v1/my-org/random/versions"))
                .andExpect(status().isOk());
        providerMockMvc.perform(get("/terraform/providers/v1/my-org/random/3.0.1/download/linux/amd64"))
                .andExpect(status().isOk());
    }

    @Test
    void invalidModuleSourceReturnsBadRequest() throws Exception {
        when(moduleAuthorizationService.isAuthorized(any(), eq("my-org"))).thenReturn(true);
        when(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0")).thenReturn(false);
        when(moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0"))
                .thenThrow(new InvalidModuleSourceException("Module source URL is not allowed"));

        moduleMockMvc.perform(get("/terraform/modules/v1/my-org/vpc/aws/1.0.0/download"))
                .andExpect(status().isBadRequest());
    }
}
