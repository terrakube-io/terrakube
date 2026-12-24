package io.terrakube.api.plugin.ssh;

import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.common.ssh.SshHostKeyPins;
import org.springframework.beans.factory.annotation.Autowired;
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
 * Lets the registry and zero-secret executors read the SSH host keys the API and Redis-enabled
 * executors pinned on first use. Neither the registry nor zero-secret executors have Redis, so
 * they trust only built-in keys, the known_hosts file and these pins. Read-only and for the
 * registry or an active job's executor service token only.
 */
@RestController
@RequestMapping("/internal/v1/ssh-host-key-pins")
public class InternalSshHostKeyPinController {

    private static final int MAX_HOST_LENGTH = 300;

    private final SshHostKeyPins sshHostKeyPins;
    private final ExecutorServiceScope executorServiceScope;

    @Autowired
    public InternalSshHostKeyPinController(SshHostKeyPins sshHostKeyPins, ExecutorServiceScope executorServiceScope) {
        this.sshHostKeyPins = sshHostKeyPins;
        this.executorServiceScope = executorServiceScope;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PinnedHostKey> getPin(@RequestParam("host") String host, Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        InternalTokenType tokenType = InternalTokenClassifier.classify(jwt.getTokenAttributes());
        if (tokenType == InternalTokenType.EXECUTOR_SERVICE) {
            boolean activeExecutorJob = executorServiceScope.boundJob(jwt.getTokenAttributes())
                            .filter(job -> job.getStatus() != null
                                    && (ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT.contains(job.getStatus())
                                            || job.getStatus() == JobStatus.rejected))
                            .isPresent();
            if (!activeExecutorJob) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
        } else if (tokenType != InternalTokenType.REGISTRY_SERVICE) {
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
