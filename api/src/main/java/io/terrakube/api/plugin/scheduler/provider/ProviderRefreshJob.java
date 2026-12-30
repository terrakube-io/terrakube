package io.terrakube.api.plugin.scheduler.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.DownloadedPlatform;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Inventory;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Platform;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions.Source;
import io.terrakube.api.rs.provider.implementation.Implementation;
import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.PersistJobDataAfterExecution;
import org.semver4j.Semver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** Refresh only the standard packages still missing from an imported provider. */
@Slf4j
@Component
@DisallowConcurrentExecution
@PersistJobDataAfterExecution
public class ProviderRefreshJob implements Job {
    private static final List<Platform> STANDARD_PLATFORMS = List.of(
            new Platform("linux", "amd64"), new Platform("linux", "arm64"),
            new Platform("darwin", "amd64"), new Platform("darwin", "arm64"),
            new Platform("windows", "amd64"));
    static final int BATCH_SIZE = 100;
    private static final int PARALLEL_DOWNLOADS = 4;
    private static final String NEXT = "nextPlatform";
    private static final Pattern PROTOCOL = Pattern.compile("[0-9]+\\.[0-9]+");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    @Autowired
    private ProviderRefreshTransactions transactions;
    @Autowired
    private ObjectMapper objectMapper;
    private final WebClient webClient;
    private final Duration downloadTimeout;

    public ProviderRefreshJob() {
        this(Duration.ofSeconds(10));
    }

    ProviderRefreshJob(Duration downloadTimeout) {
        this.downloadTimeout = downloadTimeout;
        webClient = WebClient.builder()
                .baseUrl("https://registry.terraform.io")
                .defaultHeaders(h -> {
                    h.setAccept(List.of(MediaType.APPLICATION_JSON));
                    h.add("User-Agent", "Terrakube/1.0 (https://terrakube.io)");
                })
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .clientConnector(ReactorNettyWebClientFactory.compressedConnector(Duration.ofSeconds(30)))
                .build();
    }

    @Override
    public void execute(JobExecutionContext context) {
        JobDataMap data = context.getJobDetail().getJobDataMap();
        String id = data.getString("providerId");
        try {
            transactions.load(UUID.fromString(id)).ifPresent(inventory -> refresh(inventory, data));
        } catch (RuntimeException ex) {
            log.error("Could not refresh provider {} ({}). It will be checked again on the next run.",
                    id, ex.getClass().getSimpleName());
        }
    }

    private void refresh(Inventory inventory, JobDataMap data) {
        Source source = inventory.source();
        var catalog = webClient.get()
                .uri("/v1/providers/{namespace}/{name}/versions", source.namespace(), source.name())
                .retrieve()
                .bodyToMono(String.class)
                .retryWhen(Retry.backoff(2, Duration.ofMillis(500))
                        .filter(t -> t instanceof WebClientRequestException
                                || t instanceof WebClientResponseException e && e.getStatusCode().is5xxServerError()))
                .map(this::readJson)
                .timeout(Duration.ofSeconds(30))
                .block();
        if (catalog == null || !catalog.path("versions").isArray()) {
            log.warn("No provider catalogue received for {}", source.id());
            return;
        }

        List<Request> missing = missingPackages(catalog.path("versions"), inventory);
        if (missing.isEmpty()) {
            if (data.containsKey(NEXT)) data.remove(NEXT);
            return;
        }

        // Resume an unfinished catalogue on the next regular firing. Failed platforms remain in
        // the next inventory, but cannot hold up all older versions when a registry is unavailable.
        int start = 0;
        String next = data.getString(NEXT);
        if (next != null) {
            for (int i = 0; i < missing.size(); i++) {
                if (next.equals(missing.get(i).key())) {
                    start = i;
                    break;
                }
            }
        }
        // Reserve up to one release's worth of slots for the head. A new stable version should
        // be available on this run even when a long history is still being backfilled.
        int head = Math.min(start, STANDARD_PLATFORMS.size());
        // Start with one resumed request. A 429 on the newest version must not keep the
        // cursor at the same package forever, even if it arrives before the first wave finishes.
        List<Request> batch = new ArrayList<>(BATCH_SIZE);
        batch.add(missing.get(start));
        batch.addAll(missing.subList(0, head));
        batch.addAll(missing.subList(start + 1, Math.min(missing.size(), start + BATCH_SIZE - head)));
        AtomicInteger attempted = new AtomicInteger();
        AtomicBoolean limited = new AtomicBoolean();
        var ready = Flux.fromIterable(batch)
                .flatMap(request -> {
                    if (limited.get()) return Mono.empty();
                    attempted.incrementAndGet();
                    return download(source, request).onErrorResume(
                            failure -> failure instanceof RuntimeException || failure instanceof TimeoutException, ex -> {
                                if (ex instanceof WebClientResponseException.TooManyRequests) limited.set(true);
                                log.debug("Will retry missing provider platform {} for {} ({})",
                                        request.key(), source.id(), ex.getClass().getSimpleName());
                                return Mono.empty();
                            });
                }, PARALLEL_DOWNLOADS)
                .take(Duration.ofSeconds(45))
                .collectList().block(Duration.ofSeconds(50));
        int added = ready == null || ready.isEmpty() ? 0 : transactions.store(inventory, ready);
        int resume = start + 1 + Math.max(0, attempted.get() - head - 1);
        if (ready == null || ready.size() < attempted.get()) {
            log.warn("Provider {} still has unavailable packages. They will be retried on a later refresh.", source.id());
        }
        if (resume < missing.size()) data.put(NEXT, missing.get(resume).key());
        else if (data.containsKey(NEXT)) data.remove(NEXT);
        log.info("Refreshed provider {}. {} missing platforms, {} attempted, {} added.",
                source.id(), missing.size(), attempted.get(), added);
    }

