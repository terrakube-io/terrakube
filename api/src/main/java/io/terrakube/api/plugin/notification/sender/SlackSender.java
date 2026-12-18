package io.terrakube.api.plugin.notification.sender;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationConfiguration;

@Component
public class SlackSender implements NotificationSender {

    private final RestClient restClient;
    private final DestinationUrlValidator destinationUrlValidator;

    @Autowired
    public SlackSender(DestinationUrlValidator destinationUrlValidator) {
        this(RestClientFactory.builder(RestClientFactory.noRedirects()).build(), destinationUrlValidator);
    }

    SlackSender(RestClient restClient, DestinationUrlValidator destinationUrlValidator) {
        this.restClient = restClient;
        this.destinationUrlValidator = destinationUrlValidator;
    }

    @Override
    public NotificationChannelType supports() {
        return NotificationChannelType.SLACK;
    }

    @Override
    public void send(NotificationConfiguration configuration, String payload) {
        destinationUrlValidator.validate("Slack", configuration.getDestinationUrl());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            RestClient.RequestBodySpec request = restClient.post()
                    .uri(configuration.getDestinationUrl())
                    .header(HttpHeaders.ACCEPT, RestClientFactory.ACCEPT_FOR_STRING)
                    .headers(requestHeaders -> requestHeaders.putAll(headers));
            RestClientFactory.bodyOrEmpty(request, HttpMethod.POST, payload);
            ResponseEntity<String> response = request.retrieve().toEntity(String.class);
            HttpStatusCode status = response.getStatusCode();
            if (!status.is2xxSuccessful()) {
                throw new NotificationDeliveryException("Slack endpoint returned status " + status.value());
            }
            // Incoming Webhooks report payload/config errors (invalid_payload, no_text,
            // channel_not_found, no_service, ...) as HTTP 200 with a plain-text error body, not a
            // non-2xx status - the status check above alone would silently record these as
            // delivered. A genuinely successful call's body is the literal string "ok".
            String body = response.getBody() == null ? "" : response.getBody().trim();
            if (!"ok".equals(body)) {
                throw new NotificationDeliveryException("Slack endpoint rejected the payload: " + body, null, false);
            }
        } catch (HttpStatusCodeException e) {
            throw HttpDeliveryErrors.fromStatus("Slack", e);
        } catch (RestClientException e) {
            throw HttpDeliveryErrors.fromNetworkError("Slack", e);
        }
    }
}
