package io.terrakube.registry;

import io.terrakube.registry.controller.ProviderWebServiceImpl;
import io.terrakube.registry.controller.StorageExceptionHandler;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.service.provider.ProviderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The DEX filter chain for hosted providers: the file endpoint is public and needs a ticket, while the
 * metadata endpoints that issue tickets need a token of a member of the organization.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "io.terrakube.registry.authentication.type=DEX",
        "io.terrakube.token.issuer-uri=http://localhost:1/dex",
        "io.terrakube.token.pat=dGVzdC1wYXQtand0LXNlY3JldC1rZXktMzItYnl0ZXMtbG9uZw"
})
@ActiveProfiles("test")
class ProviderFileDexSecurityTest {

    private static final String PACKAGE = "terraform-provider-internal_1.0.0_linux_amd64.zip";

    private final String organizationId = UUID.randomUUID().toString();
    private final String providerId = UUID.randomUUID().toString();
    private final String versionId = UUID.randomUUID().toString();

    @LocalServerPort
    int port;

    @Autowired
    ModuleDownloadTicketService ticketService;

    private int statusOf(String path) {
        return given().port(port).urlEncodingEnabled(false).get(path).statusCode();
    }

    private String filePath() {
        return "/terraform/providers/v1/files/" + organizationId + "/" + providerId + "/" + versionId + "/" + PACKAGE;
    }

    @Test
    void metadataEndpointsRequireAToken() {
        assertThat(statusOf("/terraform/providers/v1/simple/internal/versions")).isEqualTo(401);
        assertThat(statusOf("/terraform/providers/v1/simple/internal/1.0.0/download/linux/amd64")).isEqualTo(401);
    }

    @Test
    void fileEndpointWithoutTicketOrTokenIsRefusedByTheController() {
        assertThat(statusOf(filePath())).isEqualTo(403);
    }

    @Test
    void fileEndpointWithTicketPassesTheChainWithoutAToken() {
        String ticket = ticketService.createProviderFileTicket(organizationId, providerId, versionId, PACKAGE);
        // Nothing is stored under these ids, so a valid ticket ends at 404.
        assertThat(statusOf(filePath() + "?ticket=" + ticket)).isEqualTo(404);
    }

    @Test
    void organizationThatDeniesTheCallerGets403AndNoTicket() throws Exception {
        ProviderService providerService = mock(ProviderService.class);
        ModuleAuthorizationService authorization = mock(ModuleAuthorizationService.class);
        ModuleDownloadTicketService tickets = mock(ModuleDownloadTicketService.class);
        StorageService storage = mock(StorageService.class);
        Authentication outsider = jwt("other-team");
        when(authorization.isAuthorized(outsider, "simple")).thenReturn(false);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new ProviderWebServiceImpl(providerService, authorization, storage, tickets))
                .setControllerAdvice(new StorageExceptionHandler())
                .build();

        mockMvc.perform(get("/terraform/providers/v1/simple/internal/versions").principal(outsider))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/terraform/providers/v1/simple/internal/1.0.0/download/linux/amd64").principal(outsider))
                .andExpect(status().isForbidden());

        verifyNoInteractions(providerService, tickets, storage);
    }

    private static Authentication jwt(String group) {
        Jwt jwt = new Jwt("mock-token-value", Instant.now(), Instant.now().plusSeconds(3600), Map.of("alg", "HS256"),
                Map.of("sub", "user1", "groups", List.of(group), "iss", "https://dex.example.com"));
        return new JwtAuthenticationToken(jwt);
    }
}
