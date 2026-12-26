package io.terrakube.api.rs.hooks.notification;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.notification.NotificationEventType;
import io.terrakube.api.rs.notification.NotificationTrigger;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationTriggerValidationHookTest {

    private final NotificationTriggerValidationHook hook = new NotificationTriggerValidationHook();

    @Test
    void rejectsJobStatusTriggerWithoutJobStatusAndDriftTriggerWithJobStatus() {
        RequestScope scope = Mockito.mock(RequestScope.class);

        NotificationTrigger explicitNull = new NotificationTrigger();
        explicitNull.setEventType(null);
        explicitNull.setJobStatus(JobStatus.completed);
        assertThatThrownBy(() -> hook.execute(LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH, explicitNull, scope, Optional.empty()))
                .isInstanceOf(BadRequestException.class);

        NotificationTrigger jobStatusMissing = new NotificationTrigger();
        jobStatusMissing.setEventType(NotificationEventType.JOB_STATUS);
        jobStatusMissing.setJobStatus(null);
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.CREATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH,
                jobStatusMissing,
                scope,
                Optional.empty()))
                .isInstanceOf(BadRequestException.class);

        NotificationTrigger driftWithStatus = new NotificationTrigger();
        driftWithStatus.setEventType(NotificationEventType.DRIFT_DETECTED);
        driftWithStatus.setJobStatus(JobStatus.completed);
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH,
                driftWithStatus,
                scope,
                Optional.empty()))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void acceptsValidJobStatusAndDriftDetectedTriggers() {
        RequestScope scope = Mockito.mock(RequestScope.class);

        NotificationTrigger jobTrigger = new NotificationTrigger();
        jobTrigger.setEventType(NotificationEventType.JOB_STATUS);
        jobTrigger.setJobStatus(JobStatus.failed);
        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.CREATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH,
                jobTrigger,
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();

        NotificationTrigger driftTrigger = new NotificationTrigger();
        driftTrigger.setEventType(NotificationEventType.DRIFT_DETECTED);
        driftTrigger.setJobStatus(null);
        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.CREATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH,
                driftTrigger,
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();
    }
}
