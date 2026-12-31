package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import io.terrakube.api.plugin.scheduler.job.tcl.executor.EnvelopeCrypto;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@lombok.extern.slf4j.Slf4j
@RestController
@ConditionalOnProperty(name="io.terrakube.executor.pull.enabled", havingValue="true")
@RequestMapping("/executor/v1")
@RequiredArgsConstructor
public class PullController {
    private final PullIdentity identities;
    private final PullExecutorService service;
    private final Map<String, Waiter> waiters = new ConcurrentHashMap<>();

    record Waiter(String runner, DeferredResult<ResponseEntity<PullExecutorService.Offer>> result) {}
    record Registration(String publicKey, String proof) {}

    @GetMapping("/csrf")
    public ResponseEntity<Map<String, String>> csrf(org.springframework.security.web.csrf.CsrfToken token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("token", token.getToken()));
    }

    @GetMapping("/demand")
    public ResponseEntity<Map<String, Long>> demand(@RequestHeader("X-Metrics") String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.demand(token));
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String,String>> register(@RequestHeader("X-Enrollment") String credential,
                                       @RequestBody Registration registration) {
        if (!service.enabled()) throw PullIdentity.denied();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                Map.of("id", identities.register(credential, registration.publicKey(), registration.proof())));
    }

    @PostMapping("/work/request")
    public DeferredResult<ResponseEntity<PullExecutorService.Offer>> request(
            @RequestHeader("X-Runner") UUID id, @RequestHeader("X-Proof") String proof) {
        var command = identities.authenticate(id, "request", proof);
        if (waiters.size() >= 1000) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
        String poll = UUID.randomUUID().toString();
        var result = new DeferredResult<ResponseEntity<PullExecutorService.Offer>>(30000L, ResponseEntity.noContent().build());
        result.onCompletion(() -> waiters.remove(poll));
        service.waitForWork(command.runner(), poll, command.argument());
        waiters.put(poll, new Waiter(id.toString(), result));
        return result;
    }

    @Scheduled(fixedDelay=500)
    public void deliver() {
        if (waiters.isEmpty()) return;
        try {
            service.offers().forEach(this::deliverOffer);
        } catch (org.springframework.dao.DataAccessException failure) {
            log.warn("Pull offer lookup failed, retrying on next tick", failure);
        }
    }

    private void deliverOffer(PullExecutorService.Delivery delivery) {
        Waiter waiter = waiters.get(delivery.poll());
        if (waiter == null || !waiter.runner().equals(delivery.runner())
                || !waiters.remove(delivery.poll(), waiter)) return;
        try {
            waiter.result().setResult(ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(delivery.offer()));
        } catch (RuntimeException failure) {
            log.warn("Could not deliver pull offer to runner {}", delivery.runner(), failure);
        }
    }

    @PostMapping("/work/claim")
    public ResponseEntity<EnvelopeCrypto.EncryptedEnvelope> claim(@RequestHeader("X-Runner") UUID id,
                                                   @RequestHeader("X-Proof") String proof) {
        var command = identities.authenticate(id, "claim", proof);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.claim(command.runner(), command.argument()));
    }

    @PostMapping("/work/{action:heartbeat|complete}")
    public void report(@RequestHeader("X-Runner") UUID id, @RequestHeader("X-Proof") String proof,
                       @PathVariable String action) {
        var command = identities.authenticate(id, action, proof);
        service.report(command.runner(), command.argument(), action.equals("complete"));
    }
}
