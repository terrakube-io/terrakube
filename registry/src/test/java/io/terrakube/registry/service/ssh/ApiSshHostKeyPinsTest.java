package io.terrakube.registry.service.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import feign.FeignException;
import feign.Request;
import org.junit.jupiter.api.Test;

class ApiSshHostKeyPinsTest {

    private static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAfuCHKVTjquxvt6CM6tdG4SLp1Btn/nOeHHE5UOzRdf";

    private final SshHostKeyPinClient client = mock(SshHostKeyPinClient.class);
    private final ApiSshHostKeyPins pins = new ApiSshHostKeyPins(client);

    private static FeignException error(int status) {
        Request request = Request.create(Request.HttpMethod.GET, "/internal/v1/ssh-host-key-pins", Map.of(),
                null, StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("getPin", feign.Response.builder()
                .status(status).reason("x").request(request).headers(Map.of()).build());
    }

    @Test
    void readsThePinTheApiHolds() {
        when(client.getPin("git.example.com")).thenReturn(new SshHostKeyPinClient.PinnedHostKey(KEY));

        assertThat(pins.find("git.example.com")).contains(KEY);
    }

    @Test
    void notFoundMeansNotPinned() {
        when(client.getPin("git.example.com")).thenThrow(error(404));

        assertThat(pins.find("git.example.com")).isEmpty();
    }

    @Test
    void anyOtherErrorPropagatesSoTheConnectionIsRefused() {
        when(client.getPin("git.example.com")).thenThrow(error(503));

        assertThatThrownBy(() -> pins.find("git.example.com")).isInstanceOf(FeignException.class);
    }

    @Test
    void theRegistryNeverPins() {
        assertThat(pins.canPin()).isFalse();
        assertThatThrownBy(() -> pins.pinIfAbsent("git.example.com", KEY))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
