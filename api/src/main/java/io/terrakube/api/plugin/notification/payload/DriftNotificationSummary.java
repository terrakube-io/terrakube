package io.terrakube.api.plugin.notification.payload;

import java.util.Date;

/**
 * Summary of resource drift detected during a workspace drift check run.
 */
public record DriftNotificationSummary(Integer add, Integer change, Integer destroy, Date firstSeen) {

    public String formattedCounts() {
        if (add == null || change == null || destroy == null) {
            return "Changes detected in plan";
        }
        return String.format("+%d to add, ~%d to change, -%d to destroy", add, change, destroy);
    }
}
