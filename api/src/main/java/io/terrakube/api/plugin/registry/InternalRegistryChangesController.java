package io.terrakube.api.plugin.registry;

import io.terrakube.api.plugin.security.federated.FederatedTokenClaims;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Cache hints only. Registry reads still authorize each request against the API. */
@RestController
@RequiredArgsConstructor
public class InternalRegistryChangesController {
    private final RegistryChangeFeed feed;

    @GetMapping(value = "/internal/v1/registry-changes", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RegistryChangeFeed.Page> changes(@RequestParam(name = "after", required = false) String after,
                                                          Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()
                || InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.REGISTRY_SERVICE
                || !List.of(InternalTokenClassifier.INTERNAL_ISSUER)
                        .equals(FederatedTokenClaims.audiences(jwt.getTokenAttributes()))) {
            return error(HttpStatus.FORBIDDEN);
        }
        UUID cursor = null;
        if (after != null) {
            try {
                cursor = UUID.fromString(after);
                if (!cursor.toString().equalsIgnoreCase(after)) {
                    return error(HttpStatus.BAD_REQUEST);
                }
            } catch (IllegalArgumentException invalid) {
                return error(HttpStatus.BAD_REQUEST);
            }
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(feed.read(cursor));
        } catch (RuntimeException unavailable) {
            return error(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static ResponseEntity<RegistryChangeFeed.Page> error(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
