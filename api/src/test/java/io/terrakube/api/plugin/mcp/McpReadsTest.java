package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class McpReadsTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReadDefinition read = new ReadDefinition("list_variables","",
        "/workspace/{workspaceId}/variable","variable",List.of("key"),List.of("key"),true,Map.of(),Map.of());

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
