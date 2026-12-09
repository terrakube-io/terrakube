package io.terrakube.api.rs.hooks.announcement;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.announcement.PublicAnnouncementCacheService;
import io.terrakube.api.rs.announcement.Announcement;
import io.terrakube.api.rs.announcement.AnnouncementScheduleType;
import io.terrakube.api.rs.announcement.AnnouncementScope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class AnnouncementManageHook implements LifeCycleHook<Announcement> {

    private static final int MAX_TITLE_LENGTH = 120;

    private final PublicAnnouncementCacheService publicAnnouncementCacheService;

    @Override
    public void execute(
            LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase,
            Announcement announcement,
            RequestScope requestScope,
            Optional<ChangeSpec> changeSpec) {
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
            if (operation == LifeCycleHookBinding.Operation.CREATE
                    || operation == LifeCycleHookBinding.Operation.UPDATE
                    || operation == LifeCycleHookBinding.Operation.DELETE) {
                try {
                    publicAnnouncementCacheService.refresh();
                } catch (Exception e) {
                    log.error("Failed to refresh public announcement cache after commit", e);
                }
            }
            return;
        }
        if (transactionPhase != LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.CREATE && operation != LifeCycleHookBinding.Operation.UPDATE) {
            return;
        }

        validate(announcement);
    }

    private void validate(Announcement announcement) {
        if (announcement == null) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "Announcement payload is required");
        }
        validateTitleAndMessage(announcement);
        validateScopeAndOrganization(announcement);
        validateScheduleWindow(announcement);
    }

    private void validateTitleAndMessage(Announcement announcement) {
        String title = announcement.getTitle();
        if (title == null || title.isBlank()) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "title is required");
        }
        String trimmedTitle = title.trim();
        if (trimmedTitle.length() > MAX_TITLE_LENGTH) {
            throw new AnnouncementValidationException(
                    HttpStatus.BAD_REQUEST.value(), "title must be at most " + MAX_TITLE_LENGTH + " characters");
        }
        announcement.setTitle(trimmedTitle);

        if (announcement.getMessage() == null || announcement.getMessage().isBlank()) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "message is required");
        }
    }

    private void validateScopeAndOrganization(Announcement announcement) {
        if (announcement.getSeverity() == null) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "severity is required");
        }
        if (announcement.getScope() == null) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "scope is required");
        }
        if (announcement.getScope() == AnnouncementScope.GLOBAL && announcement.getOrganization() != null) {
            throw new AnnouncementValidationException(
                    HttpStatus.BAD_REQUEST.value(), "Global announcements cannot be linked to an organization");
        }
        if (announcement.getScope() == AnnouncementScope.ORGANIZATION) {
            if (announcement.getOrganization() == null) {
                throw new AnnouncementValidationException(
                        HttpStatus.BAD_REQUEST.value(), "Organization-scoped announcements must reference an organization");
            }
            if (announcement.isDisplayOnLogin()) {
                throw new AnnouncementValidationException(
                        HttpStatus.BAD_REQUEST.value(), "Only global announcements can be displayed on the login screen");
            }
        }
    }

    private void validateScheduleWindow(Announcement announcement) {
        if (announcement.getScheduleType() == null) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "scheduleType is required");
        }
        Instant startsAt = announcement.getStartsAt();
        Instant endsAt = announcement.getEndsAt();
        if (announcement.getScheduleType() == AnnouncementScheduleType.SCHEDULED && (startsAt == null || endsAt == null)) {
            throw new AnnouncementValidationException(
                    HttpStatus.BAD_REQUEST.value(), "Scheduled announcements require both startsAt and endsAt");
        }
        if (startsAt != null && endsAt != null && !endsAt.isAfter(startsAt)) {
            throw new AnnouncementValidationException(HttpStatus.BAD_REQUEST.value(), "endsAt must be after startsAt");
        }
    }
}
