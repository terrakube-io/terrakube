package io.terrakube.api.plugin.notification.sender;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.notification.payload.HmacSigner;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationConfiguration;

@Component
public class WebhookSender implements NotificationSender {

    private final RestClient restClient;
    private final DestinationUrlValidator destinationUrlValidator;

    @Autowired
    public WebhookSender(DestinationUrlValidator destinationUrlValidator) {
        this(RestClientFactory.builder(RestClientFactory.noRedirects()).build(), destinationUrlValidator);
    }

    WebhookSender(RestClient restClient, DestinationUrlValidator destinationUrlValidator) {
        this.restClient = restClient;
        this.destinationUrlValidator = destinationUrlValidator;
    }

    @Override
    public NotificationChannelType supports() {
        return NotificationChannelType.WEBHOOK;
    }

    @Override
    public void send(NotificationConfiguration configuration, String payload) {
        destinationUrlValidator.validate("Webhook", configuration.getDestinationUrl());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String secret = configuration.getSigningSecret();
        if (secret != null && !secret.isBlank()) {
            headers.set("X-Terrakube-Signature", HmacSigner.sign(secret, payload));
        }

        try {
            RestClient.RequestBodySpec request = restClient.post()
                    .uri(configuration.getDestinationUrl())
                    .header(HttpHeaders.ACCEPT, RestClientFactory.ACCEPT_FOR_STRING)
                    .headers(requestHeaders -> requestHeaders.putAll(headers));
            RestClientFactory.bodyOrEmpty(request, HttpMethod.POST, payload);
            HttpStatusCode status = request.retrieve().toEntity(String.class).getStatusCode();
            if (!status.is2xxSuccessful()) {
                throw new NotificationDeliveryException("Webhook endpoint returned status " + status.value());
            }
        } catch (HttpStatusCodeException e) {
            throw HttpDeliveryErrors.fromStatus("Webhook", e);
        } catch (RestClientException e) {
            throw HttpDeliveryErrors.fromNetworkError("Webhook", e);
        }
    }
}
