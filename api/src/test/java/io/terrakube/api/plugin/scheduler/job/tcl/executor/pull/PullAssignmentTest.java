package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PullAssignmentTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
    private final PullExecutorService service = new PullExecutorService(db, null, null, null, null, null, null);
    private final PullIdentity.Runner runner = new PullIdentity.Runner("worker", "agent");

    @BeforeEach
    void setup() {
        db.execute("create table job(id int primary key, status varchar)");
        db.execute("create table step(id varchar primary key, status varchar)");
        db.execute("create table pull_runner(runner_id varchar, last_seen bigint, runner_state varchar)");
        db.execute("""
                create table pull_assignment(offer_id varchar, runner_id varchar, phase varchar, deadline_ms bigint,
                    job_id int, step_id varchar, workspace_id varchar, payload varchar)
                """);
        db.update("insert into job values (1, 'running')");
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
        service.report(runner, "offer", false);
        assertTrue(service.holds("workspace"));
        service.report(runner, "offer", true);
        service.report(runner, "offer", true);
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
        assertEquals("EXPIRED", db.queryForObject("select phase from pull_assignment", String.class));
        assertNull(db.queryForObject("select payload from pull_assignment", String.class));
    }
}
