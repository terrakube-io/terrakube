package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yahoo.elide.ElideResponse;
import com.yahoo.elide.core.request.route.Route;
import com.yahoo.elide.core.request.route.RouteResolver;
import com.yahoo.elide.jsonapi.JsonApi;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.security.state.StateService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class McpReadsTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReadDefinition read = new ReadDefinition("list_variables","",
        "/workspace/{workspaceId}/variable","variable",List.of("key"),List.of("key"),true,Map.of(),Map.of());

    private static final String WORKSPACE = "workspaceId";
    private static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String WS_ID = "db4235c8-febb-41ed-9884-8f1f6646caa0";
    private static final int STATE_LIMIT = 16 * 1024 * 1024;
    private final JsonApi api = mock(JsonApi.class);
    private final RouteResolver routes = mock(RouteResolver.class);
    private final StateService state = mock(StateService.class);
    private final StorageTypeService storage = mock(StorageTypeService.class);
    private final Authentication auth = new TestingAuthenticationToken("user", null, "ROLE_USER");
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final McpReads reads = new McpReads(api, routes, new PublicUrls("", "api.example.com", "", ""),
            mapper, null, null, state, storage);
    private final ReadDefinition outputTool = new ReadDefinition("get_workspace_outputs", "", "", "",
            List.of(), List.of(), false, Map.of(), Map.of());
    private final Map<String,Object> outputArgs = Map.of("organizationId", ORG_ID, WORKSPACE, WS_ID);

    @BeforeEach
    void caller() {
        request.setUserPrincipal(auth);
        when(routes.resolve(anyString(), anyString(), anyString(), anyMap(), anyMap()))
                .thenAnswer(call -> Route.builder().path(call.getArgument(2)).parameters(call.getArgument(4)).build());
    }

    private static ElideResponse<String> cannotPage(String type) {
        return new ElideResponse<>(400, "{\"errors\":[{\"detail\":\"Cannot paginate " + type + "\"}]}");
    }

    @Test
    void readsRemainingTwentyOf520AuthorizedJobs() throws Exception {
        var jobs = new ReadDefinition("list_jobs", "", "/workspace/{workspaceId}/job", "job",
                List.of("status"), List.of("status"), true, Map.of(), Map.of());
        var args = Map.<String,Object>of(WORKSPACE, WS_ID, "offset", 500, "limit", 20, "status", "completed");
        var responses = IntStream.rangeClosed(1, 520).mapToObj(i -> Map.of("type", "job", "id", "" + (521-i))).toList();
        when(api.get(any(), any(), any())).thenReturn(cannotPage("job"))
                .thenReturn(new ElideResponse<>(200, mapper.writeValueAsString(Map.of("data", responses.subList(0, 500)))))
                .thenReturn(new ElideResponse<>(200, mapper.writeValueAsString(Map.of("data", responses.subList(500, 520)))));

        var result = mapper.valueToTree(reads.execute(jobs, args, request));
        assertThat(result.findValuesAsText("id")).containsExactlyElementsOf(
                IntStream.rangeClosed(1, 20).mapToObj(i -> String.valueOf(21-i)).toList());
        var route = ArgumentCaptor.forClass(Route.class);
        verify(api, times(3)).get(route.capture(), any(), any());
        assertThat(route.getValue().getParameters()).containsEntry("sort", List.of("-id"))
                .containsEntry("filter[job]", List.of("(status=='completed');id=lt=21"))
                .doesNotContainKeys("page[offset]", "page[limit]");
    }

    @Test
    void countsOnlyVisibleRowsAcrossShortBatchesAndRejectsNonProgress() throws Exception {
        var args = Map.<String,Object>of(WORKSPACE, WS_ID, "offset", 1, "limit", 1);
        var first = new ElideResponse<>(200, "{\"data\":[{\"type\":\"variable\",\"id\":\"a\"}]}");
        var next = new ElideResponse<>(200, "{\"data\":[{\"type\":\"variable\",\"id\":\"c\"}]}");
        when(api.get(any(), any(), any())).thenReturn(cannotPage("variable")).thenReturn(first).thenReturn(next)
                .thenReturn(cannotPage("variable")).thenReturn(first);
        assertThat(mapper.valueToTree(reads.execute(read, args, request)).findValuesAsText("id")).containsExactly("c");
        assertThatThrownBy(() -> reads.execute(read, args, request)).isInstanceOf(McpReads.PaginationException.class);
    }

    @Test
    void preservesNativePagingAndDoesNotRetryUnrelatedErrors() throws Exception {
        var args = Map.<String,Object>of(WORKSPACE, WS_ID, "offset", 100000);
        when(api.get(any(), any(), any())).thenReturn(new ElideResponse<>(200, "{\"data\":[{\"type\":\"variable\",\"id\":\"x\"}]}"))
                .thenReturn(new ElideResponse<>(400, "{}"));
        assertThat(mapper.valueToTree(reads.execute(read, args, request)).findValuesAsText("id")).containsExactly("x");
        assertThatThrownBy(() -> reads.execute(read, args, request)).isInstanceOf(SecurityException.class);
        var pastEnd = Map.<String,Object>of(WORKSPACE, WS_ID, "offset", 100001);
        assertThatThrownBy(() -> reads.execute(read, pastEnd, request)).isInstanceOf(IllegalArgumentException.class);
        verify(api, times(2)).get(any(), any(), any());
    }

    @Test
    void verifiesPermissionAndWorkspaceBindingBeforeReadingState() {
        when(state.hasReadStatePermission(auth, ORG_ID, WS_ID)).thenReturn(false, true);
        when(api.get(any(), any(), any())).thenReturn(new ElideResponse<>(200, "{\"data\":{\"id\":\"other\"}}"));
        assertThatThrownBy(() -> reads.execute(outputTool, outputArgs, request)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(api);
        assertThatThrownBy(() -> reads.execute(outputTool, outputArgs, request)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(storage);
    }

    @Test
    void acceptsExactStateLimitAndRejectsExtraByteBeforeParsing() throws Exception {
        when(state.hasReadStatePermission(auth, ORG_ID, WS_ID)).thenReturn(true);
        when(api.get(any(), any(), any())).thenReturn(new ElideResponse<>(200, "{\"data\":{\"id\":\"" + WS_ID + "\"}}"));
        byte[] exact = new byte[STATE_LIMIT];
        java.util.Arrays.fill(exact, (byte) ' ');
        byte[] json = "{\"version\":4,\"outputs\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.arraycopy(json, 0, exact, 0, json.length);
        when(storage.readCurrentStatePrefix(ORG_ID, WS_ID, STATE_LIMIT + 1)).thenReturn(exact, new byte[STATE_LIMIT + 1]);
        assertThat(reads.execute(outputTool, outputArgs, request)).isEqualTo(Map.of("outputs", Map.of()));
        assertThatThrownBy(() -> reads.execute(outputTool, outputArgs, request)).isInstanceOf(McpReads.StateTooLargeException.class);
        verify(storage, never()).getCurrentTerraformState(any(), any());
    }

    @Test
    void everyGeneratedReadResolvesFromItsSchemaAndDropsUnapprovedData() throws Exception {
        try (var in = getClass().getResourceAsStream("/mcp/mcp-tools.json")) {
            var definitions = mapper.readValue(in, ReadDefinition[].class);
            assertThat(definitions).isNotEmpty();
            for (var definition : definitions) {
                var args = new java.util.HashMap<String, Object>();
                for (var key : (List<?>) definition.input().get("required")) {
                    args.put(key.toString(), "123");
                }
                assertThat(McpReads.path(definition, args)).as(definition.name())
                    .startsWith("/").doesNotContain("{", "}", "..");
                var row = mapper.createObjectNode().put("type", definition.type()).put("id", "123");
                row.putObject("attributes").put("value", "secret").put("privateKey", "secret")
                    .put("token", "secret").put("password", "secret").put("unreviewed", "secret");
                row.putObject("relationships").put("unreviewed", "secret");
                assertThat(McpReads.project(definition, row)).as(definition.name()).containsOnlyKeys("id");
            }
        }
    }

    @Test
    void restrictsQueriesAndResponses() throws Exception {
        assertThat(McpReads.query(read,Map.of("key","region"))).containsEntry("fields[variable]",List.of("key"))
            .containsEntry("filter[variable]",List.of("key=='region'"));
        var wildcard = Map.<String,Object>of("key","*");
        var oversized = Map.<String,Object>of("limit",101);
        var invalidId = Map.<String,Object>of("workspaceId","../other");
        assertThatThrownBy(() -> McpReads.query(read,wildcard)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpReads.query(read,oversized)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpReads.path(read,invalidId)).isInstanceOf(IllegalArgumentException.class);
        var row = mapper.readTree("""
            {"type":"variable","id":"1","attributes":{"key":"region","value":"secret"}}
            """);
        assertThat(McpReads.project(read,row)).containsOnlyKeys("id","key");
    }

    @Test
    void releasesOnlyPublicScalarOutputsInStateV4() throws Exception {
        var outputs = mapper.readTree("""
            {"version":4,"outputs":{"bucket":{"type":"string","value":"demo"},
             "token":{"type":"string","sensitive":true,"value":"secret"},
             "bad":{"type":"string","sensitive":null,"value":"secret"},
             "unknown":{"value":"secret"},"nested":{"sensitive":false,"value":{"password":"secret"}}}}
            """);
        assertThat(mapper.writeValueAsString(McpReads.approvedOutputs(outputs)))
            .isEqualTo("{\"outputs\":{\"bucket\":\"demo\"}}");
        assertThat(McpReads.summarize("Error: no matching EC2 VPC found\nwith data.aws_vpc.missing,\nsecret",2))
            .containsExactly("No matching resource found","Resource: data.aws_vpc.missing");
    }

    @Test
    void exactLoopbackRedirectsOnlyOverPlainHttp() {
        McpClients.validateRedirect("http://127.0.0.1:32133/callback/terrakube");
        for (String invalid : List.of("http://example.org/callback","http://localhost@attacker.test:1234/",
                "http://127.0.0.1:1234/#fragment","http://localhost/callback")) {
            assertThatThrownBy(() -> McpClients.validateRedirect(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
