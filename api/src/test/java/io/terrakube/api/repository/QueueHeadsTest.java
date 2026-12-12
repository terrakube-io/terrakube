package io.terrakube.api.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.terrakube.api.repository.JobRepository.QueueHead;

class QueueHeadsTest {

    private static Object[] row(String target, long jobId) {
        return new Object[] {target, jobId};
    }

    @Test
    void oneHeadPerQueueOldestFirst() {
        List<QueueHead> heads = QueueHeads.merge(List.of(row("default", 9), row("agent:a", 4)), List.of());

        assertThat(heads).containsExactly(new QueueHead(4, "agent:a"), new QueueHead(9, "default"));
    }

    @Test
    void aJobWithoutAPlaceIsAHeadOnlyAheadOfItsQueue() {
        List<QueueHead> heads = QueueHeads.merge(
                List.<Object[]>of(row("agent:a", 10)),
                List.of(row("agent:a", 5), row("agent:a", 12), row("default", 20)));

        // 5 is older than the head of its queue, 12 waits behind it, 20 has a queue of its own.
        assertThat(QueueHeads.jobIds(heads)).containsExactly(5, 10, 20);
    }

    @Test
    void noRowsNoHeads() {
        assertThat(QueueHeads.merge(List.of(), List.of())).isEmpty();
    }
}
