package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.repository.AgentRepository;
import io.terrakube.api.rs.agent.Agent;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

@lombok.extern.slf4j.Slf4j
@RestController
@RequestMapping("/agents/v1")
@RequiredArgsConstructor
public class PullAdminController {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AuthenticatedUser users;
    private final JdbcTemplate db;
    private final AgentRepository agents;
    private final PullExecutorService pull;

    @GetMapping("/capabilities")
    public Map<String,Boolean> capabilities() {
        return Map.of("pull", pull.enabled());
    }

    private void authorize(JwtAuthenticationToken user, UUID agent) {
        if (user == null || !pull.enabled() || !users.isSuperUser(new User(user))
                || agents.findById(agent).orElseThrow(PullIdentity::denied).getDispatchMode() != Agent.DispatchMode.PULL) {
            throw PullIdentity.denied();
        }
    }

    @PostMapping("/{id}/{kind:enrollment|metrics}/{action:rotate|revoke}")
    @Transactional
    public ResponseEntity<Map<String,String>> credential(@PathVariable UUID id, @PathVariable String kind, @PathVariable String action, JwtAuthenticationToken user) {
        authorize(user,id);
        // Enrollment and metrics may both initialize a new pool. Serialize on the existing parent row.
        if (db.update("update agent set max_concurrency=max_concurrency where id=? and dispatch_mode='PULL'",
                id.toString()) != 1) throw PullIdentity.denied();
        String token = "";
        String hash = null;
        if (action.equals("rotate")) {
            byte[] raw = new byte[32];
            RANDOM.nextBytes(raw);
            token = "tkr_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            hash = PullIdentity.digest(token);
        }
        boolean metrics = "metrics".equals(kind);
        String update = metrics ? "update pull_authority set metrics=? where agent_id=?"
                : "update pull_authority set enrollment=? where agent_id=?";
        if (db.update(update, hash, id.toString()) == 0) {
            db.update(metrics ? "insert into pull_authority (agent_id,metrics) values (?,?)"
                    : "insert into pull_authority (agent_id,enrollment) values (?,?)", id.toString(), hash);
        }
        log.info("Pull {} {} agent={} actor={}", kind, action, id, user.getName());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("token", token));
    }

    record Runner(String id, String state, long lastSeen, Integer job, String phase, String assignment) {}

    @GetMapping("/{id}/runners")
    public java.util.List<Runner> runners(@PathVariable UUID id, JwtAuthenticationToken user) {
        authorize(user,id);
        return db.query("""
                select r.runner_id,r.runner_state,r.last_seen,a.job_id,a.phase,a.offer_id from pull_runner r
                left join pull_assignment a on r.runner_id=a.runner_id and a.phase in ('OFFERED','ACCEPTED','ORPHANED')
                where r.agent_id=? and (r.runner_state='ACTIVE' or a.offer_id is not null or r.last_seen>=?)
                order by r.last_seen desc
                """, (rs,n) -> new Runner(rs.getString(1),rs.getString(2),rs.getLong(3),
                rs.getObject(4,Integer.class),rs.getString(5),rs.getString(6)),id.toString(), System.currentTimeMillis() - java.time.Duration.ofDays(1).toMillis());
    }

    @Transactional
    @PostMapping("/{id}/runners/{runner}/{action:drain|revoke}")
    public void manage(@PathVariable UUID id, @PathVariable UUID runner, @PathVariable String action,
                       JwtAuthenticationToken user) {
        authorize(user,id);
        boolean revoke = "revoke".equals(action);
        if (db.update("update pull_runner set runner_state=?,poll_until=0 where agent_id=? and runner_id=? and runner_state<>'REVOKED'",
                revoke ? "REVOKED" : "DRAINING", id.toString(), runner.toString()) != 1) throw PullExecutorService.conflict();
        db.update("update pull_assignment set phase='EXPIRED',payload=null where runner_id=? and phase='OFFERED'",runner.toString());
        if (revoke) db.update("update pull_assignment set phase='ORPHANED' where runner_id=? and phase='ACCEPTED'",runner.toString());
    }

    @Transactional
    @PostMapping("/{id}/assignments/{offer}/resolve")
    public void resolve(@PathVariable UUID id, @PathVariable UUID offer, JwtAuthenticationToken user) {
        authorize(user, id);
        pull.resolve(id.toString(), offer.toString());
        log.warn("Pull hold released agent={} attempt={} actor={}", id, offer, user.getName());
    }
}
