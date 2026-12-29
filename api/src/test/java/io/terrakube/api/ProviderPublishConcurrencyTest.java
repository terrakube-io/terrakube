package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.aop.framework.Advised;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Concurrent uploads of a version cannot mix releases or lose distinct platforms. */
class ProviderPublishConcurrencyTest extends ProviderPublishTestBase {

    private List<Integer> race(List<Callable<Integer>> uploads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(uploads.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (Callable<Integer> upload : uploads) {
                results.add(pool.submit(() -> {
                    start.await();
                    return upload.call();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }

    @RepeatedTest(3)
    void firstChecksumsFileWinsAndTheOtherIsToldTheVersionExists() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease first = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64");
        TestRelease second = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64", "darwin_arm64");
        String token = generatePAT(MANAGER);

        List<Integer> statuses = race(List.of(
                () -> upload(token, provider.getName(), "1.0.0", first.checksumsName(), first.file(first.checksumsName()))
                        .extract().statusCode(),
                () -> upload(token, provider.getName(), "1.0.0", second.checksumsName(), second.file(second.checksumsName()))
                        .extract().statusCode()));

        assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.CREATED.value(), HttpStatus.CONFLICT.value());
        assertThat(versionRepository.findAllByProviderId(provider.getId())).hasSize(1);
        String kept = versionRepository.findAllByProviderId(provider.getId()).getFirst().getShasums();
        assertThat(kept).isIn(new String(first.file(first.checksumsName())), new String(second.file(second.checksumsName())));
    }

    @RepeatedTest(3)
    void distinctPackagesPublishBothPlatformsWithOneCacheWarning() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64", "darwin_arm64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        String token = generatePAT(MANAGER);
        String linux = release.packageName("linux_amd64");
        String darwin = release.packageName("darwin_arm64");

        // Hold both uploads just before the row lock. A platform count taken outside it would see zero twice.
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), release.version).orElseThrow();
        CountDownLatch beforeLock = new CountDownLatch(2);
        MethodInterceptor rendezvous = invocation -> {
            if (invocation.getMethod().getName().equals("lockById") && version.getId().equals(invocation.getArguments()[0])) {
                beforeLock.countDown();
                assertThat(beforeLock.await(10, TimeUnit.SECONDS)).as("both uploads reached the version lock").isTrue();
            }
            return invocation.proceed();
        };
        Advised repository = (Advised) versionRepository;
        repository.addAdvice(0, rendezvous);
        List<Integer> warnings;
        try {
            warnings = race(List.of(
                    () -> upload(token, provider.getName(), release.version, linux, release.file(linux))
                            .statusCode(HttpStatus.CREATED.value()).extract().jsonPath().getList("data.warnings").size(),
                    () -> upload(token, provider.getName(), release.version, darwin, release.file(darwin))
                            .statusCode(HttpStatus.CREATED.value()).extract().jsonPath().getList("data.warnings").size()));
        } finally {
            repository.removeAdvice(rendezvous);
        }

        assertThat(beforeLock.getCount()).isZero();
        assertThat(warnings).containsExactlyInAnyOrder(0, 1);
        assertThat(implementationRepository.findAllByVersionId(version.getId()))
                .extracting(Implementation::getFilename).containsExactlyInAnyOrder(linux, darwin);
    }

    @RepeatedTest(3)
    void samePackageAtOnceGivesOnePlatform() throws Exception {
        registeredSigner();
        Provider provider = hostedProvider();
        TestRelease release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(HttpStatus.CREATED.value());
        upload(release, release.signatureName()).statusCode(HttpStatus.CREATED.value());
        String token = generatePAT(MANAGER);
        Callable<Integer> upload = () -> upload(token, provider.getName(), "1.0.0", release.packageName("linux_amd64"),
                release.file(release.packageName("linux_amd64"))).extract().statusCode();

        List<Integer> statuses = race(List.of(upload, upload, upload));

        // The platform is decided under the version lock: one upload records it, the others find it recorded.
        assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.CREATED.value(), HttpStatus.OK.value(),
                HttpStatus.OK.value());
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), "1.0.0").orElseThrow();
        assertThat(implementationRepository.findAllByVersionId(version.getId())).hasSize(1);
        assertThat(eventRepository.findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(organization().getId(),
                provider.getName())).extracting(ProviderPublishEvent::getAction)
                .containsExactly(ProviderPublishAction.version_verified, ProviderPublishAction.platform_published);
    }
}
