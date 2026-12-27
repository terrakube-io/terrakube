package io.terrakube.api.plugin.http;

import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.migrate.MigrateController;
import io.terrakube.api.plugin.migrate.MigrateService;
import io.terrakube.api.plugin.migrate.MigrationValidationException;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TerrakubeApiExceptionHandlerTest {

    private static final String MIGRATE = "/migrate/v1/workspace/ws/moveTo/org";

    MigrateService migrateService;
    MockMvc mockMvc;

    @BeforeEach
    void setup() {
        migrateService = mock(MigrateService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new MigrateController(migrateService))
                .setControllerAdvice(new TerrakubeApiExceptionHandler())
                .build();
    }

    @Test
    void onlyTemporaryOAuthFailuresAdvertiseRetry() {
        var handler = new TerrakubeApiExceptionHandler();
        var temporary = handler.handleOAuthUnavailable(new OAuthUnavailableException(false));
        org.junit.jupiter.api.Assertions.assertEquals(503, temporary.getStatusCode().value());
        org.junit.jupiter.api.Assertions.assertEquals("15", temporary.getHeaders().getFirst("Retry-After"));
        var reconnect = handler.handleOAuthUnavailable(new OAuthUnavailableException(true));
        org.junit.jupiter.api.Assertions.assertEquals(422, reconnect.getStatusCode().value());
        org.junit.jupiter.api.Assertions.assertNull(reconnect.getHeaders().getFirst("Retry-After"));
    }

    @Test
    void aRefusedMigrationKeepsTheBodyOfTheMigrationEndpoint() throws Exception {
        when(migrateService.migrateWorkspace("ws", "org"))
                .thenThrow(new MigrationValidationException("Workspace has active runs", null, HttpStatus.CONFLICT));

        String body = mockMvc.perform(post(MIGRATE))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.message")
                        .value("Migration failed: Workspace has active runs. Wait for active runs to finish and retry."))
                .andReturn().getResponse().getContentAsString();

        // One "status" member only: a second one would make the document ambiguous to its reader.
        assertThat(body.split("\"status\"", -1)).hasSize(2);
    }

    @Test
    void aStorageOutageIsRetryable() throws Exception {
        when(migrateService.migrateWorkspace("ws", "org")).thenThrow(new StorageUnavailableException("down", null));

        mockMvc.perform(post(MIGRATE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"));
    }

    @Test
    void anUnexpectedFailureIsAnswered500WithoutItsMessage() throws Exception {
        when(migrateService.migrateWorkspace("ws", "org")).thenThrow(new IllegalStateException("jdbc:secret"));

        mockMvc.perform(post(MIGRATE))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred"));
    }

    @Test
    void aRefusedAccessIsLeftToSpringSecurity() {
        when(migrateService.migrateWorkspace("ws", "org")).thenThrow(new AccessDeniedException("denied"));

        assertThatThrownBy(() -> mockMvc.perform(post(MIGRATE))).hasCauseInstanceOf(AccessDeniedException.class);
    }
}
