package io.terrakube.api.plugin.announcement;

import io.terrakube.api.plugin.announcement.PublicAnnouncementController.PublicAnnouncementDto;
import io.terrakube.api.repository.AnnouncementRepository;
import io.terrakube.api.rs.announcement.Announcement;
import io.terrakube.api.rs.announcement.AnnouncementSeverity;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-pod in-memory snapshot for active login-screen global announcements.
 * Refreshed on application startup, on write commits via {@link io.terrakube.api.rs.hooks.announcement.AnnouncementManageHook},
 * and periodically every 30 seconds ({@link #scheduledRefresh()}) so unauthenticated requests to
 * {@code /public/v1/announcements} never query the database and never expose internal announcement UUIDs.
 * In multi-replica deployments, other API pods converge within the bounded 30-second scheduled refresh window.
 */
@Service
@RequiredArgsConstructor
public class PublicAnnouncementCacheService {

    private final AnnouncementRepository announcementRepository;

    private final AtomicReference<List<CachedEntry>> snapshot = new AtomicReference<>(List.of());

    public List<PublicAnnouncementDto> getActiveLoginAnnouncements(Instant now) {
        return snapshot.get().stream()
                .filter(entry -> isWithinScheduleWindow(entry, now))
                .map(entry -> new PublicAnnouncementDto(
                        entry.key(),
                        entry.title(),
                        entry.message(),
                        entry.severity(),
                        entry.startsAt(),
                        entry.endsAt(),
                        entry.updatedDate()))
                .toList();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        refresh();
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void scheduledRefresh() {
        refresh();
    }

    public synchronized void refresh() {
        List<CachedEntry> entries = announcementRepository.findActiveLoginGlobalAnnouncements().stream()
                .map(CachedEntry::from)
                .toList();
        snapshot.set(entries);
    }

    private static boolean isWithinScheduleWindow(CachedEntry entry, Instant now) {
        if (entry.startsAt() != null && entry.startsAt().isAfter(now)) {
            return false;
        }
        return entry.endsAt() == null || entry.endsAt().isAfter(now);
    }

    private record CachedEntry(
            String key,
            String title,
            String message,
            AnnouncementSeverity severity,
            Instant startsAt,
            Instant endsAt,
            Instant updatedDate) {

        static CachedEntry from(Announcement announcement) {
            Instant updatedAt = announcement.getUpdatedDate() != null
                    ? announcement.getUpdatedDate().toInstant()
                    : null;
            return new CachedEntry(
                    computeOpaqueKey(announcement.getId(), updatedAt),
                    announcement.getTitle(),
                    announcement.getMessage(),
                    announcement.getSeverity(),
                    announcement.getStartsAt(),
                    announcement.getEndsAt(),
                    updatedAt);
        }

        private static String computeOpaqueKey(UUID id, Instant updatedDate) {
            String raw = id + ":" + (updatedDate != null ? updatedDate.toEpochMilli() : 0L);
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash);
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
    }
}
