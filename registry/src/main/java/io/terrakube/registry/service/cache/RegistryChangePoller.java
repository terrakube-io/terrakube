package io.terrakube.registry.service.cache;

import io.terrakube.registry.service.cache.RegistryChangeClient.Change;
import io.terrakube.registry.service.cache.RegistryChangeClient.Page;
import io.terrakube.registry.service.search.RegistryPathValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * One small request per active replica, never on an install's critical path. Expiry still works
 * during a rolling API upgrade or Redis outage. A hint cannot grant access or supply any content.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "io.terrakube.registry.change-feed.enabled", matchIfMissing = true)
public class RegistryChangePoller {

    private final RegistryChangeClient client;
    private final RegistryCacheKeys keys;
    private UUID cursor;
    private int skipped;
    private int backoff;

    @Scheduled(fixedDelayString = "${io.terrakube.registry.change-feed.interval-seconds:3}", timeUnit = TimeUnit.SECONDS)
    public synchronized void poll() {
        if (!keys.hasEntries()) {
            return;
        }
        if (skipped > 0) {
            skipped--;
            return;
        }
        try {
            Page page = client.changes(cursor);
            if (!valid(page)) {
                throw new IllegalStateException("Incomplete registry change response");
            }
            if (page.reset()) {
                keys.reset();
            } else {
                page.changes().forEach(keys::invalidate);
            }
            cursor = page.cursor();
            if (backoff != 0) {
                log.info("Registry cache change feed recovered");
                backoff = 0;
            }
        } catch (RuntimeException ex) {
            if (backoff == 0) {
                log.warn("Registry change feed unavailable, using cache expiry ({})", ex.getClass().getSimpleName());
            }
            backoff = Math.min(19, backoff * 2 + 1);
            skipped = backoff;
        }
    }

    private boolean valid(Page page) {
        if (page == null || page.changes() == null || page.reset() == null || page.changes().size() > 256) {
            return false;
        }
        if (page.reset()) {
            return page.changes().isEmpty();
        }
        if (page.changes().isEmpty()) {
            return java.util.Objects.equals(cursor, page.cursor());
        }
        return page.cursor() != null && !page.cursor().equals(cursor)
                && page.changes().stream().allMatch(RegistryChangePoller::validChange);
    }

    private static boolean validChange(Change change) {
        if (change == null || !RegistryPathValidator.isValidIdentifiers(change.organization(), change.name())) {
            return false;
        }
        return ("provider".equals(change.kind()) && change.provider() == null)
                || ("module".equals(change.kind()) && RegistryPathValidator.isValidIdentifier(change.provider()));
    }
}
