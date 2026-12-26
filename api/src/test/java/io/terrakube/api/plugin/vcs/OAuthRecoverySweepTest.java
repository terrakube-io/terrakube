package io.terrakube.api.plugin.vcs;

import io.terrakube.api.repository.VcsRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OAuthRecoverySweepTest {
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
