package io.terrakube.api.plugin.vcs;

import io.terrakube.api.repository.VcsRepository;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OAuthRecoverySweepTest {
    @Test
    void providerRetryHintsAreTrimmedAndBounded() {
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        assertThat(OAuthRecovery.retryAfter(" 120 ", now)).isEqualTo(120);
        assertThat(OAuthRecovery.retryAfter("-10", now)).isZero();
        assertThat(OAuthRecovery.retryAfter("invalid", now)).isZero();
        assertThat(OAuthRecovery.retryAfter("Wed, 31 Dec 2025 23:59:59 GMT", now)).isZero();
        assertThat(OAuthRecovery.retryAfter(" Thu, 1 Jan 2026 00:01:00 GMT ", now)).isEqualTo(60);
    }

    @Test
    @SuppressWarnings("unchecked")
    void repeatedScansSkipLocalDuplicatesAndShutdownWaitsForActiveWork() throws Exception {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        VcsRepository repository = mock(VcsRepository.class);
        OAuthRecovery recovery = mock(OAuthRecovery.class);
        var active = UUID.randomUUID();
        var next = UUID.randomUUID();
        when(repository.dueForRefresh(any(), any(), eq(PageRequest.of(0, 32))))
                .thenReturn(List.of(active), List.of(active, next));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(recovery).refresh(active, "sweep");
        var sweep = new OAuthRecoverySweep(redis, repository, recovery);
        try {
            assertThat(sweep.scan()).isTrue();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(sweep.scan()).isTrue();
            verify(recovery, timeout(5000)).refresh(next, "sweep");
            var shutdown = CompletableFuture.runAsync(sweep::stop);
            var workers = (ExecutorService) ReflectionTestUtils.getField(sweep, "workers");
            org.awaitility.Awaitility.await().until(workers::isShutdown);
            assertThat(sweep.scan()).isFalse();
            assertThat(shutdown.isDone()).isFalse();
            release.countDown();
            shutdown.get(5, TimeUnit.SECONDS);
            verify(recovery).refresh(active, "sweep");
        } finally {
            release.countDown();
            sweep.stop();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectionReleasesCapacityAndDoesNotConfirmMigration() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        var repository = mock(VcsRepository.class);
        when(repository.dueForRefresh(any(), any(), any())).thenReturn(List.of(UUID.randomUUID()));
        var sweep = new OAuthRecoverySweep(redis, repository, mock(OAuthRecovery.class));
        ((ExecutorService) ReflectionTestUtils.getField(sweep, "workers")).shutdown();
        assertThat(sweep.scan()).isFalse();
        assertThat(sweep.scan()).isFalse();
        assertThat(((Semaphore) ReflectionTestUtils.getField(sweep, "capacity")).availablePermits()).isEqualTo(32);
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanRequiresLeaseAndDispatchesDueIdsWithoutBlocking() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(false, true);
        VcsRepository repository = mock(VcsRepository.class);
        OAuthRecovery recovery = mock(OAuthRecovery.class);
        UUID id = UUID.randomUUID();
        when(repository.dueForRefresh(any(), any(), eq(PageRequest.of(0, 32)))).thenReturn(List.of(id));
        OAuthRecoverySweep sweep = new OAuthRecoverySweep(redis, repository, recovery);
        try {
            sweep.scan();
            verifyNoInteractions(repository, recovery);
            sweep.scan();
            verify(recovery, timeout(5000)).refresh(id, "sweep");
        } finally {
            sweep.stop();
        }
    }
}
