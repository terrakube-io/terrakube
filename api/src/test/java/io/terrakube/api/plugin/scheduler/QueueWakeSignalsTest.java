package io.terrakube.api.plugin.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class QueueWakeSignalsTest {

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, Object> values = mock(ValueOperations.class);
    private final QueueWakeSignals signals = new QueueWakeSignals(redisTemplate);

    QueueWakeSignalsTest() {
        doReturn(values).when(redisTemplate).opsForValue();
    }

    @Test
    void aWakeIsClaimedOnceUntilItStarts() {
        doReturn(true).when(values).setIfAbsent("queue-head-wake:7", "1", QueueWakeSignals.PENDING_WAKE_TTL);
        assertThat(signals.claimWake(7)).isTrue();

        doReturn(false).when(values).setIfAbsent("queue-head-wake:7", "1", QueueWakeSignals.PENDING_WAKE_TTL);
        assertThat(signals.claimWake(7)).isFalse();

        signals.releaseWake(7);
        verify(redisTemplate).delete("queue-head-wake:7");
    }

    @Test
    void withoutRedisEveryWakeGoesAhead() {
        doThrow(new RedisConnectionFailureException("down")).when(redisTemplate).opsForValue();
        doThrow(new RedisConnectionFailureException("down")).when(redisTemplate).delete(anyString());

        assertThat(signals.claimWake(7)).isTrue();
        assertThat(signals.unreachable(List.of("agent:a"))).isEmpty();
        assertThatCode(() -> signals.releaseWake(7)).doesNotThrowAnyException();
        assertThatCode(() -> signals.markUnreachable("agent:a")).doesNotThrowAnyException();
        assertThatCode(() -> signals.markReachable("agent:a")).doesNotThrowAnyException();
    }

    @Test
    void anUnreachableTargetIsRememberedForOneTick() {
        signals.markUnreachable("agent:a");

        verify(values).set("executor-target-unreachable:agent:a", "1", QueueWakeSignals.UNREACHABLE_TTL);
        assertThat(QueueWakeSignals.UNREACHABLE_TTL.toSeconds()).isEqualTo(ScheduleJobService.JOB_CONTEXT_INTERVAL);
    }

    @Test
    void aReachableTargetIsForgotten() {
        signals.markReachable("agent:a");

        verify(redisTemplate).delete("executor-target-unreachable:agent:a");
    }

    @Test
    void readsWhichTargetsAreUnreachableInOneCall() {
        doReturn(Arrays.asList(null, "1")).when(values)
                .multiGet(List.of("executor-target-unreachable:agent:a", "executor-target-unreachable:default"));

        Set<String> unreachable = signals.unreachable(List.of("agent:a", "agent:a", "default"));

        assertThat(unreachable).containsExactly("default");
    }

    @Test
    void readsTheMatchingTarget() {
        doReturn(List.of("1")).when(values).multiGet(List.of("executor-target-unreachable:agent:a"));

        assertThat(signals.unreachable(List.of("agent:a"))).containsExactly("agent:a");
    }

    @Test
    void noTargetsNoRedisCall() {
        assertThat(signals.unreachable(List.of())).isEmpty();
        verifyNoInteractions(values);
    }
}
