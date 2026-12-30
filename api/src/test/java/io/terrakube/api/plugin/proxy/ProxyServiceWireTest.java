package io.terrakube.api.plugin.proxy;

import io.terrakube.api.plugin.notification.NotificationProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.http.RawHttpTestServer;
import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;

class ProxyServiceWireTest {

    private RawHttpTestServer target;
    private ProxyService proxyService;
    private UUID workspaceId;

    @BeforeEach
    void setUp() throws Exception {
        target = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY);
        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        VariableRepository variableRepository = mock(VariableRepository.class);
        GlobalVarRepository globalVarRepository = mock(GlobalVarRepository.class);
        workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        workspace.setOrganization(new Organization());
        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(globalVarRepository.findByOrganization(any())).thenReturn(List.of());
        when(variableRepository.findByWorkspace(any())).thenReturn(Optional.empty());
        // block-private-destinations off: the target runs on the loopback address.
        proxyService = new ProxyService(workspaceRepository, mock(ProxyAccessService.class), variableRepository, globalVarRepository,
                validator(false), new ObjectMapper());
    }

    @AfterEach
    void tearDown() throws Exception {
        target.close();
    }

    private String proxyBodyless(HttpMethod method) throws Exception {
        RequestEntity<String> incoming = new RequestEntity<>(method, URI.create("http://terrakube/proxy/v1"));

        ResponseEntity<String> response = proxyService.proxyRequest(incoming, target.url("/resource"), null, workspaceId);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return target.takeRequest();
    }

    @Test
    void aBodylessDeleteIsForwardedWithContentLengthZero() throws Exception {
        String request = proxyBodyless(HttpMethod.DELETE);

        assertThat(request).startsWith("DELETE /resource HTTP/1.1\r\n");
        assertThat(request.toLowerCase(Locale.ROOT))
                .contains("\r\ncontent-length: 0\r\n")
                .doesNotContain("transfer-encoding")
                .endsWith("\r\n\r\n");
    }

    @Test
    void aBodylessPostIsForwardedWithContentLengthZero() throws Exception {
        String request = proxyBodyless(HttpMethod.POST);

        assertThat(request).startsWith("POST /resource HTTP/1.1\r\n");
        assertThat(request.toLowerCase(Locale.ROOT))
                .contains("\r\ncontent-length: 0\r\n")
                .doesNotContain("transfer-encoding")
                .endsWith("\r\n\r\n");
    }

    @Test
    void aProxiedBodyIsForwardedWithItsLength() throws Exception {
        RequestEntity<String> incoming = new RequestEntity<>("{\"proxyBody\":\"{\\\"a\\\":1}\"}", HttpMethod.PUT,
                URI.create("http://terrakube/proxy/v1"));

        proxyService.proxyRequest(incoming, target.url("/resource"), null, workspaceId);

        String request = target.takeRequest();
        assertThat(request).startsWith("PUT /resource HTTP/1.1\r\n").endsWith("\r\n\r\n{\"a\":1}");
        assertThat(request.toLowerCase(Locale.ROOT)).contains("\r\ncontent-length: 7\r\n").doesNotContain("transfer-encoding");
    }

    private static DestinationUrlValidator validator(boolean blockPrivateNetworks) {
        NotificationProperties notificationProperties = new NotificationProperties();
        notificationProperties.getSsrf().setBlockPrivateNetworks(blockPrivateNetworks);
        return new DestinationUrlValidator(notificationProperties);
    }
}
