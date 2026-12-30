package io.terrakube.api.plugin.proxy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

/** Per API replica. Admission is atomic across both budgets; no lock is held during the request. */
@Component
final class ProxyRequestLimiter {
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();
    private static final int MAX_KEYS = 65_536;
    private final Map<Object, Bucket> buckets = new HashMap<>();
    private final Limits workspace;
    private final Limits principal;
    private final LongSupplier clock;
    private final int maxKeys;
    private long lastSweep;

    @Autowired
    ProxyRequestLimiter(
            @Value("${io.terrakube.proxy.workspace.concurrency:4}") int workspaceConcurrency,
            @Value("${io.terrakube.proxy.workspace.requests-per-minute:120}") int workspaceRate,
            @Value("${io.terrakube.proxy.workspace.burst:12}") int workspaceBurst,
            @Value("${io.terrakube.proxy.principal.concurrency:8}") int principalConcurrency,
            @Value("${io.terrakube.proxy.principal.requests-per-minute:240}") int principalRate,
            @Value("${io.terrakube.proxy.principal.burst:24}") int principalBurst) {
        this(new Limits(workspaceConcurrency, workspaceRate, workspaceBurst),
                new Limits(principalConcurrency, principalRate, principalBurst), System::nanoTime);
    }

    ProxyRequestLimiter(Limits workspace, Limits principal, LongSupplier clock) {
        this(workspace, principal, clock, MAX_KEYS);
    }

    ProxyRequestLimiter(Limits workspace, Limits principal, LongSupplier clock, int maxKeys) {
        this.workspace = workspace;
        this.principal = principal;
        this.clock = clock;
        this.maxKeys = maxKeys;
        lastSweep = clock.getAsLong();
    }

    record Limits(int concurrency, int perMinute, int burst) {
        Limits {
            if (concurrency < 1 || perMinute < 1 || burst < 1) {
                throw new IllegalArgumentException("Proxy concurrency, rate and burst must be positive");
            }
        }
    }

    private record Caller(String issuer, String subject) {
        static Caller current() {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth instanceof JwtAuthenticationToken jwt) {
                var token = jwt.getToken();
                String issuer = token.getClaimAsString("iss");
                // Terrakube PAT subjects are display names. Share the owner's budget across PATs.
                String email = token.getClaimAsString("email");
                if ("Terrakube".equals(issuer) && email != null && !email.isBlank()) {
                    return new Caller(issuer, email.trim().toLowerCase(Locale.ROOT));
                }
                return new Caller(issuer, token.getSubject());
            }
            return new Caller(null, auth == null ? null : auth.getName());
        }
    }

    ResponseEntity<String> execute(UUID workspaceId, Supplier<ResponseEntity<String>> action) {
        Caller caller = Caller.current();
        long retryAfter = acquire(workspaceId, caller);
        if (retryAfter > 0) {
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                    .body("Proxy request limit reached");
        }
        try {
            return action.get();
        } finally {
            synchronized (this) {
                buckets.get(workspaceId).active--;
                buckets.get(caller).active--;
            }
        }
    }

    private synchronized long acquire(UUID workspaceId, Caller caller) {
        long now = clock.getAsLong();
        if (now - lastSweep >= MINUTE) {
            // Only forget fully replenished, idle keys. Never evict active permits or reset a depleted budget.
            buckets.values().removeIf(bucket -> bucket.idle(now));
            lastSweep = now;
        }

        Bucket team = buckets.get(workspaceId);
        Bucket user = buckets.get(caller);
        int missing = (team == null ? 1 : 0) + (user == null ? 1 : 0);
        if (buckets.size() + missing > maxKeys) {
            return 60;
        }
        if (team == null) {
            team = new Bucket(workspace, now);
        }
        if (user == null) {
            user = new Bucket(principal, now);
        }
        long delay = Math.max(team.retryAfter(now), user.retryAfter(now));
        if (delay == 0) {
            team.admit();
            user.admit();
            buckets.put(workspaceId, team);
            buckets.put(caller, user);
        }
        return delay;
    }

    private static final class Bucket {
        private final Limits limits;
        private long updated;
        private double tokens;
        private int active;

        Bucket(Limits limits, long now) {
            this.limits = limits;
            tokens = limits.burst();
            updated = now;
        }

        private double available(long now) {
            return Math.min(limits.burst(), tokens + (double) (now - updated) * limits.perMinute() / MINUTE);
        }

        boolean idle(long now) {
            return active == 0 && available(now) >= limits.burst();
        }

        long retryAfter(long now) {
            tokens = available(now);
            updated = now;
            if (tokens < 1) {
                return (long) Math.ceil((1 - tokens) * 60 / limits.perMinute());
            }
            return active >= limits.concurrency() ? 1 : 0;
        }

        void admit() {
            tokens--;
            active++;
        }
    }
}
