package io.terrakube.api.plugin.announcement;

import io.terrakube.api.plugin.announcement.PublicAnnouncementController.PublicAnnouncementDto;
import io.terrakube.api.repository.AnnouncementRepository;
import io.terrakube.api.rs.announcement.Announcement;
import io.terrakube.api.rs.announcement.AnnouncementSeverity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Per-pod in-memory cache for active login-screen global announcements so steady-state
 * unauthenticated traffic to {@code /public/v1/announcements} avoids hitting the database
 * and does not expose internal announcement UUIDs.
 */
@Service
@RequiredArgsConstructor
public class PublicAnnouncementCacheService {

    static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final AnnouncementRepository announcementRepository;

    private volatile CachedSnapshot cachedSnapshot;

    public List<PublicAnnouncementDto> getActiveLoginAnnouncements(Instant now) {
        CachedSnapshot snapshot = getOrRefreshSnapshot();
        Date nowDate = Date.from(now);
        return snapshot.entries().stream()
                .filter(entry -> isWithinScheduleWindow(entry, nowDate))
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

    public void evict() {
        cachedSnapshot = null;
    }

    private CachedSnapshot getOrRefreshSnapshot() {
        CachedSnapshot current = cachedSnapshot;
        Instant now = Instant.now();
        if (current != null && now.isBefore(current.loadedAt().plus(CACHE_TTL))) {
            return current;
        }
        synchronized (this) {
            current = cachedSnapshot;
            now = Instant.now();
            if (current != null && now.isBefore(current.loadedAt().plus(CACHE_TTL))) {
                return current;
            }
            List<CachedEntry> entries = announcementRepository.findActiveLoginGlobalAnnouncements().stream()
                    .map(CachedEntry::from)
                    .toList();
            CachedSnapshot refreshed = new CachedSnapshot(now, entries);
            cachedSnapshot = refreshed;
            return refreshed;
        }
    }

    private static boolean isWithinScheduleWindow(CachedEntry entry, Date now) {
        if (entry.startsAt() != null && entry.startsAt().after(now)) {
            return false;
        }
        return entry.endsAt() == null || entry.endsAt().after(now);
    }

    private static String computeOpaqueKey(UUID id, Date updatedDate) {
        String raw = id + ":" + (updatedDate != null ? updatedDate.getTime() : 0L);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record CachedSnapshot(Instant loadedAt, List<CachedEntry> entries) {}

    private record CachedEntry(
            String key,
            String title,
            String message,
            AnnouncementSeverity severity,
            Date startsAt,
            Date endsAt,
            Date updatedDate) {

        static CachedEntry from(Announcement announcement) {
            return new CachedEntry(
                    computeOpaqueKey(announcement.getId(), announcement.getUpdatedDate()),
                    announcement.getTitle(),
                    announcement.getMessage(),
                    announcement.getSeverity(),
                    announcement.getStartsAt(),
                    announcement.getEndsAt(),
                    announcement.getUpdatedDate());
        }
    }
}
