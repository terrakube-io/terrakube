package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.EnvelopeCrypto;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorClaimController;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorContext;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@lombok.extern.slf4j.Slf4j
@Service
@RequiredArgsConstructor
public class PullExecutorService {
    private final JdbcTemplate db;
    private final EncryptionService encryption;
    private final ObjectMapper mapper;
    private final JobRepository jobs;
    private final ReconciliationProperties properties;
    private final ObjectProvider<ExecutorClaimController> claims;
    private final ObjectProvider<ScheduleJobService> scheduler;
    @Value("${io.terrakube.executor.pull.enabled:false}")
    private boolean enabled;

    public boolean enabled() {
        return enabled && properties.isPerTargetFifoEnabled() && claims.getIfAvailable() != null;
    }

    private static final String WAITING = """
            from pull_runner r where r.agent_id=? and r.runner_state='ACTIVE' and r.poll_until>?
            and not exists (select 1 from pull_assignment a where a.runner_id=r.runner_id
                and a.phase in ('OFFERED','ACCEPTED','ORPHANED'))
            """;
    private static final String LIVE = "phase in ('OFFERED','ACCEPTED','ORPHANED')";

    public boolean available(Agent agent, String step) {
        if (!enabled()) return false;
        String id = agent.getId().toString();
        return available(id, step, agent.getMaxConcurrency());
    }

    private boolean available(String id, String step, int limit) {
        return count("select count(*) from pull_assignment where step_id=? and " + LIVE, step) == 0
                && count("select count(*) from pull_assignment where agent_id=? and " + LIVE, id) < limit
                && count("select count(*) " + WAITING, id, System.currentTimeMillis()) > 0;
    }

    public java.util.Map<String, Long> demand(String token) {
        if (!enabled()) throw PullIdentity.denied();
        String agent = db.queryForList("select agent_id from pull_authority where metrics=?", String.class,
                PullIdentity.digest(token)).stream().findFirst().orElseThrow(PullIdentity::denied);
        long busy = count("select count(*) from pull_assignment where agent_id=? and phase in ('ACCEPTED','ORPHANED')", agent);
        return java.util.Map.of("busy", busy, "pending", jobs.pullDemand("agent:" + agent));
    }

    private int count(String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }

    public boolean holds(String workspace) {
        return count("select count(*) from pull_assignment where workspace_id=? and phase in ('ACCEPTED','ORPHANED')",
                workspace) > 0;
    }

    public boolean owns(int job) {
        return count("select count(*) from pull_assignment where job_id=? and phase in ('ACCEPTED','ORPHANED')", job) > 0;
    }

    public enum HookState { UNCLAIMED, WAITING, DONE }

    public HookState rejectionHook(String step) {
        return db.query("""
                select phase from pull_assignment where step_id=? and phase<>'EXPIRED'
                """, (rs, row) -> switch (rs.getString(1)) {
                    case "FINISHED", "RESOLVED" -> HookState.DONE;
                    default -> HookState.WAITING;
                }, step).stream().findFirst().orElse(HookState.UNCLAIMED);
    }

    record Slot(String runner, String poll, String publicKey) {}
    record Offer(String assignmentId, long expiresAt) {}

    // Always acquire the Agent before its authority and runner rows, even during first enrollment.
    public static boolean lockAgent(JdbcTemplate db, String id) {
        return db.update("update agent set max_concurrency=max_concurrency where id=? and dispatch_mode='PULL'", id) == 1;
    }

