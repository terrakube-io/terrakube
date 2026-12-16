package io.terrakube.registry.service.ssh;

import java.util.Optional;

import feign.FeignException;
import io.terrakube.common.ssh.SshHostKeyPins;

/**
 * The registry's read-only view of the pins: it has no Redis, so it asks the API. It never pins a
 * host itself; a host the API and executor have not reached yet must be in known_hosts. Any error
 * other than "not pinned" propagates, and the host key check then refuses the connection.
 */
public class ApiSshHostKeyPins implements SshHostKeyPins {

    private final SshHostKeyPinClient client;

    public ApiSshHostKeyPins(SshHostKeyPinClient client) {
        this.client = client;
    }

    @Override
    public Optional<String> find(String host) {
        try {
            SshHostKeyPinClient.PinnedHostKey pin = client.getPin(host);
            return Optional.ofNullable(pin == null ? null : pin.key());
        } catch (FeignException.NotFound notPinned) {
            return Optional.empty();
        }
    }

    @Override
    public boolean canPin() {
        return false;
    }

    @Override
    public String pinIfAbsent(String host, String key) {
        throw new UnsupportedOperationException("The registry does not pin SSH host keys");
    }
}
