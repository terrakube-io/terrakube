package io.terrakube.api.plugin.ssh;

import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.common.ssh.SshHostKeyPins;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lets the registry read the SSH host keys the API and the executor pinned on first use. The
 * registry has no Redis and never pins a host itself, so it trusts only built-in keys, the
 * known_hosts file and these pins. Read-only and for the registry service token only.
 */
@RestController
@RequestMapping("/internal/v1/ssh-host-key-pins")
public class InternalSshHostKeyPinController {

    private static final int MAX_HOST_LENGTH = 300;

    private final SshHostKeyPins sshHostKeyPins;

    public InternalSshHostKeyPinController(SshHostKeyPins sshHostKeyPins) {
        this.sshHostKeyPins = sshHostKeyPins;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PinnedHostKey> getPin(@RequestParam("host") String host, Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)
                || InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.REGISTRY_SERVICE) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (host.isBlank() || host.length() > MAX_HOST_LENGTH) {
            return ResponseEntity.badRequest().build();
        }
        return sshHostKeyPins.find(host)
                .map(key -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new PinnedHostKey(key)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    public record PinnedHostKey(String key) {
    }
}
