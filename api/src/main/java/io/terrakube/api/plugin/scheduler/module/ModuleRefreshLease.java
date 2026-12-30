package io.terrakube.api.plugin.scheduler.module;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;

/**
 * One poll can claim several modules. The module ID and this poll's ID identify each claim.
 * A sync can make a module due again before the first worker finishes, even within the same second.
 */
public final class ModuleRefreshLease {
    private final UUID id = UUID.randomUUID();
    private final Instant expiresAt;

    public ModuleRefreshLease(Date expiresAt) {
        this.expiresAt = expiresAt.toInstant().truncatedTo(ChronoUnit.SECONDS);
    }

    public UUID id() {
        return id;
    }

    public Date expiry() {
        return Date.from(expiresAt);
    }
}
