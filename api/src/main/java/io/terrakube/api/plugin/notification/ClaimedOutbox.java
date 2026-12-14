package io.terrakube.api.plugin.notification;

import java.util.Date;

import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.notification.NotificationEventType;

record ClaimedOutbox(
        NotificationConfiguration configuration,
        String payload,
        int attemptCount,
        Date lastAttemptAt,
        Integer jobId,
        JobStatus jobStatus,
        NotificationEventType eventType) {

    ClaimedOutbox(NotificationConfiguration configuration, String payload, int attemptCount, Date lastAttemptAt) {
        this(configuration, payload, attemptCount, lastAttemptAt, null, null, NotificationEventType.JOB_STATUS);
    }

    ClaimedOutbox(
            NotificationConfiguration configuration,
            String payload,
            int attemptCount,
            Date lastAttemptAt,
            Integer jobId,
            JobStatus jobStatus) {
        this(configuration, payload, attemptCount, lastAttemptAt, jobId, jobStatus, NotificationEventType.JOB_STATUS);
    }
}
