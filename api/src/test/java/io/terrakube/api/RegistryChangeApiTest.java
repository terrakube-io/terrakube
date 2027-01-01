package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.registry.RegistryChangeFeed.Change;
import io.terrakube.api.plugin.registry.RegistryChangeFeed.Page;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshLease;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.module.ModuleVersionNormalizer.NormalizedVersion;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.team.Team;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectIdRef;
import org.eclipse.jgit.lib.Ref;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class RegistryChangeApiTest extends ProviderPublishTestBase {
    private static final String PATH = "/internal/v1/registry-changes";

    @MockitoBean RegistryChangeFeed changes;
    @Autowired ModuleRefreshTransactions refresh;
    @Autowired ModuleRepository modules;
    @Autowired ModuleVersionRepository moduleVersions;

    private Module module;
    private Organization target;
    private Team targetTeam;
    private UUID movedProvider;

    @AfterEach
    void cleanUpModule() {
        if (module != null) {
            moduleVersions.deleteAll(moduleVersions.findAllByModuleId(module.getId()));
            modules.findById(module.getId()).ifPresent(modules::delete);
        }
        if (movedProvider != null) providerRepository.deleteById(movedProvider);
        if (targetTeam != null) teamRepository.deleteById(targetTeam.getId());
        if (target != null) organizationRepository.deleteById(target.getId());
        module = null;
        movedProvider = null;
        targetTeam = null;
        target = null;
    }

    @Test
    void onlyTheRegistryServiceCanReadTheFeed() {
        String registry = InternalTokenClassifier.SUBJECT_REGISTRY;
        for (String token : List.of(generatePAT(MANAGER), generateExecutorToken(),
                generateSystemToken(Map.of("sub", "TerrakubeInternal (UNKNOWN)")),
                generateSystemToken(registry, Map.of("aud", "another")))) {
            given().header("Authorization", "Bearer " + token).get(PATH).then().statusCode(403);
        }
        // The shared decoder rejects inactive runner and purpose-bound credentials before the controller.
        for (String token : List.of(generateSystemToken(registry, Map.of("workspaceId", UUID.randomUUID().toString())),
                generateSystemToken(registry, Map.of("executorPurpose", "registry")),
                generateSystemToken(registry, Map.of("executorPurpose", "state")))) {
            given().header("Authorization", "Bearer " + token).get(PATH).then().statusCode(401);
        }
        verifyNoInteractions(changes);
        when(changes.read(null)).thenReturn(new Page(null, false, List.of()));
        String bearer = "Bearer " + generateRegistryToken();
        given().header("Authorization", bearer).get(PATH).then().statusCode(200)
                .header("Cache-Control", equalTo("no-store")).body("$", hasKey("cursor"))
                .body("cursor", nullValue()).body("reset", equalTo(false)).body("changes.size()", equalTo(0));

        UUID old = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        when(changes.read(old)).thenReturn(new Page(next, false, List.of(
                new Change("module", "infra", "network", "aws"), new Change("provider", "infra", "example", null))));
        given().header("Authorization", bearer).queryParam("after", old.toString()).get(PATH).then().statusCode(200)
                .header("Cache-Control", equalTo("no-store")).body("cursor", equalTo(next.toString()))
                .body("changes[0].provider", equalTo("aws")).body("changes[1].kind", equalTo("provider"))
                .body("changes[1]", hasKey("provider")).body("changes[1].provider", nullValue());
    }

    @Test
    void invalidCursorsAndRedisFailuresNeverLookLikeEmptyHistory() {
        String bearer = "Bearer " + generateRegistryToken();
        given().header("Authorization", bearer).queryParam("after", "1-2-3-4-5").get(PATH).then()
                .statusCode(400).header("Cache-Control", equalTo("no-store"));
        verifyNoInteractions(changes);
        when(changes.read(null)).thenThrow(new IllegalStateException("Unavailable"));
        given().header("Authorization", bearer).get(PATH).then()
                .statusCode(503).header("Cache-Control", equalTo("no-store")).body(equalTo(""));
    }

    @Test
    void onlyVisibleChangesToHostedReleasesAreAnnounced() {
        registeredSigner();
        var provider = hostedProvider();
        var release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64");
        upload(release, release.checksumsName()).statusCode(201);
        upload(release, release.signatureName()).statusCode(201);
        upload(release, release.manifestName()).statusCode(201);
        String file = release.packageName("linux_amd64");
        upload(generatePAT(MANAGER), provider.getName(), "1.0.0", file, new byte[]{1, 2, 3}).statusCode(422);
        verifyNoInteractions(changes);
        upload(release, file).statusCode(201);
        upload(release, file).statusCode(200);
        verify(changes).provider(ORGANIZATION_NAME, provider.getName());
    }

    @Test
    void providerVersionsPlatformsRenamesAndDeletesAreAnnounced() {
        var provider = provider(false);
        var version = version(provider, "1.0.0");
        var platform = platform(version, "linux", "amd64");
        String manager = generatePAT(MANAGER);
        jsonApi(manager, "PATCH", versionPath(version), attributes("version", version.getId(), "status", "removed"))
                .statusCode(204);
        jsonApi(manager, "DELETE", platformPath(platform), null).statusCode(204);
        jsonApi(manager, "DELETE", versionPath(version), null).statusCode(204);
        verify(changes, times(3)).provider(ORGANIZATION_NAME, provider.getName());
        clearInvocations(changes);
        String renamed = uniqueName("next");
        jsonApi(manager, "PATCH", providerPath(provider), attributes("provider", provider.getId(), "name", renamed))
                .statusCode(204);
        verify(changes).provider(ORGANIZATION_NAME, provider.getName());
        verify(changes).provider(ORGANIZATION_NAME, renamed);
        jsonApi(manager, "DELETE", providerPath(provider), null).statusCode(204);
        verify(changes, times(2)).provider(ORGANIZATION_NAME, renamed);
    }

    @Test
    void oneModuleHintPerChangedScanAndNoneForNoOpsOrFailures() {
        createModule();
        scan("a", "1.0.0", "2.0.0"); // new tags
        scan("a", "1.0.0", "2.0.0"); // unchanged
        scan("b", "1.0.0", "2.0.0"); // tags moved
        scan("b", "1.0.0"); // stale tag removed
        refresh.recordFailure(module.getId(), lease(), "unavailable");
        verify(changes, times(3)).module(ORGANIZATION_NAME, module.getName(), "aws");
    }

    @Test
    void moduleStatusChangesRenamesAndDeletesAreAnnounced() {
        createModule();
        String manager = generatePAT(MANAGER);
        ModuleVersion version = new ModuleVersion();
        version.setModule(module);
        version.setVersion("1.0.0");
        version.setCommit("a".repeat(40));
        UUID id = moduleVersions.save(version).getId();
        String modulePath = "/api/v1/organization/" + ORGANIZATION_ID + "/module/" + module.getId();
        String versionPath = modulePath + "/version/" + id;
        jsonApi(manager, "PATCH", versionPath, attributes("module_version", id, "status", "deprecated")).statusCode(204);
        jsonApi(manager, "DELETE", versionPath, null).statusCode(204);
        verify(changes, times(2)).module(ORGANIZATION_NAME, module.getName(), "aws");
        clearInvocations(changes);
        String renamed = uniqueName("next");
        jsonApi(manager, "PATCH", modulePath, attributes("module", module.getId(), "name", renamed)).statusCode(204);
        verify(changes).module(ORGANIZATION_NAME, module.getName(), "aws");
        verify(changes).module(ORGANIZATION_NAME, renamed, "aws");
        jsonApi(manager, "DELETE", modulePath, null).statusCode(204);
        verify(changes, times(2)).module(ORGANIZATION_NAME, renamed, "aws");
    }

    @Test
    void aCombinedModuleRenameEvictsBothCompleteAddresses() {
        createModule();
        String renamed = uniqueName("next");
        String path = "/api/v1/organization/" + ORGANIZATION_ID + "/module/" + module.getId();
        jsonApi(generatePAT(MANAGER), "PATCH", path, """
                {"data":{"type":"module","id":"%s","attributes":{"name":"%s","provider":"google"}}}
                """.formatted(module.getId(), renamed)).statusCode(204);
        verify(changes).module(ORGANIZATION_NAME, module.getName(), "aws");
        verify(changes).module(ORGANIZATION_NAME, renamed, "google");
        verifyNoMoreInteractions(changes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void movingAModuleAnnouncesOnlyTheOldAndNewAddresses(boolean rename) {
        createModule();
        String name = rename ? uniqueName("next") : module.getName();
        String provider = rename ? "google" : module.getProvider();
        String attributes = rename ? "\"name\":\"" + name + "\",\"provider\":\"google\"" : "";
        String path = "/api/v1/organization/" + ORGANIZATION_ID + "/module/" + module.getId();
        move(path, "module", module.getId(), attributes);
        assertThat(modules.findById(module.getId()).orElseThrow().getOrganization().getId()).isEqualTo(target.getId());

        verify(changes).module(ORGANIZATION_NAME, module.getName(), "aws");
        verify(changes).module(target.getName(), name, provider);
        verifyNoMoreInteractions(changes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void movingAProviderAnnouncesOnlyTheOldAndNewAddresses(boolean rename) {
        var provider = provider(false);
        movedProvider = provider.getId();
        String name = rename ? uniqueName("next") : provider.getName();
        move(providerPath(provider), "provider", movedProvider, rename ? "\"name\":\"" + name + "\"" : "");
        assertThat(providerRepository.findById(movedProvider).orElseThrow().getOrganization().getId()).isEqualTo(target.getId());

        verify(changes).provider(ORGANIZATION_NAME, provider.getName());
        verify(changes).provider(target.getName(), name);
        verifyNoMoreInteractions(changes);
    }

    private void move(String path, String type, UUID id, String attributes) {
        target = new Organization();
        target.setName(uniqueName("destination"));
        target = organizationRepository.saveAndFlush(target);
        targetTeam = new Team();
        targetTeam.setOrganization(target);
        targetTeam.setName("TERRAKUBE_ADMIN");
        targetTeam.setRole("admin");
        targetTeam.setManageState(true);
        targetTeam.setManageCollection(true);
        targetTeam.setManageJob(true);
        targetTeam.setManageWorkspace(true);
        targetTeam.setManageModule(true);
        targetTeam.setManageProvider(true);
        targetTeam.setManageVcs(true);
        targetTeam.setManageTemplate(true);
        targetTeam.setManagePolicies(true);
        targetTeam.setPlanJob(true);
        targetTeam.setApproveJob(true);
        targetTeam.setDestroyJob(true);
        targetTeam = teamRepository.saveAndFlush(targetTeam);
        jsonApi(generatePAT("TERRAKUBE_ADMIN", MANAGER), "PATCH", path, """
                {"data":{"type":"%s","id":"%s","attributes":{%s},
                  "relationships":{"organization":{"data":{"type":"organization","id":"%s"}}}}}
                """.formatted(type, id, attributes, target.getId())).statusCode(204);
    }

    private void createModule() {
        module = new Module();
        module.setOrganization(organization());
        module.setName(uniqueName("network"));
        module.setProvider("aws");
        module.setSource("https://git.example.test/infra/module.git");
        module = modules.save(module);
    }

    private ModuleRefreshLease lease() {
        // Advance to the next poll without forcing a manual sync.
        Date due = modules.findById(module.getId()).orElseThrow().getNextRefresh();
        Date now = ModuleRefreshTransactions.toSeconds(System.currentTimeMillis());
        Date poll = due != null && due.after(now) ? due : now;
        var lease = new ModuleRefreshLease(new Date(poll.getTime() + 120_000));
        assertThat(refresh.claim(module.getId(), lease, poll)).isTrue();
        return lease;
    }

    private void scan(String digit, String... versions) {
        Map<String, NormalizedVersion> names = new HashMap<>();
        Map<String, Ref> tags = new HashMap<>();
        for (String version : versions) {
            String tag = "v" + version;
            names.put(version, new NormalizedVersion(version, tag));
            tags.put(tag, new ObjectIdRef.PeeledNonTag(Ref.Storage.NETWORK, "refs/tags/" + tag,
                    ObjectId.fromString(digit.repeat(40))));
        }
        refresh.recordSuccess(module.getId(), lease(), names, tags);
    }

    private String attributes(String type, UUID id, String key, String value) {
        return """
                {"data":{"type":"%s","id":"%s","attributes":{"%s":"%s"}}}
                """.formatted(type, id, key, value);
    }
}
