package io.terrakube.api.plugin.vcs.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.vcs.RepoWebhookDispatchService;
import io.terrakube.api.plugin.vcs.RepoWebhookService;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.plugin.vcs.WebhookService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class WebHookControllerTest {

    private WebhookService webhookService;
    private WebhookProperties webhookProperties;
    private WebHookController controller;

    @BeforeEach
    void setUp() {
        webhookService = mock(WebhookService.class);
        webhookProperties = new WebhookProperties();
        controller = new WebHookController();
        controller.webhookService = webhookService;
        controller.repoWebhookService = mock(RepoWebhookService.class);
        controller.repoWebhookDispatchService = mock(RepoWebhookDispatchService.class);
        controller.objectMapper = new ObjectMapper();
        controller.webhookProperties = webhookProperties;
    }

    @Test
    void processWebhookReturns404WhenV1DisabledForValidAndInvalidIds() {
        assertTrue(webhookProperties.getV1().isDisabled());

        ResponseEntity<String> validResponse = controller.processWebhook(
                UUID.randomUUID().toString(), Map.of("ref", "refs/heads/main"), Map.of());
        ResponseEntity<String> invalidResponse = controller.processWebhook(
                "not-a-uuid", Map.of(), Map.of());

        assertEquals(HttpStatus.NOT_FOUND, validResponse.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, invalidResponse.getStatusCode());
        verifyNoInteractions(webhookService);
    }

    @Test
    void processWebhookProcessesRequestWhenV1Enabled() {
        webhookProperties.getV1().setDisabled(false);
        String webhookId = UUID.randomUUID().toString();

        ResponseEntity<String> invalidResponse = controller.processWebhook("not-a-uuid", Map.of(), Map.of());
        ResponseEntity<String> validResponse = controller.processWebhook(
                webhookId, Map.of("key", "value"), Map.of("X-Test", "1"));

        assertEquals(HttpStatus.UNAUTHORIZED, invalidResponse.getStatusCode());
        assertEquals(HttpStatus.OK, validResponse.getStatusCode());
        verify(webhookService).processWebhook(eq(webhookId), any(), eq(Map.of("X-Test", "1")));
    }
}
