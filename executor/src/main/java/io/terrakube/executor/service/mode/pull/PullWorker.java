package io.terrakube.executor.service.mode.pull;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.executor.ExecutorJobImpl;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.security.KeyPair;
import java.util.Base64;
import java.util.UUID;

import static io.terrakube.executor.service.mode.pull.PullSupervisor.BUS;

@lombok.extern.slf4j.Slf4j
@Component
@ConditionalOnProperty(name="ExecutorPullRole", havingValue="worker")
@RequiredArgsConstructor
public class PullWorker {
    private final ExecutorCapacityGate gate;
    private final ExecutorJobImpl executor;
    private final ExecutorTokenManager tokens;
    private final ObjectMapper mapper;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        Thread.ofPlatform().name("pull-worker").start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) work();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                log.info("Pull worker interrupted");
                System.exit(1);
            } catch (Exception e) {
                log.error("Pull worker stopped: {}", e.getClass().getSimpleName());
                System.exit(1);
            }
        });
    }

    private void work() throws java.io.IOException, InterruptedException, java.security.NoSuchAlgorithmException {
        if (!gate.tryAcquire()) throw new IllegalStateException("Worker busy");
        KeyPair key = PullSupervisor.generate();
        PullSupervisor.publish(BUS.resolve("ready"), Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        var start = BUS.resolve("start");
        while (!Files.exists(start)) Thread.sleep(250);
        UUID id = UUID.fromString(Files.readString(start));
        Files.delete(BUS.resolve("ready"));
        Files.delete(start);
        var envelope = mapper.readValue(Files.readString(BUS.resolve("context")), ExecutorClaimClient.EncryptedEnvelope.class);
        Files.delete(BUS.resolve("context"));
        TerraformJob job = mapper.readValue(ExecutorClaimClient.decryptEnvelope(envelope,key.getPrivate()), TerraformJob.class);
        tokens.register(job);
        // Only the process executing this attempt can keep its lease alive after a worker restart.
        var pulse = BUS.resolve("live-" + id);
        Files.createFile(pulse);
        try (var ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
            ticker.scheduleAtFixedRate(() -> {
                try {
                    Files.setLastModifiedTime(pulse, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
                } catch (java.io.IOException lostChannel) {
                    throw new java.io.UncheckedIOException(lostChannel);
                }
            }, 5, 5, java.util.concurrent.TimeUnit.SECONDS);
            try {
                executor.runAccepted(job);
            } finally {
                ticker.shutdownNow();
            }
        }
        PullSupervisor.publish(BUS.resolve("done-" + id), "");
    }
}
