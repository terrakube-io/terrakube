package io.terrakube.api.plugin.registry;

import io.terrakube.api.plugin.registry.RegistryChangeFeed.Change;
import io.terrakube.api.plugin.registry.RegistryChangeFeed.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.terrakube.api.plugin.registry.RegistryChangeFeed.KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class RegistryChangeFeedTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final RegistryChangeFeed feed = new RegistryChangeFeed(redis);

    @AfterEach
    void close() {
        feed.close();
    }

    private void history(String... entries) {
        doReturn(List.of(entries)).when(redis).execute(any(RedisScript.class), eq(List.of(KEY)),
                anyString(), eq("255"));
    }

    @Test
    void anEmptyBootstrapDoesNotLoseTheFirstChangeOrInvalidateAnIdleCacheRepeatedly() {
        UUID cursor = UUID.randomUUID();
        history();
        assertThat(feed.read(null)).isEqualTo(new Page(null, false, List.of()));
        history(cursor + "/infra/provider");
        assertThat(feed.read(null)).isEqualTo(new Page(cursor, true, List.of()));
        assertThat(feed.read(cursor)).isEqualTo(new Page(cursor, false, List.of()));
        assertThat(feed.read(UUID.randomUUID())).isEqualTo(new Page(cursor, true, List.of()));
        history();
        assertThat(feed.read(cursor)).isEqualTo(new Page(null, true, List.of()));
    }

    @Test
    void independentReadersSeeChangesInPublicationOrder() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID latest = UUID.randomUUID();
        history(latest + "/infra/example", second + "/infra/network/aws", first + "/other/module/azurerm");
        Page expected = new Page(latest, false, List.of(
                new Change("module", "infra", "network", "aws"),
                new Change("provider", "infra", "example", null)));
        assertThat(feed.read(first)).isEqualTo(expected);
        assertThat(feed.read(second)).isEqualTo(new Page(latest, false, expected.changes().subList(1, 2)));
        assertThat(feed.read(first)).isEqualTo(expected);
    }

    @Test
    void unrecognizedHistoryCannotReturnPartialSuccess() {
        history(UUID.randomUUID() + "/infra/example", "malformed");
        assertThatThrownBy(() -> feed.read(UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
        history(UUID.randomUUID() + "/infra/A bad address/aws");
        assertThatThrownBy(() -> feed.read(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noSecretsOrArbitraryPathsCanEnterTheFeed() {
        feed.module("infra", "network", "aws/other");
        feed.module("infra", null, "aws");
        feed.provider("infra", "https://example.com/x");
        feed.provider("infra", "p".repeat(129));
        verifyNoInteractions(redis);
    }

    @Test
    void aRedisFailureCannotFailPublicationOrDisableSubsequentChanges() throws Exception {
        var attempts = new LinkedBlockingQueue<String>();
        doAnswer(invocation -> {
            String row = invocation.getArgument(2);
            attempts.add(row);
            if (row.endsWith("/first")) {
                throw new IllegalStateException("Redis temporarily unavailable");
            }
            return 1L;
        }).when(redis).execute(any(RedisScript.class), eq(List.of(KEY)), anyString(), eq("255"), eq("900"));

        feed.provider("infra", "first");
        feed.provider("infra", "second");
        assertThat(attempts.poll(5, TimeUnit.SECONDS)).endsWith("/infra/first");
        assertThat(attempts.poll(5, TimeUnit.SECONDS)).endsWith("/infra/second");
    }

    @Test
    void rollsBackHintsAndWritesOnlyAfterCommitOnAnotherThread() throws Exception {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(
                new DriverManagerDataSource("jdbc:h2:mem:registryHints")));
        record Write(String value, boolean insideTransaction, Thread writer) {}
        var writes = new LinkedBlockingQueue<Write>();
        doAnswer(invocation -> {
            writes.add(new Write(invocation.getArgument(2), TransactionSynchronizationManager.isActualTransactionActive(),
                    Thread.currentThread()));
            return 1L;
        }).when(redis).execute(any(RedisScript.class), eq(List.of(KEY)), anyString(), eq("255"), eq("900"));

        tx.executeWithoutResult(status -> {
            feed.provider("infra", "aborted");
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(status -> {
            feed.module("infra", "network", "aws");
            assertThat(writes).isEmpty();
        });
        Write write = writes.poll(5, TimeUnit.SECONDS);
        assertThat(write).isNotNull();
        assertThat(write.writer()).isNotSameAs(Thread.currentThread());
        assertThat(write.insideTransaction()).isFalse();
        assertThat(write.value()).endsWith("/infra/network/aws");
        assertThat(UUID.fromString(write.value().split("/")[0])).isNotNull();
    }
}
