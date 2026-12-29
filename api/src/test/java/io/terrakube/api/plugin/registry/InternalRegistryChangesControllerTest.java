package io.terrakube.api.plugin.registry;

import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class InternalRegistryChangesControllerTest {

    private static final String REGISTRY = InternalTokenClassifier.SUBJECT_REGISTRY;
    private static final String INTERNAL = InternalTokenClassifier.INTERNAL_ISSUER;
    private final RegistryChangeFeed feed = mock(RegistryChangeFeed.class);
    private final InternalRegistryChangesController controller = new InternalRegistryChangesController(feed);

    private JwtAuthenticationToken caller(Map<String, Object> claims) {
        return new JwtAuthenticationToken(new Jwt("fixture", Instant.now(), Instant.now().plusSeconds(120),
                Map.of("alg", "test"), claims), List.of());
    }

    @Test
    void aRegistrySubjectAloneOrAnUnrelatedMachineTokenIsInsufficient() {
        assertThat(controller.changes(null, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        for (var token : List.of(
                caller(Map.of("iss", "https://dex.example.test", "sub", REGISTRY, "aud", INTERNAL)),
                caller(Map.of("iss", INTERNAL, "sub", REGISTRY)),
                caller(Map.of("iss", INTERNAL, "sub", REGISTRY, "aud", "another")),
                caller(Map.of("iss", INTERNAL, "sub", REGISTRY, "aud", List.of(INTERNAL, "another"))),
                caller(Map.of("iss", INTERNAL, "sub", REGISTRY, "aud", INTERNAL, "workspaceId", "one")),
                caller(Map.of("iss", INTERNAL, "sub", "unrecognized", "aud", INTERNAL)),
                caller(Map.of("iss", INTERNAL, "sub", InternalTokenClassifier.SUBJECT_EXECUTOR,
                        "aud", INTERNAL, "jobId", "1")))) {
            var response = controller.changes(null, token);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        }
        verifyNoInteractions(feed);
    }
}
