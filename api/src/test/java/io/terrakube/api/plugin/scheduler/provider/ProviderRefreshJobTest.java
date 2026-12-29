package io.terrakube.api.plugin.scheduler.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.DownloadedPlatform;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Inventory;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Platform;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Source;
import io.terrakube.api.repository.ProviderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SimpleTrigger;
import org.quartz.TriggerKey;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderRefreshJobTest {
    private static final String SIGNATURE = "-----BEGIN PGP SIGNATURE-----" + "a".repeat(80) + "-----END PGP SIGNATURE-----";
    private final ProviderRefreshTransactions transactions = mock(ProviderRefreshTransactions.class);
    private final Source source = new Source(UUID.randomUUID(), UUID.randomUUID(), "coder", "coderd");
    private final JobExecutionContext context = mock(JobExecutionContext.class);
    private final ProviderRefreshJob job = new ProviderRefreshJob(Duration.ofMillis(500));
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<DownloadedPlatform> writes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() {
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(ProviderRefreshJob.class)
                .usingJobData("providerId", source.id().toString()).build());
        when(transactions.load(source.id())).thenReturn(Optional.of(new Inventory(source, Set.of(), Map.of())));
        when(transactions.store(any(Inventory.class), anyList())).thenAnswer(call -> {
            List<DownloadedPlatform> batch = call.getArgument(1);
            writes.addAll(batch);
            return batch.size();
        });
        configure(job);
    }

    private void configure(ProviderRefreshJob target) {
        ReflectionTestUtils.setField(target, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(target, "transactions", transactions);
    }

    private void registry(String versions, Function<String, String> download) {
        WebClient client = WebClient.builder()
                .baseUrl("https://registry.example.test")
                .exchangeFunction(request -> {
                    String path = request.url().getPath();
                    if (path.endsWith("/versions")) {
                        return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"versions\":[" + versions + "]}").build());
                    }
                    requests.add(path);
                    return Mono.just(ClientResponse.create(HttpStatus.OK).body(download.apply(path)).build());
                }).build();
        ReflectionTestUtils.setField(job, "webClient", client);
    }

    private String release(int patch) {
        return """
                {"version":"0.0.%d","protocols":["5.0","6.0"],"platforms":[
                  {"os":"linux","arch":"amd64"},{"os":"linux","arch":"amd64"},{"os":"other","arch":"arm64"}]}
                """.formatted(patch);
    }

    private String metadata(String arch) {
        return """
                {"os":"linux","arch":"%s","filename":"coderd.zip","shasum":"%s",
                 "download_url":"https://example.com/coderd.zip","shasums_url":"https://example.com/sums",
                 "shasums_signature_url":"https://example.com/sums.sig",
                 "signing_keys":{"gpg_public_keys":[{"ascii_armor":"public-key","trust_signature":"%s"}]}}
                """.formatted(arch, "a".repeat(64), SIGNATURE);
    }

    @Test
    void preservesFullTrustSignatureAndFetchesEachMissingPlatformOnce() {
        registry(release(22) + "," + release(22), path -> metadata("amd64"));
        job.execute(context);
        assertThat(writes).singleElement().satisfies(item -> {
            assertThat(item.protocols()).isEqualTo("5.0,6.0");
            assertThat(item.metadata().getTrustSignature()).isEqualTo(SIGNATURE);
        });

        when(transactions.load(source.id())).thenReturn(Optional.of(new Inventory(source, Set.of(),
                Map.of("0.0.22", Set.of(new Platform("linux", "amd64"))))));
        job.execute(context);
        assertThat(requests).containsExactly("/v1/providers/coder/coderd/0.0.22/download/linux/amd64");
        verify(transactions).store(any(Inventory.class), anyList());
    }

    @Test
    void missingOrMismatchedMetadataCannotCreateAnEmptyVersion() {
        for (String invalid : List.of("", "{}", "broken", metadata("arm64"), metadata("amd64").replace("a".repeat(64), ""),
                metadata("amd64").replace("\"ascii_armor\":\"public-key\",", ""),
                metadata("amd64").replace("public-key", "  "),
                metadata("amd64").replace("\"trust_signature\"", "\"key_id\":\"" + "x".repeat(33) + "\",\"trust_signature\""))) {
            registry(release(22), path -> invalid);
            job.execute(context);
        }
        assertThat(requests).hasSize(8);
        verify(transactions, never()).store(any(), anyList());
        registry(release(22), path -> metadata("amd64"));
        job.execute(context);
        assertThat(writes).hasSize(1);
    }

    @Test
    void skipsInvalidReleaseRowsAndRejectsBadPackageMetadataWithoutDroppingGoodOnes() {
        String catalog = IntStream.range(0, 6).mapToObj(this::release).collect(Collectors.joining(","))
                + "," + release(6).replace("0.0.6", "../bad")
                + "," + release(7).replace("5.0", "invalid");
        registry(catalog, path -> {
            String data = metadata("amd64");
            if (path.contains("/0.0.0/")) return data.replace("coderd.zip", "../different.zip");
            if (path.contains("/0.0.1/")) return data.replace("https:", "http:");
            if (path.contains("/0.0.2/")) return data.replace("https://", "https://user@");
            if (path.contains("/0.0.3/")) return data.replace(SIGNATURE, "invalid\\u0000key");
            if (path.contains("/0.0.4/")) return data.replace("\"coderd.zip\"", "false");
            return data;
        });
        job.execute(context);
        assertThat(requests).hasSize(6);
        assertThat(writes).singleElement().extracting(DownloadedPlatform::version).isEqualTo("0.0.5");
    }

    @Test
    void boundedRefreshEventuallyTriesAllVersionsEvenWithPersistentFailures() {
        int size = ProviderRefreshJob.BATCH_SIZE + 2;
        String catalog = IntStream.range(0, size).mapToObj(this::release).collect(Collectors.joining(","));
        registry(catalog, path -> "{}");
        job.execute(context);
        assertThat(requests).hasSize(ProviderRefreshJob.BATCH_SIZE);
        assertThat(requests.getFirst()).contains("/0.0." + (size - 1) + "/");
        // A new version appears while the previous batch is still failing.
        registry(catalog + "," + release(size), path -> "{}");
        job.execute(context);
        assertThat(requests.get(ProviderRefreshJob.BATCH_SIZE + 1)).contains("/0.0." + size + "/");
        assertThat(requests.stream().distinct()).hasSize(size + 1);
        assertThat(requests.subList(ProviderRefreshJob.BATCH_SIZE, requests.size())).doesNotHaveDuplicates();
        verify(transactions, never()).store(any(), anyList());
    }

    @Test
    void keepsAtMostFourRequestsInFlightAndDrainsCompletedWorkAfterRateLimiting() throws Exception {
        var releases = IntStream.range(0, 12).mapToObj(this::release).collect(Collectors.joining(","));
        var started = new CountDownLatch(4);
        var responses = new CopyOnWriteArrayList<CompletableFuture<ClientResponse>>();
        var client = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().endsWith("/versions")) {
                return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"versions\":[" + releases + "]}").build());
            }
            var response = new CompletableFuture<ClientResponse>();
            responses.add(response);
            started.countDown();
            return Mono.fromFuture(response);
        }).build();
        // Hold the first four requests for the assertions without racing the short timeout fixture.
        var concurrentJob = new ProviderRefreshJob();
        configure(concurrentJob);
        ReflectionTestUtils.setField(concurrentJob, "webClient", client);
        var run = CompletableFuture.runAsync(() -> concurrentJob.execute(context));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            responses.getFirst().complete(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS).build());
            assertThat(responses).hasSize(4);
            for (var remaining : responses.subList(1, 4)) {
                remaining.complete(ClientResponse.create(HttpStatus.OK).body(metadata("amd64")).build());
            }
            run.get(5, TimeUnit.SECONDS);
            assertThat(responses).hasSize(4);
            assertThat(writes).hasSize(3);
        } finally {
            responses.forEach(response -> response.cancel(false));
        }
    }

    @Test
    void aRateLimitedLatestReleaseDoesNotStarveTheResumeCursor() {
        var releases = IntStream.range(0, 12).mapToObj(this::release).collect(Collectors.joining(","));
        var data = context.getJobDetail().getJobDataMap();
        data.put("nextPlatform", "0.0.4/linux/amd64");
        var client = WebClient.builder().exchangeFunction(request -> {
            String path = request.url().getPath();
            if (path.endsWith("/versions")) {
                return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"versions\":[" + releases + "]}").build());
            }
            requests.add(path);
            if (path.contains("/0.0.11/")) return Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS).build());
            return Mono.just(ClientResponse.create(HttpStatus.OK).body(metadata("amd64")).build());
        }).build();
        ReflectionTestUtils.setField(job, "webClient", client);
        job.execute(context);
        job.execute(context);
        assertThat(writes).extracting(DownloadedPlatform::version).containsExactly("0.0.4", "0.0.3");
        assertThat(requests).hasSize(4);
        assertThat(data.getString("nextPlatform")).isEqualTo("0.0.2/linux/amd64");
    }

    @Test
    void consecutiveImmediateRateLimitsResumeAtDifferentPackages() {
        var releases = IntStream.range(0, 12).mapToObj(this::release).collect(Collectors.joining(","));
        var client = WebClient.builder().exchangeFunction(request -> {
            String path = request.url().getPath();
            if (path.endsWith("/versions")) {
                return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"versions\":[" + releases + "]}").build());
            }
            requests.add(path);
            return Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS).build());
        }).build();
        ReflectionTestUtils.setField(job, "webClient", client);
        for (int i = 0; i < 3; i++) job.execute(context);
        assertThat(requests).hasSize(3).doesNotHaveDuplicates();
        assertThat(writes).isEmpty();
    }

    @Test
    void aCheckedTimeoutDoesNotDiscardOtherPackages() {
        var client = WebClient.builder().exchangeFunction(request -> {
            String path = request.url().getPath();
            if (path.endsWith("/versions")) {
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .body("{\"versions\":[" + release(1) + "," + release(2) + "]}").build());
            }
            requests.add(path);
            if (path.contains("/0.0.1/") && requests.size() == 2) return Mono.never();
            return Mono.just(ClientResponse.create(HttpStatus.OK).body(metadata("amd64")).build());
        }).build();
        ReflectionTestUtils.setField(job, "webClient", client);
        job.execute(context);
        assertThat(writes).singleElement().extracting(DownloadedPlatform::version).isEqualTo("0.0.2");

        when(transactions.load(source.id())).thenReturn(Optional.of(new Inventory(source, Set.of(),
                Map.of("0.0.2", Set.of(new Platform("linux", "amd64"))))));
        job.execute(context);
        assertThat(requests).hasSize(3);
        assertThat(requests.getLast()).contains("/0.0.1/");
        assertThat(writes).extracting(DownloadedPlatform::version).containsExactly("0.0.2", "0.0.1");
    }

    @Test
    void aRateLimitStopsTheBatchWithoutLosingEarlierPackages() {
        var releases = IntStream.range(0, 12).mapToObj(this::release).collect(Collectors.joining(","));
        var client = WebClient.builder().exchangeFunction(request -> {
            String path = request.url().getPath();
            if (path.endsWith("/versions")) {
                return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"versions\":[" + releases + "]}").build());
            }
            requests.add(path);
            if (requests.size() == 1) return Mono.just(ClientResponse.create(HttpStatus.OK).body(metadata("amd64")).build());
            return Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS).build());
        }).build();
        ReflectionTestUtils.setField(job, "webClient", client);
        job.execute(context);
        assertThat(requests).hasSize(2);
        assertThat(writes).singleElement().extracting(DownloadedPlatform::version).isEqualTo("0.0.11");
    }

    @Test
    void startupKeepsExistingTriggersAndRestoresOnlyMissingImports() throws Exception {
        ProviderRepository providers = mock(ProviderRepository.class);
        Scheduler scheduler = mock(Scheduler.class);
        ProviderRefreshService service = new ProviderRefreshService(providers, scheduler);
        UUID existing = UUID.randomUUID();
        UUID missing = UUID.randomUUID();
        UUID durable = UUID.randomUUID();
        when(providers.importedProviderIds()).thenReturn(List.of(existing, missing, durable));
        when(scheduler.checkExists(TriggerKey.triggerKey(service.getJobPrefix() + existing))).thenReturn(true);
        when(scheduler.checkExists(JobKey.jobKey(service.getJobPrefix() + durable))).thenReturn(true);

        service.initProviderRefreshJobs();
        verify(scheduler).scheduleJob(
                argThat((JobDetail job) -> job.getJobDataMap().getString("providerId").equals(missing.toString())),
                argThat(t -> t instanceof SimpleTrigger simple && simple.getRepeatInterval() == 300_000));
        verify(scheduler).scheduleJob(argThat(t -> t.getJobKey().getName().equals(service.getJobPrefix() + durable)));
        verify(scheduler, never()).deleteJob(any());
        verify(scheduler, never()).checkExists(JobKey.jobKey(service.getJobPrefix() + existing));
    }
}
