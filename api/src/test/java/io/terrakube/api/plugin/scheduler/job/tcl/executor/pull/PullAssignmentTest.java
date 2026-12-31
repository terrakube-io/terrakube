package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PullAssignmentTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
    private final PullExecutorService service = new PullExecutorService(db, null, null, null, null, null, null);
    private final PullIdentity.Runner runner = new PullIdentity.Runner("worker", "agent");

    @BeforeEach
    void setup() {
        db.execute("create table job(id int primary key, status varchar, deleted boolean default false)");
        db.execute("create table step(id varchar primary key, status varchar)");
        db.execute("create table pull_runner(runner_id varchar, last_seen bigint, runner_state varchar)");
        db.execute("""
                create table pull_assignment(offer_id varchar, runner_id varchar, phase varchar, deadline_ms bigint,
                    job_id int, step_id varchar, workspace_id varchar, payload varchar)
                """);
        db.update("insert into job (id,status) values (1, 'running')");
        db.update("insert into step values ('step', 'running')");
        db.update("insert into pull_runner values ('worker', ?, 'ACTIVE')", System.currentTimeMillis());
        db.update("insert into pull_assignment values ('offer','worker','ACCEPTED',?,1,'step','workspace',null)",
                System.currentTimeMillis() + 90000);
    }

    @Test
    void wrongRunnerCannotCompleteAndOwnerCanRetryTerminalCompletion() {
        db.update("update step set status='completed'");
        var other = new PullIdentity.Runner("other", "agent");
        assertThrows(ResponseStatusException.class, () -> service.report(other, "offer", true));
        assertTrue(service.owns(1));
        assertEquals(PullExecutorService.HookState.WAITING, service.rejectionHook("step"));
        service.report(runner, "offer", false);
        assertTrue(service.holds("workspace"));
        service.report(runner, "offer", true);
        service.report(runner, "offer", true);
        assertEquals(PullExecutorService.HookState.DONE, service.rejectionHook("step"));
        assertFalse(service.holds("workspace"));
    }

    @Test
    void lostTerminalCallbackRequiresReconciliation() {
        service.report(runner, "offer", true);
        assertTrue(service.holds("workspace"));
        assertThrows(ResponseStatusException.class, () -> service.report(runner, "offer", false));
    }

    @Test
    void lateHeartbeatsCannotResurrectLostWork() {
        db.update("update pull_assignment set deadline_ms=0");
        assertThrows(ResponseStatusException.class, () -> service.report(runner, "offer", false));
        service.expire();
        assertTrue(service.owns(1));
        assertEquals("ORPHANED", db.queryForObject("select phase from pull_assignment", String.class));
    }

    @Test
    void unclaimedOffersEraseStagedContextAndFreeSlotOnExpiry() {
        db.update("update pull_assignment set phase='OFFERED',payload='sealed',deadline_ms=0");
        service.expire();
        assertFalse(service.owns(1));
        assertEquals(PullExecutorService.HookState.UNCLAIMED, service.rejectionHook("step"));
        assertEquals("EXPIRED", db.queryForObject("select phase from pull_assignment", String.class));
        assertNull(db.queryForObject("select payload from pull_assignment", String.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"completed", "pruned", "deleted"})
    void manualReleaseWakesQueueOnlyAfterCommit(String recoveryCase) {
        db.execute("alter table pull_assignment add agent_id varchar default 'agent'");
        db.update("update pull_assignment set phase='ORPHANED'");
        db.update("update job set status='waitingApproval'");
        ObjectProvider<ScheduleJobService> provider = mock();
        ScheduleJobService scheduler = mock();
        when(provider.getObject()).thenReturn(scheduler);
        var recovery = new PullExecutorService(db, null, null, null, null, null, provider);
        assertThrows(ResponseStatusException.class, () -> recovery.resolve("agent", "offer"));
        switch (recoveryCase) {
            case "pruned" -> {
                db.update("delete from step");
                db.update("delete from job");
            }
            case "deleted" -> db.update("update job set deleted=true");
            default -> db.update("update step set status='completed'");
        }
        TransactionSynchronizationManager.initSynchronization();
        try {
            recovery.resolve("agent", "offer");
            verifyNoInteractions(scheduler);
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
            verify(scheduler).wakeAgent("agent");
            assertFalse(service.holds("workspace"));
            if ("completed".equals(recoveryCase)) {
                assertEquals("waitingApproval", db.queryForObject("select status from job", String.class));
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void retentionPreservesHoldsAndDeniedKeys() {
        db.update("update pull_runner set runner_state='OFFLINE', last_seen=0");
        db.update("insert into pull_runner values ('denied',0,'REVOKED')");
        db.update("update pull_assignment set phase='ORPHANED',deadline_ms=0");
        service.pruneHistory();
        assertTrue(service.owns(1));
        assertEquals(2, db.queryForObject("select count(*) from pull_runner", Integer.class));
        db.update("update pull_assignment set phase='RESOLVED'");
        service.pruneHistory();
        assertEquals(0, db.queryForObject("select count(*) from pull_assignment", Integer.class));
        assertEquals("denied", db.queryForObject("select runner_id from pull_runner", String.class));
    }

    @Test
    void batchOnlyIncludesUnexpiredOffersForActiveRunners() {
        db.execute("alter table pull_assignment add poll_id varchar default 'poll'");
        db.update("update pull_assignment set phase='OFFERED'");
        assertEquals("poll", service.offers().getFirst().poll());
        db.update("update pull_runner set runner_state='REVOKED'");
        assertTrue(service.offers().isEmpty());
        db.update("update pull_runner set runner_state='ACTIVE'");
        db.update("update pull_assignment set deadline_ms=0");
        assertTrue(service.offers().isEmpty());
    }
}
