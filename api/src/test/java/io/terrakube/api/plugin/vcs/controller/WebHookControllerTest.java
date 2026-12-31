package io.terrakube.api.plugin.vcs.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.vcs.RepoWebhookDeliveryTransactions.EnqueueResult;
import io.terrakube.api.plugin.vcs.RepoWebhookDispatchService;
import io.terrakube.api.plugin.vcs.RepoWebhookService;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.plugin.vcs.WebhookService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
    void processWebhookReturns404WhenV1DisabledForValidAndInvalidIds() throws Exception {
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
    void processWebhookProcessesRequestWhenV1Enabled() throws Exception {
        webhookProperties.getV1().setDisabled(false);
        String webhookId = UUID.randomUUID().toString();

        ResponseEntity<String> invalidResponse = controller.processWebhook("not-a-uuid", Map.of(), Map.of());
        ResponseEntity<String> validResponse = controller.processWebhook(
                webhookId, Map.of("key", "value"), Map.of("X-Test", "1"));

        assertEquals(HttpStatus.UNAUTHORIZED, invalidResponse.getStatusCode());
        assertEquals(HttpStatus.OK, validResponse.getStatusCode());
        verify(webhookService).processWebhook(eq(webhookId), any(), eq(Map.of("X-Test", "1")));
    }

    @Test
    void v2AcknowledgesDuplicatesWithoutSubmittingAnotherDispatch() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        String webhookId = UUID.randomUUID().toString();
        UUID deliveryId = UUID.randomUUID();
        when(controller.repoWebhookService.acceptV2Webhook(eq(webhookId), any(), any()))
                .thenReturn(new EnqueueResult(deliveryId, false), new EnqueueResult(deliveryId, true));

        for (int attempt = 0; attempt < 3; attempt++) {
            mockMvc.perform(post("/webhook/v2/{id}", webhookId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(""));
        }
        verify(controller.repoWebhookDispatchService).dispatchAsync(deliveryId);
        verifyNoMoreInteractions(controller.repoWebhookDispatchService);
    }

    @Test
    void v2LeavesRejectedDispatchToThePollerEvenWhenTheProviderRetries() throws Exception {
        String webhookId = UUID.randomUUID().toString();
        UUID deliveryId = UUID.randomUUID();
        when(controller.repoWebhookService.acceptV2Webhook(eq(webhookId), any(), any()))
                .thenReturn(new EnqueueResult(deliveryId, false), new EnqueueResult(deliveryId, true));
        doThrow(new RejectedExecutionException()).when(controller.repoWebhookDispatchService).dispatchAsync(deliveryId);

        assertEquals(HttpStatus.OK, controller.processV2Webhook(webhookId, Map.of(), Map.of()).getStatusCode());
        assertEquals(HttpStatus.OK, controller.processV2Webhook(webhookId, Map.of(), Map.of()).getStatusCode());
        verify(controller.repoWebhookDispatchService).dispatchAsync(deliveryId);
        verifyNoMoreInteractions(controller.repoWebhookDispatchService);
    }

    @Test
    void v2WebhookRejectedSignatureAndUnexpectedErrorsReturnBodylessStatusCodes() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new WebHookExceptionHandler())
                .build();
        String webhookId = UUID.randomUUID().toString();
        when(controller.repoWebhookService.acceptV2Webhook(eq(webhookId), any(), any()))
                .thenThrow(new SecurityException("bad sig"))
                .thenThrow(new RuntimeException("boom"));

        mockMvc.perform(post("/webhook/v2/{id}", webhookId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(""));

        mockMvc.perform(post("/webhook/v2/{id}", webhookId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }

    @Test
    void aRequestSpringMvcRefusesKeepsItsStatusAndHasNoBody() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new WebHookExceptionHandler())
                .build();
        String webhookId = UUID.randomUUID().toString();

        mockMvc.perform(post("/webhook/v2/{id}", webhookId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("not json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(""));

        mockMvc.perform(post("/webhook/v2/{id}", webhookId)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().string(""));

        verifyNoInteractions(controller.repoWebhookService);
    }
}
