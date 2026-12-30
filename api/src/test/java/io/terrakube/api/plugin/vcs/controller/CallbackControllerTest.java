package io.terrakube.api.plugin.vcs.controller;

import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.plugin.vcs.VcsUrlPolicy;
import io.terrakube.api.rs.vcs.Vcs;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CallbackControllerTest {

    @Test
    void theExchangeResultIsCheckedAgainBeforeSendingALocationHeader() {
        CallbackController controller = new CallbackController();
        controller.tokenService = mock(TokenService.class);
        controller.vcsOAuthStateService = mock(VcsOAuthStateService.class);
        controller.urlPolicy = new VcsUrlPolicy("https://ui.example.org", false, new MockEnvironment());
        Vcs connection = new Vcs();
        connection.setRedirectUrl("https://ui.example.org/settings");
        when(controller.vcsOAuthStateService.consume("id", "state")).thenReturn(connection);
        when(controller.tokenService.generateAccessToken(connection, "code"))
                .thenReturn(new TokenService.ConnectResult(true, "https://other.example.org/"));

        var response = controller.connected("id", "code", "state");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("Connected", response.getBody());
        assertNull(response.getHeaders().getLocation());
    }
}
