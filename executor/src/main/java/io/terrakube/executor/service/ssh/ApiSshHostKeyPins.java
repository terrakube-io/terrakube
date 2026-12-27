package io.terrakube.executor.service.ssh;

import java.util.Optional;
import java.util.function.Supplier;

import feign.FeignException;
import io.terrakube.common.ssh.SshHostKeyPins;
import io.terrakube.executor.service.workspace.security.ApiRequestScope;

/**
 * Zero-secret executor read-only view of SSH host key pins: when Redis is disabled, the executor
 * asks the API instead of connecting to Redis. Any error other than "not pinned" propagates, and
 * the host key check refuses the connection.
 */
public class ApiSshHostKeyPins implements SshHostKeyPins {

    private static final String PINS_PATH = "/internal/v1/ssh-host-key-pins";

    private final SshHostKeyPinClient client;
    private final Supplier<Optional<ApiRequestScope.Scope>> fallbackScopeSupplier;

    public ApiSshHostKeyPins(SshHostKeyPinClient client) {
        this(client, Optional::empty);
    }

    public ApiSshHostKeyPins(
            SshHostKeyPinClient client,
            Supplier<Optional<ApiRequestScope.Scope>> fallbackScopeSupplier) {
        this.client = client;
        this.fallbackScopeSupplier = fallbackScopeSupplier != null ? fallbackScopeSupplier : Optional::empty;
    }

    @Override
    public Optional<String> find(String host) {
        try {
            SshHostKeyPinClient.PinnedHostKey pin = callGetPin(host);
            return Optional.ofNullable(pin == null ? null : pin.key());
        } catch (FeignException.NotFound notPinned) {
            return Optional.empty();
        }
    }

    private SshHostKeyPinClient.PinnedHostKey callGetPin(String host) {
        // Apache MINA SSHD validates host keys on asynchronous NIO2 worker threads that lack
        // JobContextHolder / ApiRequestScope; fall back to the active job scope when needed.
        if (ApiRequestScope.resolve(PINS_PATH) != null) {
            return client.getPin(host);
        }
        Optional<ApiRequestScope.Scope> fallbackScope = fallbackScopeSupplier.get();
        if (fallbackScope.isPresent()) {
            ApiRequestScope.Scope scope = fallbackScope.get();
            return ApiRequestScope.callForJob(
                    scope.organizationId(), scope.jobId(), scope.stepId(), () -> client.getPin(host));
        }
        return client.getPin(host);
    }

    @Override
    public boolean canPin() {
        return false;
    }

    @Override
    public String pinIfAbsent(String host, String key) {
        throw new UnsupportedOperationException("Zero-secret executor does not pin SSH host keys in Redis");
    }
}
