package io.terrakube.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.team.Team;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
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

class ModuleShareTests extends ServerApplicationTests {
    // Mirrors SharedModuleAccess in the registry. Both the list and ticket checks read this shape.
    private static final String SEARCH = """
            query ($owner: String, $module: String, $release: String) {
              organization(filter: $owner) { edges { node {
                id name
                module(filter: $module) { edges { node {
                  id name provider tagPrefix
                  share { pageInfo { totalRecords } edges { node { id consumerId } } }
                  version(filter: $release) { edges { node { id version status gitTag commit } } }
                } } }
              } } }
            }
            """;
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String JSON_API = "application/vnd.api+json";
    private static final String MANAGERS = "MODULE_PUBLISHERS";
    private static final String READERS = "MODULE_READERS";

    @MockitoBean RegistryChangeFeed changes;
    @Autowired WebApplicationContext context;
    @Autowired ModuleRepository modules;
    @Autowired ModuleVersionRepository versions;
    @Autowired JdbcTemplate jdbc;
    @Value("${io.terrakube.token.issuer-uri}") String issuer;
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    private Organization publisher;
    private Organization consumer;
    private Module module;
    private String path;

    @BeforeEach
    void prepare() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        publisher = organization("source-");
        consumer = organization("consumer-");
        createTeam(publisher, MANAGERS, "custom");
        createTeam(publisher, READERS, "read");
        module = module("network");
        path = "/api/v1/organization/" + publisher.getId() + "/module/" + module.getId();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from module_version where module_id = ?", module.getId().toString());
        jdbc.update("delete from module where organization_id = ?", publisher.getId().toString());
        jdbc.update("delete from team where organization_id in (?, ?)",
                publisher.getId().toString(), consumer.getId().toString());
        jdbc.update("delete from organization where id in (?, ?)",
                publisher.getId().toString(), consumer.getId().toString());
    }

    private Organization organization(String prefix) {
        Organization org = new Organization();
        org.setName(prefix + UUID.randomUUID().toString().substring(0, 8));
        return organizationRepository.save(org);
    }

    private void createTeam(Organization owner, String name, String role) {
        Team team = new Team();
        team.setName(name);
        team.setOrganization(owner);
        team.setRole(role);
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(false);
        team.setManageModule(true); // The predefined read role still takes precedence.
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        teamRepository.save(team);
    }

    private Module module(String name) {
        Module result = new Module();
        result.setName(name);
        result.setProvider("aws");
        result.setTagPrefix("modules/network/");
        result.setOrganization(publisher);
        result.setSource("https://git.example.test/infra/" + name + ".git");
        return modules.save(result);
    }

    private RequestPostProcessor member(String group) {
        return jwt().jwt(token -> token.issuer(issuer).subject("user").expiresAt(Instant.now().plusSeconds(300))
                .claim("email", "publisher@example.test").claim("name", "Publisher").claim("groups", List.of(group)));
    }

    private ResultActions request(RequestBuilder builder) throws Exception {
        ResultActions result = mvc.perform(builder);
        var response = result.andReturn();
        return response.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(response)) : result;
    }

    private ResultActions create(RequestPostProcessor user, UUID target) throws Exception {
        return request(post(path + "/share").with(user).contentType(JSON_API)
                .content("""
                        {"data":{"type":"module_share","attributes":{"consumerId":"%s"}}}
                        """.formatted(target)));
    }

    private String grant() throws Exception {
        return grant(consumer);
    }

    private String grant(Organization target) throws Exception {
        var result = create(member(MANAGERS), target.getId()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.attributes.consumerId").value(target.getId().toString()))
                .andReturn().getResponse();
        return mapper.readTree(result.getContentAsString()).at("/data/id").asText();
    }

    @Test
    void managerCanGrantReadAndRevoke() throws Exception {
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        String id = grant();
        verify(changes).module(publisher.getName(), module.getName(), module.getProvider());
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id))
                .andExpect(jsonPath("$.data[0].attributes.consumerId").value(consumer.getId().toString()))
                .andExpect(jsonPath("$.data[0].attributes.createdBy").value("publisher@example.test"))
                .andExpect(jsonPath("$.data[0].attributes.consumerDisabled").doesNotExist())
                .andExpect(jsonPath("$.data[0].relationships.consumer").doesNotExist());
        create(member(MANAGERS), consumer.getId()).andExpect(status().isConflict());
        verifyNoMoreInteractions(changes);
        request(delete(path + "/share/" + id).with(member(MANAGERS))).andExpect(status().isNoContent());
        verify(changes, times(2)).module(publisher.getName(), module.getName(), module.getProvider());
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void managersCanRevokeDisabledGrantsAndTheRegistryPagesOnlyEnabledGrants() throws Exception {
        String prefix = "recipient-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        var consumers = new ArrayList<Organization>();
        for (int i = 0; i < 506; i++) {
            var target = new Organization();
            target.setName(prefix + i);
            target.setDisabled(i == 0);
            consumers.add(target);
        }
        var saved = organizationRepository.saveAllAndFlush(consumers);
        try {
            // Put the disabled grant first. Filtering it after pagination would omit a live grant.
            long batch = UUID.randomUUID().getMostSignificantBits();
            var ids = new ArrayList<String>();
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < saved.size(); i++) {
                String id = new UUID(batch, i).toString();
                ids.add(id);
                rows.add(new Object[] {id, module.getId().toString(), saved.get(i).getId().toString()});
            }
            jdbc.batchUpdate("insert into module_share (id, module_id, consumer_id) values (?, ?, ?)", rows);

            assertThat(grantPage(1, null)).containsExactlyElementsOf(ids.subList(0, 500));
            assertThat(grantPage(2, null)).containsExactlyElementsOf(ids.subList(500, 506));
            String registry = generateRegistryToken();
            assertThat(grantPage(1, registry)).containsExactlyElementsOf(ids.subList(1, 501));
            assertThat(grantPage(2, registry)).containsExactlyElementsOf(ids.subList(501, 506));
            assertThat(grantPage(3, registry)).isEmpty();
            var grants = mapper.readTree(queryRegistry("status!=removed"))
                    .at("/data/organization/edges/0/node/module/edges/0/node/share");
            assertThat(grants.at("/pageInfo/totalRecords").asInt()).isEqualTo(505);
            assertThat(grants.at("/edges").size()).isEqualTo(500);
            request(get(path + "/share").with(member(READERS)).param("page[size]", "500").param("sort", "id"))
                    .andExpect(status().is4xxClientError());
        } finally {
            organizationRepository.deleteAllByIdInBatch(saved.stream().map(Organization::getId).toList());
        }
    }

    private List<String> grantPage(int number, String registry) throws Exception {
        var query = get(path + "/share").param("page[size]", "500")
                .param("page[number]", Integer.toString(number)).param("sort", "id");
        if (registry == null) {
            query.with(member(MANAGERS));
        } else {
            query.header("Authorization", "Bearer " + registry);
        }
        var response = request(query).andExpect(status().isOk()).andReturn().getResponse();
        var ids = new ArrayList<String>();
        for (var grant : mapper.readTree(response.getContentAsString()).path("data")) {
            ids.add(grant.path("id").asText());
        }
        return ids;
    }

    @Test
    void grantReadsUseTheSameNormalisedRoleAndTeamAsWrites() throws Exception {
        createTeam(publisher, "padded", " custom ");
        createTeam(publisher, "legacy", "   ");
        String id = grant();
        for (String team : List.of("padded", "legacy")) {
            request(get(path + "/share").with(member(team)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(id));
        }
        request(get(path + "/share").with(member(READERS))).andExpect(status().is4xxClientError());
        request(delete(path + "/share/" + id).with(member("padded"))).andExpect(status().isNoContent());
    }

    @Test
    void grantsAreIndependentAndRevocationInvalidatesTheOriginalGrantId() throws Exception {
        String revoked = grant();
        Organization second = organization("second-");
        try {
            String retained = grant(second);
            request(delete(path + "/share/" + revoked).with(member(MANAGERS))).andExpect(status().isNoContent());
            assertThat(queryRegistry("status!=removed")).contains(retained, second.getId().toString())
                    .doesNotContain("errors", revoked, consumer.getId().toString());
            String replacement = grant();
            assertThat(replacement).isNotEqualTo(revoked);
            second.setDisabled(true);
            organizationRepository.save(second);
            assertThat(queryRegistry("status!=removed")).contains(replacement, consumer.getId().toString())
                    .doesNotContain("errors", revoked, retained, second.getId().toString());
        } finally {
            jdbc.update("delete from organization where id = ?", second.getId().toString());
        }
    }

    @Test
    void aRevokedGrantIdCannotBeReusedByTheClient() throws Exception {
        String id = grant();
        request(delete(path + "/share/" + id).with(member(MANAGERS))).andExpect(status().isNoContent());
        var response = request(post(path + "/share").with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"type":"module_share","id":"%s","attributes":{"consumerId":"%s"}}}
                        """.formatted(id, consumer.getId()))).andExpect(status().isCreated()).andReturn().getResponse();
        String replacement = mapper.readTree(response.getContentAsString()).at("/data/id").asText();
        assertThat(replacement).isNotBlank().isNotEqualTo(id);
        assertThat(queryRegistry("status!=removed")).contains(replacement).doesNotContain("errors", id);
    }

    @RepeatedTest(3)
    void concurrentGrantsCreateOnlyOneRow() throws Exception {
        var ready = new CyclicBarrier(2);
        Callable<Integer> submit = () -> {
            ready.await(5, TimeUnit.SECONDS);
            return create(member(MANAGERS), consumer.getId()).andReturn().getResponse().getStatus();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(submit);
            var right = pool.submit(submit);
            assertThat(List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void rejectsInvalidDestinations() throws Exception {
        for (String value : List.of("null", "\"not-a-uuid\"", "\"0-0-0-0-0\"")) {
            request(post(path + "/share").with(member(MANAGERS)).contentType(JSON_API)
                    .content("""
                            {"data":{"type":"module_share","attributes":{"consumerId":%s}}}
                            """.formatted(value))).andExpect(status().isBadRequest());
        }
        create(member(MANAGERS), publisher.getId()).andExpect(status().isBadRequest());
        create(member(MANAGERS), UUID.randomUUID()).andExpect(status().isBadRequest());
        consumer.setDisabled(true);
        organizationRepository.save(consumer);
        create(member(MANAGERS), consumer.getId()).andExpect(status().isBadRequest());
    }

    @Test
    void ordinaryReadersCanReadTheModuleWithoutItsGrantIdentifiers() throws Exception {
        String id = grant();
        var response = request(get(path).with(member(READERS))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain(id, consumer.getId().toString());
        for (String suffix : List.of("?include=share", "/relationships/share")) {
            var restricted = request(get(path + suffix).with(member(READERS))).andExpect(status().isOk())
                    .andReturn().getResponse();
            assertThat(restricted.getContentAsString()).doesNotContain(id, consumer.getId().toString());
        }
        request(get(path + "/share").with(member(READERS))).andExpect(status().isNotFound());
        request(get(path + "/share/" + id).with(member(READERS))).andExpect(status().isNotFound());
        request(get("/api/v1/organization/" + publisher.getId() + "/module").with(member(READERS))
                .queryParam("filter[module]", "share.consumerId==" + consumer.getId()))
                .andExpect(status().isBadRequest());
        String graphql = request(post("/graphql/api/v1").with(member(READERS))
                .contentType("application/json").content(search("status!=removed")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(graphql).doesNotContain(id, consumer.getId().toString());
        create(member(READERS), consumer.getId()).andExpect(status().isNotFound());
        request(delete(path + "/share/" + id).with(member(READERS))).andExpect(status().is4xxClientError());
    }

    @Test
    void managingTheConsumerGivesNoPublisherApiRights() throws Exception {
        String id = grant();
        String recipient = "CONSUMER_MANAGERS";
        createTeam(consumer, recipient, "custom");
        request(get("/api/v1/organization/" + consumer.getId()).with(member(recipient))).andExpect(status().isOk());
        request(get(path).with(member(recipient))).andExpect(status().is4xxClientError());
        request(get(path + "/share").with(member(recipient))).andExpect(status().is4xxClientError());
        create(member(recipient), consumer.getId()).andExpect(status().is4xxClientError());
        request(delete(path + "/share/" + id).with(member(recipient))).andExpect(status().is4xxClientError());
        assertThat(queryRegistry("status!=removed")).contains(id).doesNotContain("errors");
    }

    @Test
    void requiresAnIdentifiedManagerWithAnUnexpiredSessionForAllGrantOperations() throws Exception {
        Instant now = Instant.now();
        var missingSubject = jwt().jwt(token -> token.issuer(issuer).claims(claims -> claims.remove("sub"))
                .expiresAt(now.plusSeconds(300)).claim("groups", List.of(MANAGERS)));
        var missingExpiry = jwt().jwt(token -> token.issuer(issuer).subject("user").claims(claims -> claims.remove("exp"))
                .claim("groups", List.of(MANAGERS)));
        var expired = jwt().jwt(token -> token.issuer(issuer).subject("user").issuedAt(now.minusSeconds(600))
                .expiresAt(now.minusSeconds(300)).claim("groups", List.of(MANAGERS)));
        List<RequestPostProcessor> sessions = List.of(missingSubject, missingExpiry, expired);
        for (var session : sessions) {
            create(session, consumer.getId()).andExpect(status().is4xxClientError());
        }
        String id = grant();
        for (var session : sessions) {
            request(get(path + "/share").with(session)).andExpect(status().is4xxClientError());
            request(delete(path + "/share/" + id).with(session)).andExpect(status().is4xxClientError());
        }
        request(get(path + "/share/" + id).with(member(MANAGERS))).andExpect(status().isOk());
    }

    @Test
    void noGrantMutationsThroughTokensOrUpdates() throws Exception {
        List<String> tokens = List.of(generateRegistryToken(), generateExecutorToken(), generatePAT(MANAGERS));
        for (String token : tokens) {
            request(post(path + "/share").header("Authorization", "Bearer " + token).contentType(JSON_API)
                    .content("""
                            {"data":{"type":"module_share","attributes":{"consumerId":"%s"}}}
                            """.formatted(consumer.getId())))
                    .andExpect(status().is4xxClientError());
        }

        String id = grant();
        for (String token : tokens) {
            request(delete(path + "/share/" + id).header("Authorization", "Bearer " + token))
                    .andExpect(status().is4xxClientError());
        }
        request(patch(path + "/share/" + id).with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"id":"%s","type":"module_share","attributes":{"consumerId":"%s"}}}
                        """.formatted(id, UUID.randomUUID()))).andExpect(status().is4xxClientError());
        request(patch(path + "/share/" + id).with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"id":"%s","type":"module_share","relationships":{
                             "module":{"data":{"id":"%s","type":"module"}}}}}
                        """.formatted(id, module("other").getId()))).andExpect(status().is4xxClientError());
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id))
                .andExpect(jsonPath("$.data[0].attributes.consumerId").value(consumer.getId().toString()));
    }

    @Test
    void thePathDeterminesTheModuleAndTheGrantCannotBeMoved() throws Exception {
        Module other = module("other");
        // Elide accepts a redundant parent in the body. The nested URL must still win.
        var response = request(post(path + "/share").with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"type":"module_share","attributes":{"consumerId":"%s"},"relationships":{
                            "module":{"data":{"id":"%s","type":"module"}}}}}
                        """.formatted(consumer.getId(), other.getId()))).andExpect(status().isCreated())
                .andReturn().getResponse();
        String id = mapper.readTree(response.getContentAsString()).at("/data/id").asText();
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id));
        String destination = "/api/v1/organization/" + publisher.getId() + "/module/" + other.getId();
        request(post(destination + "/relationships/share").with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":[{"type":"module_share","id":"%s"}]}
                        """.formatted(id))).andExpect(status().is4xxClientError());
        request(patch(destination).with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"type":"module","id":"%s","relationships":{
                            "share":{"data":[{"type":"module_share","id":"%s"}]}}}}
                        """.formatted(other.getId(), id))).andExpect(status().is4xxClientError());
        request(get(destination + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id));
    }

    @Test
    void sourceChangeRequiresRevocation() throws Exception {
        String id = grant();
        request(patch(path).with(member(MANAGERS)).contentType(JSON_API)
                .content("""
                        {"data":{"type":"module","id":"%s","attributes":{"description":"A new description","source":"%s"}}}
                        """.formatted(module.getId(), module.getSource()))).andExpect(status().isNoContent());
        String change = """
                {"data":{"type":"module","id":"%s","attributes":{"source":"https://git.example.test/other.git"}}}
                """.formatted(module.getId());
        request(patch(path).with(member(MANAGERS)).contentType(JSON_API).content(change))
                .andExpect(status().isConflict());
        for (String field : List.of("folder", "tagPrefix")) {
            request(patch(path).with(member(MANAGERS)).contentType(JSON_API)
                    .content("""
                            {"data":{"type":"module","id":"%s","attributes":{"%s":"other"}}}
                            """.formatted(module.getId(), field))).andExpect(status().isConflict());
        }
        request(delete(path + "/share/" + id).with(member(MANAGERS))).andExpect(status().isNoContent());
        request(patch(path).with(member(MANAGERS)).contentType(JSON_API).content(change))
                .andExpect(status().isNoContent());
    }

    private String search(String release) throws Exception {
        var variables = Map.of("owner", "name==" + publisher.getName(),
                "module", "name==network;provider==aws", "release", release);
        return mapper.writeValueAsString(Map.of("query", SEARCH, "variables", variables));
    }

    private String queryRegistry(String release) throws Exception {
        return request(post("/graphql/api/v1").header("Authorization", "Bearer " + generateRegistryToken())
                        .contentType("application/json").content(search(release)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private UUID release(String versionNumber, VersionStatus status) {
        ModuleVersion version = new ModuleVersion();
        version.setModule(module);
        version.setVersion(versionNumber);
        version.setGitTag(module.getTagPrefix() + "v" + versionNumber);
        version.setStatus(status);
        version.setCommit(COMMIT);
        return versions.save(version).getId();
    }

    @Test
    void registryReadsEnabledGrantsOnly() throws Exception {
        String id = grant();
        UUID first = release("1.0.0", VersionStatus.active);
        UUID second = release("1.1.0", VersionStatus.deprecated);
        UUID removed = release("2.0.0", VersionStatus.removed);
        assertThat(queryRegistry("status!=removed")).contains(consumer.getId().toString(), id,
                        module.getId().toString(), first.toString(), second.toString(), "deprecated")
                .doesNotContain("errors", removed.toString());
        String exact = queryRegistry("version==1.0.0;status!=removed");
        assertThat(exact).contains(consumer.getId().toString(), id, first.toString(), COMMIT, "active",
                        "\"tagPrefix\":\"modules/network/\"", "\"gitTag\":\"modules/network/v1.0.0\"")
                .doesNotContain("errors", second.toString(), removed.toString());
        consumer.setDisabled(true);
        organizationRepository.save(consumer);
        assertThat(queryRegistry("version==1.0.0;status!=removed"))
                .doesNotContain("errors", consumer.getId().toString(), id);
        request(get(path + "/share").header("Authorization", "Bearer " + generateRegistryToken()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id));
        request(delete(path + "/share/" + id).with(member(MANAGERS))).andExpect(status().isNoContent());
    }

    @Test
    void disablingTheSourceHidesItsGrantsFromTheRegistry() throws Exception {
        String id = grant();
        publisher.setDisabled(true);
        organizationRepository.save(publisher);
        assertThat(queryRegistry("status!=removed"))
                .doesNotContain("errors", id, publisher.getId().toString(), consumer.getId().toString());
    }

    @Test
    void permanentConsumerDeletionRemovesTheGrant() throws Exception {
        grant();
        organizationRepository.delete(consumer);
        request(get(path + "/share").with(member(MANAGERS))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }
}
