package io.terrakube.executor.service.ssh;

import feign.FeignException;
import feign.Request;
import feign.RequestTemplate;
import io.terrakube.executor.service.workspace.security.ApiRequestScope;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ApiSshHostKeyPinsTest {

    @AfterEach
    void cleanup() {
        JobContextHolder.clear();
    }

    @Test
    void findOnWorkerThreadWithoutJobContextUsesFallbackScopeDuringFeignCall() throws Exception {
        AtomicReference<ApiRequestScope.Scope> observedScope = new AtomicReference<>();
        SshHostKeyPinClient client = host -> {
            observedScope.set(ApiRequestScope.resolve("/internal/v1/ssh-host-key-pins"));
            return new SshHostKeyPinClient.PinnedHostKey("ssh-ed25519 AAAA...");
        };
        ApiSshHostKeyPins pins = new ApiSshHostKeyPins(
                client,
                () -> Optional.of(new ApiRequestScope.Scope("org-1", "42", "step-1")));

        Optional<String> found = CompletableFuture.supplyAsync(() -> {
            assertThat(JobContextHolder.get()).isNull();
            assertThat(ApiRequestScope.resolve("/internal/v1/ssh-host-key-pins")).isNull();
            return pins.find("git.example.com");
        }).get();

        assertThat(found).contains("ssh-ed25519 AAAA...");
        assertThat(observedScope.get()).isEqualTo(new ApiRequestScope.Scope("org-1", "42", "step-1"));
    }

    @Test
    void findReturnsEmptyOnNotFoundWithFallbackScope() throws Exception {
        Request request = Request.create(Request.HttpMethod.GET, "/internal/v1/ssh-host-key-pins",
                Map.of(), null, StandardCharsets.UTF_8, new RequestTemplate());
        SshHostKeyPinClient client = host -> {
            throw new FeignException.NotFound("not found", request, null, Map.of());
        };
        ApiSshHostKeyPins pins = new ApiSshHostKeyPins(
                client,
                () -> Optional.of(new ApiRequestScope.Scope("org-1", "42", "step-1")));

        Optional<String> found = CompletableFuture.supplyAsync(() -> pins.find("git.example.com")).get();

        assertThat(found).isEmpty();
    }
}
