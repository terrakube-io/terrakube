package io.terrakube.api.plugin.announcement;

import io.terrakube.api.rs.announcement.AnnouncementSeverity;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Date;
import java.util.List;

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
                .header("Cache-Control", "public, max-age=30")
                .header(ServerTimeResponseFilter.SERVER_TIME_HEADER, now.toString())
                .body(new PublicAnnouncementsResponse(now, announcements));
    }

    public record PublicAnnouncementsResponse(Instant serverTime, List<PublicAnnouncementDto> announcements) {}

    public record PublicAnnouncementDto(
            String key,
            String title,
            String message,
            AnnouncementSeverity severity,
            Date startsAt,
            Date endsAt,
            Date updatedDate) {}
}