    private record Request(String version, String protocols, Platform platform, Semver rank) {
        String key() {
            return version + "/" + platform.os() + "/" + platform.arch();
        }
    }

    private List<Request> missingPackages(JsonNode versions, Inventory inventory) {
        List<Request> missing = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode row : versions) {
            String version = row.path("version").textValue();
            if (version == null || version.length() > 64 || inventory.removed().contains(version)
                    || !row.path("platforms").isArray()) continue;
            Set<Platform> installed = inventory.installed().getOrDefault(version, Set.of());
            if (installed.containsAll(STANDARD_PLATFORMS)) continue;
            Set<Platform> advertised = new HashSet<>();
            for (JsonNode p : row.path("platforms")) {
                advertised.add(new Platform(p.path("os").asText(), p.path("arch").asText()));
            }
            advertised.removeAll(installed);
            advertised.retainAll(STANDARD_PLATFORMS);
            if (advertised.isEmpty()) continue;

            Semver rank = Semver.parse(version);
            String protocols = protocols(row.path("protocols"));
            if (rank == null || protocols == null) continue;
            for (Platform platform : STANDARD_PLATFORMS) {
                if (!advertised.contains(platform)) continue;
                Request request = new Request(version, protocols, platform, rank);
                if (seen.add(request.key())) missing.add(request);
            }
        }
        // Only absent releases need sorting. Keep stable releases ahead of previews on a cold import.
        missing.sort(Comparator.comparing((Request r) -> !r.rank().getPreRelease().isEmpty())
                .thenComparing(Request::rank, Comparator.reverseOrder()));
        return missing;
    }

    private static String protocols(JsonNode values) {
        if (values.isMissingNode() || values.isNull()) return "5.0";
        if (!values.isArray()) return null;
        StringBuilder result = new StringBuilder();
        for (JsonNode value : values) {
            if (!value.isTextual() || !PROTOCOL.matcher(value.textValue()).matches()) return null;
            if (!result.isEmpty()) result.append(',');
            result.append(value.textValue());
            if (result.length() > 64) return null;
        }
        return result.isEmpty() ? "5.0" : result.toString();
    }

    private Mono<DownloadedPlatform> download(Source source, Request request) {
        return webClient.get()
                .uri("/v1/providers/{namespace}/{name}/{version}/download/{os}/{arch}",
                        source.namespace(), source.name(), request.version(), request.platform().os(), request.platform().arch())
                .retrieve()
                .bodyToMono(String.class)
                .switchIfEmpty(Mono.error(new IllegalArgumentException("Empty provider metadata")))
                .map(this::readJson)
                .map(json -> new DownloadedPlatform(request.version(), request.protocols(), metadata(json, request.platform())))
                .timeout(downloadTimeout);
    }

    private JsonNode readJson(String response) {
        try {
            return objectMapper.readTree(response);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException("Invalid provider metadata");
        }
    }

    private static Implementation metadata(JsonNode json, Platform platform) {
        if (!platform.os().equals(json.path("os").asText()) || !platform.arch().equals(json.path("arch").asText())
                || !SHA256.matcher(required(json, "shasum", 64)).matches()) {
            throw new IllegalArgumentException("Inconsistent provider metadata");
        }
        var impl = new Implementation();
        impl.setOs(platform.os());
        impl.setArch(platform.arch());
        String filename = required(json, "filename", 512);
        if (filename.contains("/") || filename.contains("\\") || filename.equals(".") || filename.equals("..")) {
            throw new IllegalArgumentException("Invalid provider filename");
        }
        impl.setFilename(filename);
        impl.setDownloadUrl(httpsUrl(json, "download_url"));
        impl.setShasumsUrl(httpsUrl(json, "shasums_url"));
        impl.setShasumsSignatureUrl(httpsUrl(json, "shasums_signature_url"));
        impl.setShasum(json.path("shasum").asText());
        JsonNode key = json.path("signing_keys").path("gpg_public_keys").path(0);
        impl.setKeyId(text(key, "key_id", "", 32));
        String armor = text(key, "ascii_armor", "", 256 * 1024);
        if (armor.isBlank()) throw new IllegalArgumentException("Missing provider public key");
        impl.setAsciiArmor(armor);
        impl.setTrustSignature(text(key, "trust_signature", "", 256 * 1024));
        impl.setSource(text(key, "source", "unknown", 64));
        impl.setSourceUrl(text(key, "source_url", "https://unknown", 512));
        return impl;
    }

    private static String httpsUrl(JsonNode json, String field) {
        String value = required(json, field, 1024);
        URI url = URI.create(value);
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    private static String required(JsonNode json, String field, int limit) {
        String value = text(json, field, "", limit);
        if (value.isBlank() || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    // Reject invalid fields before writing so one malformed package cannot abort a whole PostgreSQL batch.
    private static String text(JsonNode json, String field, String fallback, int limit) {
        JsonNode node = json.path(field);
        if (node.isMissingNode() || node.isNull()) return fallback;
        String value = node.textValue();
        if (value == null || value.length() > limit || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }
}