    // Serialize allocation per Agent across API replicas. The Quartz lock protects only one job.
    @Transactional
    public void send(Agent agent, ExecutorContext context) {
        String id = agent.getId().toString();
        if (!lockAgent(db, id)) return;
        if (db.update("update pull_authority set agent_id=agent_id where agent_id=?", id) != 1) return;
        Integer limit = db.queryForList("select max_concurrency from agent where id=? and dispatch_mode='PULL'",
                Integer.class, id).stream().findFirst().orElse(null);
        if (!enabled() || limit == null || !available(id, context.getStepId(), limit)) return;
        long now = System.currentTimeMillis();
        var slots = db.query("select runner_id,poll_id,response_key " + WAITING + " order by poll_until",
                (rs, n) -> new Slot(rs.getString(1), rs.getString(2), rs.getString(3)), id, now);
        if (slots.isEmpty()) return;
        Slot slot = slots.getFirst();
        if (db.update("update pull_runner set poll_until=0 where runner_id=? and poll_id=? and poll_until>? and runner_state='ACTIVE'",
                slot.runner(), slot.poll(), now) != 1) return;
        try {
            context.setUseApiStorageStreaming(true);
            db.update("""
                    insert into pull_assignment (offer_id,agent_id,runner_id,job_id,step_id,workspace_id,phase,
                        deadline_ms,payload,response_key,poll_id) values (?,?,?,?,?,?,'OFFERED',?,?,?,?)
                    """, UUID.randomUUID().toString(), id, slot.runner(), Integer.parseInt(context.getJobId()),
                    context.getStepId(), context.getWorkspaceId(), now + 30000,
                    encryption.encrypt(mapper.writeValueAsString(context)), slot.publicKey(), slot.poll());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot stage pull context", e);
        }
    }

    public void waitForWork(PullIdentity.Runner runner, String poll, String key) {
        if (!enabled()) throw PullIdentity.denied();
        EnvelopeCrypto.parseAndValidateRsaPublicKey(key);
        long now = System.currentTimeMillis();
        if (db.update("""
                update pull_runner set poll_id=?,response_key=?,poll_until=?,last_seen=?,runner_state='ACTIVE'
                where runner_id=? and runner_state in ('ACTIVE','OFFLINE') and poll_until<=?
                and not exists (select 1 from pull_assignment where runner_id=? and phase in ('OFFERED','ACCEPTED','ORPHANED'))
                """, poll, key, now+29000, now, runner.id(), now, runner.id()) != 1) throw conflict();
        scheduler.getObject().wakeAgent(runner.agent());
    }

    record Delivery(String poll, String runner, Offer offer) {}

    List<Delivery> offers() {
        return db.query("""
                select a.poll_id,a.runner_id,a.offer_id,a.deadline_ms
                from pull_assignment a join pull_runner r on r.runner_id=a.runner_id
                where a.phase='OFFERED' and a.deadline_ms>? and r.runner_state='ACTIVE'
                """, (rs,n) -> new Delivery(rs.getString(1), rs.getString(2),
                new Offer(rs.getString(3), rs.getLong(4))), System.currentTimeMillis());
    }

    record Assignment(String payload, String responseKey) {}

