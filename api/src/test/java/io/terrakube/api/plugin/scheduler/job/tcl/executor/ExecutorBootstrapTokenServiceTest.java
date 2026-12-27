package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExecutorBootstrapTokenServiceTest {

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
    private final EncryptionService encryptionService = new EncryptionService();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExecutorBootstrapTokenService service;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(encryptionService, "internalToken", "test-internal-secret-for-bootstrap");
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new ExecutorBootstrapTokenService(redisTemplate, encryptionService, objectMapper, 10);
    }

    @Test
    void stageEncryptsAndStoresBySha256AndConsumeDeletesAtomically() throws Exception {
        Map<String, Object> store = new HashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), any(), eq(Duration.ofMinutes(10)));
        when(valueOps.getAndDelete(anyString())).thenAnswer(inv -> store.remove(inv.<String>getArgument(0)));

        ExecutorContext context = ExecutorContext.builder()
                .organizationId("org-1")
                .workspaceId("ws-1")
                .jobId("42")
                .stepId("step-1")
                .workspaceToken("ws-jwt")
                .executorServiceToken("svc-jwt")
                .build();

        String rawToken = service.stage(context);

        assertThat(rawToken).startsWith("tkb_");
        assertThat(ExecutorBootstrapTokenService.isValidFormat(rawToken)).isTrue();
        String expectedKey = ExecutorBootstrapTokenService.redisKeyFor(rawToken);
        assertThat(store).containsKey(expectedKey);
        assertThat(store.get(expectedKey).toString()).doesNotContain("ws-jwt");
        verify(valueOps).set(eq(expectedKey), anyString(), eq(Duration.ofMinutes(10)));

        Optional<String> firstClaim = service.consumeJson(rawToken);
        assertThat(firstClaim).isPresent();
        var decoded = objectMapper.readTree(firstClaim.get());
        assertThat(decoded.get("workspaceToken").asText()).isEqualTo("ws-jwt");
        assertThat(decoded.get("executorServiceToken").asText()).isEqualTo("svc-jwt");

        Optional<String> replayClaim = service.consumeJson(rawToken);
        assertThat(replayClaim).isEmpty();
    }

    @Test
    void consumeRejectsMalformedTokensWithoutQueryingRedis() {
        assertThat(service.consumeJson(null)).isEmpty();
        assertThat(service.consumeJson("")).isEmpty();
        assertThat(service.consumeJson("invalid_prefix")).isEmpty();
        assertThat(service.consumeJson("tkb_short")).isEmpty();
        verifyNoInteractions(redisTemplate);
    }
}
