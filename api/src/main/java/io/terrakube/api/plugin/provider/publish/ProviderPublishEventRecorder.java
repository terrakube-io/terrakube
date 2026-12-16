package io.terrakube.api.plugin.provider.publish;

import io.terrakube.api.repository.ProviderPublishEventRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Writes one {@link ProviderPublishEvent} in the caller's transaction, with the same actor the audit columns get.
 */
@Service
@RequiredArgsConstructor
// Fills ProviderPublishEvent.createdDate, which is a java.util.Date like every entity's audit fields.
@SuppressWarnings("java:S2143")
public class ProviderPublishEventRecorder {

    private static final int MAX_DETAIL = 512;

    private final ProviderPublishEventRepository repository;
    private final AuditorAware<String> auditorProvider;

    public void recordEvent(Organization organization, ProviderPublishAction action, String providerName,
                            String versionNumber, String detail) {
        ProviderPublishEvent event = new ProviderPublishEvent();
        event.setOrganization(organization);
        event.setAction(action);
        event.setProviderName(providerName);
        event.setVersionNumber(versionNumber);
        event.setDetail(detail == null || detail.length() <= MAX_DETAIL ? detail : detail.substring(0, MAX_DETAIL));
        event.setActor(auditorProvider.getCurrentAuditor().orElse("Internal"));
        event.setCreatedDate(java.util.Date.from(Instant.now()));
        repository.save(event);
    }
}
