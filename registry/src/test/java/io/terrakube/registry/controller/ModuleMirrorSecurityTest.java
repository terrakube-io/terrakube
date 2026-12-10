package io.terrakube.registry.controller;

import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.mirror.MirrorUpstreamException;
import io.terrakube.registry.service.mirror.ModuleMirrorService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModuleMirrorSecurityTest {

    private static final String BASE = "/terraform/modules/mirror/v1/my-org/registry.terraform.io/cloudposse/label/null";
    private static final String KEY = "module-mirror/registry.terraform.io/cloudposse/label/null/0.25.0.zip";

    @Mock
    private ModuleMirrorService mirrorService;
    @Mock
    private StorageService storageService;
    @Mock
    private ModuleAuthorizationService moduleAuthorizationService;

    private final ModuleDownloadTicketService ticketService = new ModuleDownloadTicketService(
            Base64.getUrlEncoder().withoutPadding().encodeToString("my-super-secret-key-32-bytes-long!".getBytes()), 300);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        OpenRegistryProperties properties = new OpenRegistryProperties();
        properties.setHostname("https://registry.example.com");
        when(mirrorService.isEnabled()).thenReturn(true);
        when(mirrorService.archiveKey("registry.terraform.io", "cloudposse", "label", "null", "0.25.0")).thenReturn(KEY);
        mockMvc = MockMvcBuilders.standaloneSetup(new ModuleMirrorWebServiceImpl(mirrorService, storageService, ticketService,
                        moduleAuthorizationService, properties))
                .setControllerAdvice(new StorageExceptionHandler())
                .build();
    }

    @Test
    void nonMembersGet403AndNothingIsFetched() throws Exception {
        when(moduleAuthorizationService.isAuthorized(null, "my-org")).thenReturn(false);

        mockMvc.perform(get(BASE + "/versions")).andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/0.25.0/download")).andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/0.25.0/module.zip")).andExpect(status().isForbidden());
        verify(mirrorService, never()).ensureStored(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void membersGetVersionsAndATicketedArchiveUrl() throws Exception {
        Authentication auth = jwt();
        when(moduleAuthorizationService.isAuthorized(auth, "my-org")).thenReturn(true);
        when(mirrorService.versions("registry.terraform.io", "cloudposse", "label", "null")).thenReturn(Optional.of(List.of("0.25.0")));
        when(mirrorService.ensureStored("registry.terraform.io", "cloudposse", "label", "null", "0.25.0")).thenReturn(Optional.of("modules/x"));

        mockMvc.perform(get(BASE + "/versions").principal(auth))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"modules\":[{\"versions\":[{\"version\":\"0.25.0\"}]}]}"));
        MvcResult download = mockMvc.perform(get(BASE + "/0.25.0/download").principal(auth))
                .andExpect(status().isNoContent()).andReturn();
        String url = download.getResponse().getHeader("X-Terraform-Get");
        assertThat(url).startsWith("https://registry.example.com" + BASE + "/0.25.0/module.zip//modules/x?ticket=");

        when(storageService.presignObject(KEY)).thenReturn(Optional.empty());
        when(storageService.readObject(KEY)).thenReturn(Optional.of(new ByteArrayInputStream("zip".getBytes())));
        String ticket = url.substring(url.indexOf("ticket=") + 7);
        mockMvc.perform(get(BASE + "/0.25.0/module.zip").param("ticket", ticket))
                .andExpect(status().isOk())
                .andExpect(content().bytes("zip".getBytes()));
    }

    @Test
    void otherTicketsAreRejected() throws Exception {
        String moduleTicket = ticketService.generateTicket("my-org", "cloudposse", "label", "0.25.0");
        String otherVersion = ticketService.generateModuleMirrorTicket("my-org", "registry.terraform.io", "cloudposse", "label", "null", "0.24.0");
        String providerTicket = ticketService.generateMirrorTicket("my-org", "registry.terraform.io", "cloudposse", "label", "null", "0.25.0");

        mockMvc.perform(get(BASE + "/0.25.0/module.zip").param("ticket", moduleTicket)).andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/0.25.0/module.zip").param("ticket", otherVersion)).andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/0.25.0/module.zip").param("ticket", providerTicket)).andExpect(status().isForbidden());
    }

    @Test
    void unknownIs404UpstreamFailureIs502AndDisabledIs404() throws Exception {
        Authentication auth = jwt();
        when(moduleAuthorizationService.isAuthorized(auth, "my-org")).thenReturn(true);
        when(mirrorService.ensureStored("registry.terraform.io", "cloudposse", "label", "null", "9.9.9")).thenReturn(Optional.empty());
        when(mirrorService.ensureStored("registry.terraform.io", "cloudposse", "label", "null", "0.25.0"))
                .thenThrow(new MirrorUpstreamException("503"));

        mockMvc.perform(get(BASE + "/9.9.9/download").principal(auth)).andExpect(status().isNotFound());
        mockMvc.perform(get(BASE + "/0.25.0/download").principal(auth)).andExpect(status().isBadGateway());
        when(mirrorService.isEnabled()).thenReturn(false);
        mockMvc.perform(get(BASE + "/versions").principal(auth)).andExpect(status().isNotFound());
    }

    private static Authentication jwt() {
        Jwt jwt = new Jwt("mock-token-value", Instant.now(), Instant.now().plusSeconds(3600), Map.of("alg", "HS256"),
                Map.of("sub", "user1", "groups", List.of("my-org-team"), "iss", "https://dex.example.com"));
        return new JwtAuthenticationToken(jwt);
    }
}
