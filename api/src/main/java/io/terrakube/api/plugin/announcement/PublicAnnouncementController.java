package io.terrakube.api.plugin.announcement;

import io.terrakube.api.rs.announcement.AnnouncementSeverity;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Intentional exception to Elide-only reads: serves active login-screen global announcements for
 * unauthenticated users on {@code /login}. Reads exclusively from the in-memory
 * {@link PublicAnnouncementCacheService} snapshot so anonymous requests never query the database
 * and never expose internal announcement UUIDs. {@code X-Server-Time} is set by
 * {@link ServerTimeResponseFilter}.
 */
@RestController
@RequestMapping("/public/v1/announcements")
@RequiredArgsConstructor
public class PublicAnnouncementController {

    private final PublicAnnouncementCacheService publicAnnouncementCacheService;

    @GetMapping
    public ResponseEntity<PublicAnnouncementsResponse> getActiveLoginAnnouncements() {
        Instant now = Instant.now();
        List<PublicAnnouncementDto> announcements = publicAnnouncementCacheService.getActiveLoginAnnouncements(now);

        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-cache")
                .body(new PublicAnnouncementsResponse(now, announcements));
    }

    public record PublicAnnouncementsResponse(Instant serverTime, List<PublicAnnouncementDto> announcements) {}

    public record PublicAnnouncementDto(
            String key,
            String title,
            String message,
            AnnouncementSeverity severity,
            Instant startsAt,
            Instant endsAt,
            Instant updatedDate) {}
}