    @Transactional
    public EnvelopeCrypto.EncryptedEnvelope claim(PullIdentity.Runner runner, String offer) {
        long now = System.currentTimeMillis();
        if (!enabled() || !lockAgent(db, runner.agent())
                || db.update("update pull_runner set last_seen=? where runner_id=? and runner_state='ACTIVE'",
                now, runner.id()) != 1) throw PullIdentity.denied();
        var assignment = db.query("""
                select payload,response_key from pull_assignment where offer_id=? and runner_id=? and agent_id=?
                and phase='OFFERED' and deadline_ms>?
                """, (rs,n) -> new Assignment(rs.getString(1), rs.getString(2)), offer, runner.id(), runner.agent(), now)
                .stream().findFirst().orElseThrow(PullExecutorService::conflict);
        ExecutorContext context;
        try {
            context = mapper.readValue(encryption.decrypt(assignment.payload()), ExecutorContext.class);
        } catch (JsonProcessingException _) {
            throw conflict();
        }
        int jobId = Integer.parseInt(context.getJobId());
        Job job = jobs.findById(jobId).orElseThrow(PullExecutorService::conflict);
        Agent target = ExecutionSettings.agent(job.getWorkspace());
        if (target == null || target.getDispatchMode() != Agent.DispatchMode.PULL
                || !target.getId().toString().equals(runner.agent())
                || !target.getOrganization().getId().equals(job.getOrganization().getId())) throw conflict();
        if (db.update("""
                update pull_assignment set phase='ACCEPTED',payload=null,deadline_ms=?
                where offer_id=? and phase='OFFERED' and deadline_ms>?
                """, now + 90000, offer, System.currentTimeMillis()) != 1) throw conflict();
        if (job.getStatus() != JobStatus.rejected
                && jobs.markDispatched(jobId, UUID.fromString(context.getStepId()), java.util.Date.from(Instant.now())) != 1) throw conflict();
        var result = claims.getObject().hydrate(context, EnvelopeCrypto.parseAndValidateRsaPublicKey(assignment.responseKey()), offer);
        if (result.getBody() == null) throw conflict();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        log.info("Pull accepted job={} step={} runner={} attempt={}", jobId, context.getStepId(), runner.id(), offer);
                        try {
                            scheduler.getObject().onDispatched(jobId);
                        } catch (RuntimeException _) {
                            log.warn("Queue wake failed after pull claim for job {}, waiting for scheduler", jobId);
                        }
                    }
                });
        return result.getBody();
    }

    @Transactional
    public void report(PullIdentity.Runner runner, String id, boolean complete) {
        long now = System.currentTimeMillis();
        // A local completion marker does not prove that a terminal update reached the API.
        boolean confirmed = complete && count("""
                select count(*) from pull_assignment a join job j on j.id=a.job_id join step s on s.id=a.step_id
                where a.offer_id=? and a.runner_id=? and (j.status in ('completed','noChanges','rejected','cancelled','failed')
                or s.status in ('completed','noChanges','rejected','cancelled','failed'))
                """, id, runner.id()) == 1;
        String phase = "ACCEPTED";
        if (complete) phase = confirmed ? "FINISHED" : "ORPHANED";
        if (db.update("""
                update pull_assignment set deadline_ms=?,phase=? where offer_id=? and runner_id=?
                and phase='ACCEPTED' and deadline_ms>?
                """, now+90000, phase, id, runner.id(), now) != 1) {
            if (complete && count("select count(*) from pull_assignment where offer_id=? and runner_id=? and phase='FINISHED'",
                    id, runner.id()) == 1) return;
            throw conflict();
        }
        if (complete) log.info("Pull completion runner={} attempt={} phase={}", runner.id(), id, phase);
        db.update("update pull_runner set last_seen=? where runner_id=?", now, runner.id());
    }

    // A completed step may leave the job awaiting approval for a later step.
    @Transactional
    public void resolve(String agent, String offer) {
        if (db.update("""
                update pull_assignment set phase='RESOLVED',deadline_ms=?
                where agent_id=? and offer_id=? and phase='ORPHANED'
                and (not exists (select 1 from job j where j.id=pull_assignment.job_id and j.deleted=?)
                or job_id in (select id from job where status in ('completed','noChanges','rejected','cancelled','failed'))
                or step_id in (select id from step where status in ('completed','noChanges','rejected','cancelled','failed')))
                """, System.currentTimeMillis(), agent, offer, Boolean.FALSE) != 1) throw conflict();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            scheduler.getObject().wakeAgent(agent);
                        } catch (RuntimeException failure) {
                            log.warn("Queue wake failed after releasing pull hold for agent {}", agent, failure);
                        }
                    }
                });
    }

    @Scheduled(fixedDelay = 3600000)
    public void pruneHistory() {
        long cutoff = System.currentTimeMillis() - java.time.Duration.ofDays(30).toMillis();
        db.update("delete from pull_assignment where phase in ('FINISHED','EXPIRED','RESOLVED') and deadline_ms<?", cutoff);
        // Keep denied keys as tombstones until the Agent is removed. Never hide a hold from operators.
        db.update("""
                delete from pull_runner where runner_state='OFFLINE' and last_seen<?
                and not exists (select 1 from pull_assignment a where a.runner_id=pull_runner.runner_id)
                """, cutoff);
    }

    @Scheduled(fixedDelay = 5000)
    public void expire() {
        // Keep fencing active during rollback, including while new enrollment is disabled.
        long now = System.currentTimeMillis();
        db.update("update pull_runner set runner_state='OFFLINE' where runner_state='ACTIVE' and last_seen<?",
                now - 300000);
        db.update("update pull_assignment set phase='EXPIRED',payload=null where phase='OFFERED' and deadline_ms<=?", now);
        db.update("update pull_assignment set phase='ORPHANED' where phase='ACCEPTED' and deadline_ms<=?", now);
    }

    static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
