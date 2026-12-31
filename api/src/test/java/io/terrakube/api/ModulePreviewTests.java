package io.terrakube.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Published;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Source;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshLease;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.module.ModuleVersionNormalizer.NormalizedVersion;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.repository.SshRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.ssh.SshType;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectIdRef;
import org.eclipse.jgit.lib.Ref;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ModulePreviewTests extends ServerApplicationTests {
    private static final String BRANCH = "feature/vpc";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String VERSION = "2.0.0-preview.vpc.g0123456789ab";
    private static final String DIGEST = "af".repeat(32);
    private static final String GROUP = "PREVIEW_MANAGERS";
    private static final String JSON_API = "application/vnd.api+json";

    @Autowired ModulePreviewTransactions previews;
    @MockitoBean RegistryChangeFeed changes;
    @Autowired ModuleRefreshTransactions refresh;
    @Autowired ModuleRepository modules;
    @Autowired ModuleVersionRepository versions;
    @Autowired SshRepository keys;
    @Autowired JdbcTemplate jdbc;
    @Autowired WebApplicationContext context;
    @Value("${io.terrakube.token.issuer-uri}") String issuer;

    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    private Organization publisher;
    private Organization other;
    private Module module;
    private Team managers;
    private JwtAuthenticationToken manager;
    private String path;

    @BeforeEach
    void prepare() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        publisher = organization();
        other = organization();
        managers = team();
        manager = caller(issuer, GROUP);
        module = module("network");
        path = "/api/v1/organization/" + publisher.getId() + "/module/" + module.getId() + "/version";
    }

    @AfterEach
    void cleanUp() {
        String owner = publisher.getId().toString();
        String foreign = other.getId().toString();
        jdbc.update("delete from module_version where module_id in (select id from module where organization_id = ?)", owner);
        jdbc.update("delete from module where organization_id = ?", owner);
        jdbc.update("delete from team where organization_id = ?", owner);
        jdbc.update("delete from ssh where organization_id in (?, ?)", owner, foreign);
        jdbc.update("delete from vcs where organization_id in (?, ?)", owner, foreign);
        jdbc.update("delete from organization where id in (?, ?)", owner, foreign);
    }

    private Organization organization() {
        Organization org = new Organization();
        org.setName("preview-" + UUID.randomUUID().toString().substring(0, 8));
        return organizationRepository.save(org);
    }

    private Team team() {
        Team team = new Team();
        team.setOrganization(publisher);
        team.setName(GROUP);
        team.setRole("custom");
        team.setManageModule(true);
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(false);
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        return teamRepository.save(team);
    }

    private Module module(String name) {
        Module result = new Module();
        result.setName(name);
        result.setProvider("aws");
        result.setSource("https://github.com/example/" + name + ".git");
        result.setFolder("modules/network");
        result.setTagPrefix("modules/network/");
        result.setOrganization(publisher);
        return modules.save(result);
    }

    private JwtAuthenticationToken caller(String issuer, String group) {
        Jwt token = Jwt.withTokenValue("fixture").header("alg", "test")
                .issuer(issuer).subject("publisher").claim("name", "Publisher")
                .claim("email", "publisher@example.test").claim("groups", List.of(group))
                .expiresAt(Instant.now().plusSeconds(120)).build();
        return new JwtAuthenticationToken(token, List.of());
    }

    private Source open() {
        return previews.open(manager, publisher.getId(), module.getId());
    }

    private Published publish(Source source) {
        return previews.publish(manager, source, BRANCH, VERSION, COMMIT, DIGEST);
    }

    private static void rejected(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(status));
    }

    @Test
    void commandChecksTheOwnerAndReviewedCommitBeforeFetchingGit() throws Exception {
        String url = "/module/v1/organization/" + publisher.getId() + "/module/" + module.getId() + "/preview";
        String body = mapper.writeValueAsString(Map.of("branch", BRANCH, "commit", COMMIT,
                "baseVersion", "2.0.0", "label", "vpc"));
        request(post(url).with(jwt().jwt(manager.getToken())).contentType("application/json")
                .content(body.replace(COMMIT, COMMIT.substring(0, 12)))).andExpect(status().isBadRequest());
        request(post(url.replace(publisher.getId().toString(), other.getId().toString()))
                .with(jwt().jwt(manager.getToken())).contentType("application/json").content(body))
                .andExpect(status().isNotFound());
        for (var denied : List.of(caller(issuer, "READERS"), caller("Terrakube", GROUP), caller("TerrakubeInternal", GROUP))) {
            request(post(url).with(jwt().jwt(denied.getToken())).contentType("application/json").content(body))
                    .andExpect(status().isNotFound());
        }
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
    }

    @Test
    void publishIsPinnedAndIdempotentWithoutChangingTheStableDefault() {
        sync("1.0.0");
        clearInvocations(changes);
        Source source = open();
        assertThat(source.folder()).isEqualTo("modules/network");
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        Published first = publish(source);
        assertThat(first.created()).isTrue();
        Published next = publish(source);
        assertThat(next.id()).isEqualTo(first.id());
        assertThat(next.created()).isFalse();
        verify(changes).module(publisher.getName(), module.getName(), module.getProvider());
        verifyNoMoreInteractions(changes);
        var rows = versions.findAllByModuleId(module.getId());
        assertThat(rows).extracting(ModuleVersion::getVersion).containsExactlyInAnyOrder("1.0.0", VERSION);
        assertThat(rows).filteredOn(ModuleVersion::isPreview).singleElement().satisfies(row -> {
            assertThat(row.getCommit()).isEqualTo(COMMIT);
            assertThat(row.getVersion()).isEqualTo(VERSION);
            assertThat(row.getPreviewBranch()).isEqualTo(BRANCH);
            assertThat(row.getPreviewSha256()).isEqualTo(DIGEST);
            assertThat(row.getStatus()).isEqualTo(VersionStatus.active);
            assertThat(row.getGitTag()).isNull();
        });
        assertThat(modules.findById(module.getId()).orElseThrow().getLatestVersion()).isEqualTo("1.0.0");
    }

    @Test
    void publishChecksItsInputsAgainAndRejectsConflicts() {
        Source source = open();
        rejected(400, () -> previews.publish(manager, source, BRANCH, "1.0.0", COMMIT, DIGEST));
        rejected(400, () -> previews.publish(manager, source, BRANCH, VERSION, "b".repeat(40), DIGEST));
        rejected(400, () -> previews.publish(manager, source, BRANCH, VERSION, COMMIT, DIGEST.toUpperCase()));
        rejected(400, () -> previews.publish(manager, source, "refs/heads/main", VERSION, COMMIT, DIGEST));
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
        Published first = publish(source);
        rejected(409, () -> previews.publish(manager, source, "main", VERSION, COMMIT, DIGEST));
        rejected(409, () -> previews.publish(manager, source, BRANCH, VERSION, COMMIT, "c".repeat(64)));
        String samePrefix = COMMIT.substring(0, 12) + "a".repeat(28);
        rejected(409, () -> previews.publish(manager, source, BRANCH, VERSION, samePrefix, DIGEST));
        ModuleVersion row = versions.findById(first.id()).orElseThrow();
        row.setStatus(VersionStatus.deprecated);
        versions.save(row);
        assertThat(publish(source).created()).isFalse();
        row.setStatus(VersionStatus.removed);
        versions.save(row);
        rejected(409, () -> publish(source));
        assertThat(versions.findById(first.id()).orElseThrow().getStatus()).isEqualTo(VersionStatus.removed);
    }

    @RepeatedTest(3)
    void simultaneousPublicationHasOneCreator() throws Exception {
        Source source = open();
        CyclicBarrier ready = new CyclicBarrier(2);
        Callable<Published> submit = () -> {
            ready.await(5, TimeUnit.SECONDS);
            return publish(source);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(submit);
            var right = pool.submit(submit);
            var results = List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
            assertThat(results).extracting(Published::created).containsExactlyInAnyOrder(true, false);
            assertThat(results).extracting(Published::id).containsOnly(results.getFirst().id());
        }
        assertThat(versions.findAllByModuleId(module.getId())).hasSize(1);
    }

    @Test
    void uploadPreflightBlocksConflictsWithoutMakingTheArchiveVisible() {
        Source source = open();
        previews.checkUpload(manager, source, BRANCH, VERSION, COMMIT, DIGEST);
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        publish(source);
        previews.checkUpload(manager, source, BRANCH, VERSION, COMMIT, DIGEST);
        rejected(409, () -> previews.checkUpload(manager, source, BRANCH, VERSION, COMMIT, "d".repeat(64)));
        rejected(409, () -> previews.checkUpload(manager, source, "other", VERSION, COMMIT, DIGEST));
        module.setFolder("elsewhere");
        modules.save(module);
        rejected(409, () -> previews.checkUpload(manager, source, BRANCH, VERSION, COMMIT, DIGEST));
    }

    @Test
    void requiresALiveIdentifiedUserAtEachBoundary() {
        Source source = open();
        for (var token : List.of(
                Jwt.withTokenValue("fixture").header("alg", "test").issuer(issuer).subject("user")
                        .claim("groups", List.of(GROUP)).build(),
                Jwt.withTokenValue("fixture").header("alg", "test").issuer(issuer)
                        .claim("groups", List.of(GROUP)).expiresAt(Instant.now().plusSeconds(90)).build(),
                Jwt.withTokenValue("fixture").header("alg", "test").issuer(issuer).subject("user")
                        .claim("groups", List.of(GROUP)).expiresAt(Instant.now().minusSeconds(30)).build())) {
            var denied = new JwtAuthenticationToken(token, List.of());
            rejected(404, () -> previews.open(denied, publisher.getId(), module.getId()));
            rejected(404, () -> previews.checkUpload(denied, source, BRANCH, VERSION, COMMIT, DIGEST));
            rejected(404, () -> previews.publish(denied, source, BRANCH, VERSION, COMMIT, DIGEST));
        }
    }

    @Test
    void callerAndCurrentModuleRightsAreCheckedAtBothEnds() {
        Source source = open();
        rejected(404, () -> previews.open(null, publisher.getId(), module.getId()));
        rejected(404, () -> previews.open(manager, other.getId(), module.getId()));
        for (var denied : List.of(caller("Terrakube", GROUP), caller("TerrakubeInternal", GROUP),
                caller("https://other.example.test", GROUP), caller(issuer, "READERS"))) {
            rejected(404, () -> previews.open(denied, publisher.getId(), module.getId()));
            rejected(404, () -> previews.publish(denied, source, BRANCH, VERSION, COMMIT, DIGEST));
        }
        managers.setRole("read"); // Overrides the custom manageModule flag.
        teamRepository.save(managers);
        rejected(404, () -> previews.checkUpload(manager, source, BRANCH, VERSION, COMMIT, DIGEST));
        rejected(404, () -> publish(source));
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
    }

    @Test
    void changedOriginOrDisabledPublisherCannotPublish() {
        Source source = open();
        module.setFolder("other");
        modules.save(module);
        rejected(409, () -> publish(source));
        Source fresh = open();
        module.setSource("https://github.com/example/other.git");
        modules.save(module);
        rejected(409, () -> publish(fresh));
        Source current = open();
        publisher.setDisabled(true);
        organizationRepository.save(publisher);
        rejected(404, () -> publish(current));
        rejected(404, this::open);
    }

    private Ssh key(Organization owner) {
        Ssh ssh = new Ssh();
        ssh.setName("test");
        ssh.setSshType(SshType.ed25519);
        ssh.setPrivateKey("synthetic fixture");
        ssh.setOrganization(owner);
        return keys.save(ssh);
    }

    @Test
    void detachedConnectionIsOwnedRedactedAndRechecked() throws Exception {
        module.setSsh(key(publisher));
        modules.save(module);
        Source source = open();
        assertThat(source.ssh().getOrganization().getName()).isEqualTo(publisher.getName());
        assertThat(source.toString()).doesNotContain(module.getSource(), "synthetic fixture");
        assertThat(mapper.writeValueAsString(source)).doesNotContain(module.getSource(), "synthetic fixture");
        module.setSsh(key(publisher));
        modules.save(module);
        rejected(409, () -> publish(source));
        module.setSsh(key(other));
        modules.save(module);
        rejected(404, this::open);
    }

    @Test
    void onlyOwnedVcsConnectionsOnTheApprovedHostCanBeUsed() {
        Vcs vcs = new Vcs();
        vcs.setName("preview");
        vcs.setDescription("Preview test connection");
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setOrganization(publisher);
        module.setVcs(vcsRepository.save(vcs));
        modules.save(module);
        Source source = open();
        assertThat(source.vcs().getOrganization().getName()).isEqualTo(publisher.getName());
        module.setSource("https://unrelated.example.test/repo.git");
        modules.save(module);
        rejected(404, this::open);
        module.setSource(source.source());
        vcs.setOrganization(other);
        vcsRepository.save(vcs);
        modules.save(module);
        rejected(404, this::open);
    }

    private void sync(String tag) {
        // Advance to the next poll without forcing a manual sync.
        Date due = modules.findById(module.getId()).orElseThrow().getNextRefresh();
        Date now = ModuleRefreshTransactions.toSeconds(System.currentTimeMillis());
        Date poll = due != null && due.after(now) ? due : now;
        var lease = new ModuleRefreshLease(new Date(poll.getTime() + 120_000));
        assertThat(refresh.claim(module.getId(), lease, poll)).isTrue();
        String gitTag = module.getTagPrefix() + "v" + tag;
        Ref ref = new ObjectIdRef.PeeledNonTag(Ref.Storage.NETWORK, "refs/tags/" + gitTag, ObjectId.fromString("a".repeat(40)));
        refresh.recordSuccess(module.getId(), lease, Map.of(tag, new NormalizedVersion(tag, gitTag)), Map.of(gitTag, ref));
    }

    @Test
    void pollingKeepsTheSnapshotWhenATagIsAddedMovedOrDeleted() {
        Published snapshot = publish(open());
        sync(VERSION);
        sync("1.0.0");
        ModuleVersion stored = versions.findById(snapshot.id()).orElseThrow();
        assertThat(stored.getCommit()).isEqualTo(COMMIT);
        assertThat(stored.getPreviewSha256()).isEqualTo(DIGEST);
        assertThat(stored.getGitTag()).isNull();
        assertThat(versions.findAllByModuleId(module.getId())).extracting(ModuleVersion::getVersion)
                .containsExactlyInAnyOrder(VERSION, "1.0.0");
    }

    @Test
    void aTagThatAlreadyOwnsTheVersionCannotBeReplaced() {
        sync(VERSION);
        rejected(409, () -> publish(open()));
        assertThat(versions.findAllByModuleId(module.getId())).singleElement().satisfies(row -> {
            assertThat(row.isPreview()).isFalse();
            assertThat(row.getGitTag()).isEqualTo("modules/network/v" + VERSION);
        });
    }

    private ResultActions request(RequestBuilder builder) throws Exception {
        ResultActions result = mvc.perform(builder);
        var response = result.andReturn();
        return response.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(response)) : result;
    }

    private String attributes(UUID id, Map<String, String> attributes) throws Exception {
        return mapper.writeValueAsString(Map.of("data", Map.of("type", "module_version", "id", id,
                "attributes", attributes)));
    }

    private ResultActions change(UUID id, Map<String, String> attributes) throws Exception {
        return request(patch(path + "/" + id).with(jwt().jwt(manager.getToken())).contentType(JSON_API)
                .content(attributes(id, attributes)));
    }

    private JsonNode registryVersions(String token, String version) throws Exception {
        String query = """
                query ($owner: String, $module: String, $release: String) {
                  organization(filter: $owner) { edges { node { id name
                    module(filter: $module) { edges { node { id name provider
                      version(filter: $release) { edges { node {
                        id version status gitTag commit previewBranch previewSha256
                      } } }
                    } } }
                  } } }
                }
                """;
        var variables = Map.of("owner", "name==" + publisher.getName(), "module", "name==network;provider==aws",
                "release", "version==" + version + ";status!=removed");
        String response = request(post("/graphql/api/v1").header("Authorization", "Bearer " + token)
                .contentType("application/json").content(mapper.writeValueAsString(Map.of("query", query, "variables", variables))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode root = mapper.readTree(response);
        assertThat(root.has("errors")).isFalse();
        JsonNode owner = root.at("/data/organization/edges/0/node");
        assertThat(owner.path("id").asText()).isEqualTo(publisher.getId().toString());
        JsonNode network = owner.at("/module/edges/0/node");
        assertThat(network.path("id").asText()).isEqualTo(module.getId().toString());
        assertThat(network.path("provider").asText()).isEqualTo("aws");
        JsonNode edges = network.at("/version/edges");
        assertThat(edges.isArray()).isTrue();
        return edges;
    }

    @Test
    void previewReceiptCanBeLookedUpByTheExactVersionFilterUsedByTheUi() throws Exception {
        sync("1.0.0");
        Published row = publish(open());
        request(get(path).with(jwt().jwt(manager.getToken()))
                .param("filter[module_version]", "version=='" + VERSION + "'"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(row.id().toString()))
                .andExpect(jsonPath("$.data[0].attributes.previewBranch").value(BRANCH))
                .andExpect(jsonPath("$.data[0].attributes.previewSha256").value(DIGEST));
    }

    @Test
    void organisationTransferCannotOrphanActiveOrRestorablePreviews() throws Exception {
        Published row = publish(open());
        String patchBody = """
                {"data":{"type":"module","id":"%s","relationships":{
                    "organization":{"data":{"type":"organization","id":"%s"}}}}}
                """.formatted(module.getId(), other.getId());
        String modulePath = path.substring(0, path.lastIndexOf('/'));
        for (String state : List.of("active", "removed")) {
            if ("removed".equals(state)) {
                change(row.id(), Map.of("status", state)).andExpect(status().isNoContent());
            }
            request(patch(modulePath).with(jwt().jwt(caller(issuer, "TERRAKUBE_ADMIN").getToken()))
                    .contentType(JSON_API).content(patchBody)).andExpect(status().isConflict());
            assertThat(modules.findById(module.getId()).orElseThrow().getOrganization().getId()).isEqualTo(publisher.getId());
        }
    }

    @Test
    void registryCanReadOnlyServedVersionsWithTheirImmutableSnapshotMetadata() throws Exception {
        String commit = "a".repeat(40);
        String version = ModulePreviewTransactions.version(BRANCH, "1.5.0", "pr42", commit);
        assertThat(version).isEqualTo("1.5.0-preview.pr42.gaaaaaaaaaaaa");
        Published row = previews.publish(manager, open(), BRANCH, version, commit, DIGEST);
        String token = generateRegistryToken();
        request(get(path + "/" + row.id()).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attributes.previewBranch").value(BRANCH))
                .andExpect(jsonPath("$.data.attributes.previewSha256").value(DIGEST))
                .andExpect(jsonPath("$.data.attributes.preview").doesNotExist());
        JsonNode served = registryVersions(token, version);
        assertThat(served.size()).isEqualTo(1);
        JsonNode result = served.at("/0/node");
        assertThat(result.path("id").asText()).isEqualTo(row.id().toString());
        assertThat(result.path("version").asText()).isEqualTo(version);
        assertThat(result.path("status").asText()).isEqualTo("active");
        assertThat(result.path("gitTag").isNull()).isTrue();
        assertThat(result.path("commit").asText()).isEqualTo(commit);
        assertThat(result.path("previewBranch").asText()).isEqualTo(BRANCH);
        assertThat(result.path("previewSha256").asText()).isEqualTo(DIGEST);
        change(row.id(), Map.of("status", "removed")).andExpect(status().isNoContent());
        assertThat(registryVersions(token, version).size()).isZero();
    }

    @Test
    void directCreationAndBackfillOfPreviewMarkersAreDenied() throws Exception {
        request(post(path).with(jwt().jwt(manager.getToken())).contentType(JSON_API).content("""
                {"data":{"type":"module_version","attributes":{"version":"%s","commit":"%s",
                  "previewBranch":"%s","previewSha256":"%s"}}}
                """.formatted(VERSION, COMMIT, BRANCH, DIGEST))).andExpect(status().isForbidden());
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
        sync("1.0.0");
        ModuleVersion tag = versions.findAllByModuleId(module.getId()).getFirst();
        change(tag.getId(), Map.of("previewBranch", BRANCH, "previewSha256", DIGEST)).andExpect(status().isForbidden());
        change(tag.getId(), Map.of("gitTag", "v1.0.0")).andExpect(status().isNoContent());
        assertThat(versions.findById(tag.getId()).orElseThrow().isPreview()).isFalse();
    }

    @Test
    void tagBasedVersionsCanStillBeCreatedAndDeleted() throws Exception {
        String reply = request(post(path).with(jwt().jwt(manager.getToken())).contentType(JSON_API).content("""
                {"data":{"type":"module_version","attributes":{"version":"1.0.1","commit":"%s","gitTag":"v1.0.1"}}}
                """.formatted(COMMIT))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(reply).at("/data/id").asText();
        request(delete(path + "/" + id).with(jwt().jwt(manager.getToken()))).andExpect(status().isNoContent());
        assertThat(versions.findAllByModuleId(module.getId())).isEmpty();
    }

    @Test
    void managersCanChangeOnlyStatusAndMessageAndServicesCannotAlterSnapshots() throws Exception {
        Published row = publish(open());
        UUID id = row.id();
        String token = generateRegistryToken();
        for (var field : Map.of("version", "2.0.0", "commit", "b".repeat(40), "gitTag", "v2.0.0",
                "previewBranch", "different", "previewSha256", "b".repeat(64)).entrySet()) {
            var patch = Map.of(field.getKey(), field.getValue());
            change(id, patch).andExpect(status().isForbidden());
            request(patch(path + "/" + id).header("Authorization", "Bearer " + token).contentType(JSON_API)
                    .content(attributes(id, patch))).andExpect(status().isForbidden());
        }
        request(patch(path + "/" + id).header("Authorization", "Bearer " + token).contentType(JSON_API)
                .content(attributes(id, Map.of("status", "removed")))).andExpect(status().isForbidden());
        request(delete(path + "/" + id).with(jwt().jwt(manager.getToken()))).andExpect(status().isForbidden());
        change(id, Map.of("status", "removed", "commit", "b".repeat(40))).andExpect(status().isForbidden());
        assertThat(versions.findById(id).orElseThrow().getStatus()).isEqualTo(VersionStatus.active);
        change(id, Map.of("status", "deprecated", "deprecationMessage", "Use the released module"))
                .andExpect(status().isNoContent());
        ModuleVersion stored = versions.findById(id).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(VersionStatus.deprecated);
        assertThat(stored.getDeprecationMessage()).isEqualTo("Use the released module");
        assertThat(stored.getCommit()).isEqualTo(COMMIT);
        assertThat(stored.getVersion()).isEqualTo(VERSION);
        change(id, Map.of("status", "removed")).andExpect(status().isNoContent());
        rejected(409, () -> publish(open()));
        change(id, Map.of("status", "active")).andExpect(status().isNoContent());
        assertThat(publish(open()).id()).isEqualTo(id);
    }

    @Test
    void aModuleRelationshipCannotMoveOrDetachAPreview() throws Exception {
        UUID id = publish(open()).id();
        Module destination = module("second");
        String from = path.substring(0, path.lastIndexOf('/'));
        String to = "/api/v1/organization/" + publisher.getId() + "/module/" + destination.getId();
        String link = """
                {"data":[{"type":"module_version","id":"%s"}]}
                """.formatted(id);
        request(patch(path + "/" + id).with(jwt().jwt(manager.getToken())).contentType(JSON_API).content("""
                {"data":{"type":"module_version","id":"%s","relationships":{
                   "module":{"data":{"id":"%s","type":"module"}}}}}
                """.formatted(id, destination.getId()))).andExpect(status().is4xxClientError());
        request(post(to + "/relationships/version").with(jwt().jwt(manager.getToken())).contentType(JSON_API).content(link))
                .andExpect(status().is4xxClientError());
        request(patch(to).with(jwt().jwt(manager.getToken())).contentType(JSON_API).content("""
                {"data":{"type":"module","id":"%s","relationships":{"version":%s}}}
                """.formatted(destination.getId(), link))).andExpect(status().is4xxClientError());
        request(delete(from + "/relationships/version").with(jwt().jwt(manager.getToken())).contentType(JSON_API).content(link))
                .andExpect(status().is4xxClientError());
        assertThat(versions.findById(id).orElseThrow().getModule().getId()).isEqualTo(module.getId());
    }
}
