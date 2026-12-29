package io.terrakube.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshJob;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshService;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshTransactions;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProviderImportApiTest extends ProviderHostedTestBase {

    private static final String ATOMIC = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
    private static final String PROVIDERS = "/organization/" + ORGANIZATION_ID + "/provider";
    private final String name = uniqueName("public");
    private final UUID providerId = UUID.randomUUID();
    private final UUID versionId = UUID.randomUUID();
    private final UUID implementationId = UUID.randomUUID();

    @MockitoBean ProviderRefreshService refresh;
    @MockitoBean RegistryChangeFeed changes;
    @Autowired ProviderRefreshTransactions transactions;

    @AfterEach
    void cleanUp() {
        providerRepository.findByOrganizationIdAndName(UUID.fromString(ORGANIZATION_ID), name)
                .ifPresent(providerRepository::delete);
    }

    private String request() {
        return """
                {"atomic:operations":[
                  {"op":"add","href":"%1$s","data":{"type":"provider","id":"%2$s","attributes":{
                    "name":"%3$s","description":"Example","imported":true,"registryNamespace":"example"}}},
                  {"op":"add","href":"%1$s/%2$s/version","data":{"type":"version","id":"%4$s","attributes":{
                    "versionNumber":"1.2.3","protocols":"5.0"}}},
                  {"op":"add","href":"%1$s/%2$s/version/%4$s/implementation","data":{
                    "type":"implementation","id":"%5$s","attributes":{
                      "os":"linux","arch":"amd64","filename":"example.zip",
                      "downloadUrl":"https://example.com/content.zip","shasumsUrl":"https://example.com/sums",
                      "shasumsSignatureUrl":"https://example.com/sums.sig","shasum":"%6$s","keyId":"test",
                      "asciiArmor":"public key","source":"example","sourceUrl":"https://example.com",
                      "trustSignature":"%7$s"}}}
                ]}
                """.formatted(PROVIDERS, providerId, name, versionId, implementationId, "a".repeat(64), "b".repeat(70));
    }

    @Test
    void failedPlatformRollsBackTheProviderAndVersion() {
        String invalid = request().replace("\"type\":\"implementation\"", "\"type\":\"version\"");
        given().headers("Authorization", "Bearer " + generatePAT(MANAGER), "Content-Type", ATOMIC, "Accept", ATOMIC)
                .body(invalid).post("/api/v1/operations").then().log().ifValidationFails().statusCode(400);
        assertThat(providerRepository.findByOrganizationIdAndName(UUID.fromString(ORGANIZATION_ID), name)).isEmpty();
        verifyNoInteractions(refresh);
    }

    @Test
    void onlyProviderManagersCanImport() {
        given().headers("Authorization", "Bearer " + generatePAT(VIEWER), "Content-Type", ATOMIC, "Accept", ATOMIC)
                .body(request()).post("/api/v1/operations").then().log().ifValidationFails().statusCode(403);
        assertThat(providerRepository.findByOrganizationIdAndName(UUID.fromString(ORGANIZATION_ID), name)).isEmpty();
        verifyNoInteractions(refresh);
    }

    @Test
    void importedProviderAndPlatformAppearTogetherInTheList() throws Exception {
        String token = generatePAT(MANAGER);
        var response = given().headers("Authorization", "Bearer " + token, "Content-Type", ATOMIC, "Accept", ATOMIC)
                .body(request()).post("/api/v1/operations").then().log().ifValidationFails().statusCode(200)
                .extract().jsonPath();
        String providerId = response.getString("'atomic:results'[0].data.id");
        String versionId = response.getString("'atomic:results'[1].data.id");
        String implementationId = response.getString("'atomic:results'[2].data.id");
        assertThat(implementationRepository.findById(UUID.fromString(implementationId)).orElseThrow().getTrustSignature())
                .isEqualTo("b".repeat(70));
        verify(refresh).createTask(300, providerId, true);
        String version = "included.find { it.id == '" + versionId + "' }";
        given().header("Authorization", "Bearer " + token)
                .queryParam("include", "version")
                .queryParam("fields[provider]", "name,description,hosted,imported,registryNamespace,version")
                .queryParam("fields[version]", "versionNumber,status,verified,provider,implementation")
                .get("/api/v1" + PROVIDERS).then().log().ifValidationFails().statusCode(200)
                .body("data.find { it.id == '" + providerId + "' }.attributes.imported", equalTo(true))
                .body(version + ".attributes.versionNumber", equalTo("1.2.3"))
                .body(version + ".relationships.provider.data.id", equalTo(providerId))
                .body(version + ".relationships.implementation.data[0].id", equalTo(implementationId));
    }

    private Provider importedProvider() {
        Provider provider = new Provider();
        provider.setName(name);
        provider.setOrganization(organization());
        provider.setImported(true);
        provider.setRegistryNamespace("example");
        return providerRepository.saveAndFlush(provider);
    }

    private Implementation importedPlatform(Version version, String os, String arch) {
        var stored = platform(version, os, arch);
        stored.setAsciiArmor("existing-public-key");
        return implementationRepository.saveAndFlush(stored);
    }

    @Test
    void refreshFillsPartialAndEmptyVersionsButLeavesRemovedOnesAlone() {
        Provider provider = importedProvider();
        assertThat(providerRepository.importedProviderIds()).contains(provider.getId());
        var removed = version(provider, "1.0.0");
        removed.setStatus(VersionStatus.removed);
        versionRepository.saveAndFlush(removed);
        var partial = version(provider, "1.1.0");
        importedPlatform(partial, "linux", "amd64");
        var empty = version(provider, "1.2.0");

        var downloads = new CopyOnWriteArrayList<String>();
        var outage = new AtomicBoolean(true);
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String path = request.url().getPath();
            if (path.endsWith("/versions")) {
                return response("""
                        {"versions":[
                          {"version":"1.0.0","platforms":[{"os":"linux","arch":"amd64"}]},
                          {"version":"1.1.0","platforms":[{"os":"linux","arch":"amd64"},{"os":"darwin","arch":"arm64"}]},
                          {"version":"1.2.0","platforms":[{"os":"linux","arch":"amd64"}]},
                          {"version":"1.3.0","platforms":[{"os":"linux","arch":"amd64"},{"os":"darwin","arch":"arm64"}]}
                        ]}
                        """);
            }
            downloads.add(path.substring(path.indexOf(name) + name.length() + 1));
            if (outage.get() && !path.endsWith("1.3.0/download/linux/amd64")) {
                return Mono.just(ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build());
            }
            boolean linux = path.endsWith("/linux/amd64");
            return response("""
                    {"os":"%s","arch":"%s","filename":"example.zip","shasum":"%s",
                     "download_url":"https://example.com/content.zip","shasums_url":"https://example.com/sums",
                     "shasums_signature_url":"https://example.com/sums.sig",
                     "signing_keys":{"gpg_public_keys":[{"ascii_armor":"public-key"}]}}
                    """.formatted(linux ? "linux" : "darwin", linux ? "amd64" : "arm64", "a".repeat(64)));
        }).build();
        Runnable refreshProvider = refreshWith(provider, client);
        refreshProvider.run();
        verify(changes).provider(ORGANIZATION_NAME, name);
        assertThat(downloads).containsExactlyInAnyOrder("1.1.0/download/darwin/arm64", "1.2.0/download/linux/amd64",
                "1.3.0/download/linux/amd64", "1.3.0/download/darwin/arm64");
        var added = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.3.0").orElseThrow();
        assertThat(implementationRepository.countByVersionId(added.getId())).isOne();

        downloads.clear();
        outage.set(false);
        refreshProvider.run();
        assertThat(downloads).containsExactlyInAnyOrder("1.1.0/download/darwin/arm64", "1.2.0/download/linux/amd64",
                "1.3.0/download/darwin/arm64");
        assertThat(implementationRepository.countByVersionId(added.getId())).isEqualTo(2);
        assertThat(implementationRepository.countByVersionId(empty.getId())).isOne();
        assertThat(implementationRepository.countByVersionId(partial.getId())).isEqualTo(2);
        assertThat(implementationRepository.countByVersionId(removed.getId())).isZero();

        downloads.clear();
        refreshProvider.run();
        assertThat(downloads).isEmpty();
        // The second pass repaired three platforms. The last pass changed nothing.
        verify(changes, times(2)).provider(ORGANIZATION_NAME, name);
    }

    @Test
    void preservesCommittedVersionsWhenANewerReleaseHasNoUsablePackages() {
        var provider = importedProvider();
        var prior = version(provider, "1.0.0");
        var kept = importedPlatform(prior, "linux", "amd64");
        var downloads = new CopyOnWriteArrayList<String>();
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().endsWith("/versions")) {
                return response("""
                        {"versions":[
                          {"version":"1.0.0","platforms":[{"os":"linux","arch":"amd64"}]},
                          {"version":"1.1.0","platforms":[{"os":"linux","arch":"amd64"}]},
                          {"version":"1.2.0","platforms":[{"os":"linux","arch":"arm64"}]}
                        ]}
                        """);
            }
            downloads.add(request.url().getPath());
            if (request.url().getPath().endsWith("/linux/arm64")) {
                return Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY).build());
            }
            return response("""
                    {"os":"linux","arch":"amd64","filename":"good.zip","shasum":"%s",
                     "download_url":"https://example.com/good.zip","shasums_url":"https://example.com/sums",
                     "shasums_signature_url":"https://example.com/sums.sig",
                     "signing_keys":{"gpg_public_keys":[{"ascii_armor":"public-key"}]}}
                    """.formatted("a".repeat(64)));
        }).build();
        Runnable refreshProvider = refreshWith(provider, client);
        refreshProvider.run();
        assertThat(downloads).hasSize(2);
        downloads.clear();
        refreshProvider.run();
        assertThat(downloads).singleElement().asString().endsWith("/1.2.0/download/linux/arm64");
        assertThat(implementationRepository.findById(kept.getId())).isPresent();
        var added = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.1.0").orElseThrow();
        assertThat(implementationRepository.countByVersionId(added.getId())).isOne();
        assertThat(added.isVerified()).isFalse();
        assertThat(versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.2.0")).isEmpty();
    }

    @Test
    void refreshIgnoresHostedAndManualProviders() {
        var provider = importedProvider();
        provider.setRegistryNamespace("../another");
        providerRepository.saveAndFlush(provider);
        assertThat(transactions.load(provider.getId())).isEmpty();
        provider.setRegistryNamespace("example");
        provider.setImported(false);
        providerRepository.saveAndFlush(provider);
        assertThat(transactions.load(provider.getId())).isEmpty();

        // A legacy inconsistent row cannot bypass the hosted signature checks.
        provider.setImported(true);
        provider.setHosted(true);
        providerRepository.saveAndFlush(provider);
        assertThat(transactions.load(provider.getId())).isEmpty();
        assertThat(providerRepository.importedProviderIds()).doesNotContain(provider.getId());
    }

    @Test
    void changesMadeDuringTheDownloadWinOverStaleMetadata() {
        var provider = importedProvider();
        var existing = version(provider, "1.0.0");
        var calls = new CopyOnWriteArrayList<String>();
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().endsWith("/versions")) {
                return response("""
                        {"versions":[{"version":"1.0.0","platforms":[{"os":"linux","arch":"amd64"}]}]}
                        """);
            }
            calls.add(request.url().getPath());
            if (calls.size() == 1) {
                provider.setRegistryNamespace("replacement");
                providerRepository.saveAndFlush(provider);
            } else {
                importedPlatform(existing, "linux", "amd64");
            }
            return response("""
                    {"os":"linux","arch":"amd64","filename":"stale.zip","shasum":"%s",
                     "download_url":"https://example.com/stale.zip","shasums_url":"https://example.com/sums",
                     "shasums_signature_url":"https://example.com/sums.sig",
                     "signing_keys":{"gpg_public_keys":[{"ascii_armor":"public-key"}]}}
                    """.formatted("a".repeat(64)));
        }).build();
        Runnable refreshProvider = refreshWith(provider, client);
        refreshProvider.run();
        assertThat(implementationRepository.countByVersionId(existing.getId())).isZero();
        refreshProvider.run();
        assertThat(implementationRepository.countByVersionId(existing.getId())).isOne();
        assertThat(calls).hasSize(2);
        assertThat(calls.getLast()).contains("/replacement/");
        assertThat(implementationRepository.findAllByVersionId(existing.getId())).singleElement()
                .satisfies(platform -> assertThat(platform.getFilename()).isNotEqualTo("stale.zip"));
    }

    @Test
    void aVersionDeletedDuringDownloadIsNotRecreated() {
        var provider = importedProvider();
        var existing = version(provider, "1.0.0");
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().endsWith("/versions")) {
                return response("""
                        {"versions":[{"version":"1.0.0","platforms":[{"os":"linux","arch":"amd64"}]}]}
                        """);
            }
            versionRepository.deleteById(existing.getId());
            return response("""
                    {"os":"linux","arch":"amd64","filename":"example.zip","shasum":"%s",
                     "download_url":"https://example.com/example.zip","shasums_url":"https://example.com/sums",
                     "shasums_signature_url":"https://example.com/sums.sig",
                     "signing_keys":{"gpg_public_keys":[{"ascii_armor":"public-key"}]}}
                    """.formatted("a".repeat(64)));
        }).build();
        refreshWith(provider, client).run();
        assertThat(versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.0.0")).isEmpty();
    }

    @Test
    void locksOnlyTheVersionsBeingWrittenUntilTheRefreshCommits(
            @Autowired PlatformTransactionManager manager, @Autowired JdbcTemplate jdbc) {
        var provider = importedProvider();
        var target = version(provider, "1.0.0");
        var other = version(provider, "2.0.0");
        var writer = new TransactionTemplate(manager);
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        String lock = "select id from version where id = ? for update nowait";

        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(versionRepository.findImportTargets(provider.getId(), List.of("1.0.0")))
                    .extracting(Version::getId).containsExactly(target.getId());
            writer.executeWithoutResult(tx -> jdbc.queryForObject(lock, String.class, other.getId().toString()));
            assertThatThrownBy(() -> writer.executeWithoutResult(
                    tx -> jdbc.queryForObject(lock, String.class, target.getId().toString())))
                    // H2 reports a lock timeout. PostgreSQL reports lock_not_available.
                    .cause().isInstanceOfSatisfying(SQLException.class,
                            cause -> assertThat(cause.getSQLState()).isIn("HYT00", "55P03"));
        });
        writer.executeWithoutResult(tx -> jdbc.queryForObject(lock, String.class, target.getId().toString()));
    }

    @Test
    void importedPlatformsIgnoreBlankKeysButKeepIndentedKeys() {
        var provider = importedProvider();
        var version = version(provider, "1.0.0");
        // A non-breaking space is not blank according to String.isBlank().
        var keys = Map.of("empty", "", "formfeed", "\f", "vertical", "\u000b", "mixed", "\r \u001c\t\u2003\n",
                "ideographic", "\u3000", "indented", "\u2003\tpublic-key", "nonbreaking", "\u00a0");
        keys.forEach((arch, key) -> {
            var row = platform(version, "linux", arch);
            row.setAsciiArmor(key);
            implementationRepository.save(row);
        });

        assertThat(versionRepository.importedPlatforms(provider.getId()))
                .extracting(row -> row.arch()).containsExactlyInAnyOrder("indented", "nonbreaking");
    }

    @Test
    void repairsOnlyTheMissingKeyOfTheSamePackageAndDoesNotKeepDownloadingIt() {
        var provider = importedProvider();
        var version = version(provider, "1.0.0");
        var stored = platform(version, "linux", "amd64");
        stored.setAsciiArmor("\f \t\r\n\u000b\u2003 ");
        implementationRepository.saveAndFlush(stored);
        var calls = new CopyOnWriteArrayList<String>();
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().endsWith("/versions")) {
                return response("""
                        {"versions":[{"version":"1.0.0","platforms":[{"os":"linux","arch":"amd64"}]}]}
                        """);
            }
            calls.add(request.url().getPath());
            String data = """
                    {"os":"linux","arch":"amd64","filename":"%s","shasum":"%s",
                     "download_url":"https://example.com/p.zip","shasums_url":"https://example.com/SHA256SUMS",
                     "shasums_signature_url":"https://example.com/SHA256SUMS.sig",
                     "signing_keys":{"gpg_public_keys":[{"key_id":"ABCDEF0123456789","ascii_armor":"public-key"}]}}
                    """.formatted(stored.getFilename(), stored.getShasum());
            return response(switch (calls.size()) {
                case 1 -> data.replace("public-key", "");
                case 2 -> data.replace(stored.getShasum(), "2".repeat(64));
                case 3 -> data.replace(stored.getKeyId(), "1111111111111111");
                case 4 -> data.replace("/p.zip", "/other.zip");
                default -> data;
            });
        }).build();
        var refreshProvider = refreshWith(provider, client);
        for (int i = 1; i <= 4; i++) {
            refreshProvider.run();
            assertThat(calls).hasSize(i);
            assertThat(implementationRepository.findById(stored.getId()).orElseThrow().getAsciiArmor()).isBlank();
        }
        refreshProvider.run();
        refreshProvider.run();
        assertThat(calls).hasSize(5);
        assertThat(implementationRepository.findAllByVersionId(version.getId())).singleElement().satisfies(item -> {
            assertThat(item.getId()).isEqualTo(stored.getId());
            assertThat(item.getAsciiArmor()).isEqualTo("public-key");
            assertThat(item.getKeyId()).isEqualTo(stored.getKeyId());
            assertThat(item.getShasum()).isEqualTo(stored.getShasum());
            assertThat(item.getDownloadUrl()).isEqualTo(stored.getDownloadUrl());
        });
    }

    private Runnable refreshWith(Provider provider, WebClient client) {
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(ProviderRefreshJob.class)
                .usingJobData("providerId", provider.getId().toString()).build());
        var job = new ProviderRefreshJob();
        ReflectionTestUtils.setField(job, "webClient", client);
        ReflectionTestUtils.setField(job, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(job, "transactions", transactions);
        return () -> job.execute(context);
    }

    private static Mono<ClientResponse> response(String body) {
        return Mono.just(ClientResponse.create(HttpStatus.OK).body(body).build());
    }
}
