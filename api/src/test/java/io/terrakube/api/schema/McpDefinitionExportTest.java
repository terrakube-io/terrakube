package io.terrakube.api.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.mcp.ReadDefinition;
import io.terrakube.api.schema.ResourceModel.TypeModel;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

class McpDefinitionExportTest {
    private static final Path MODEL = Path.of("../ui/src/domain/generated/resource-model.json");
    private static final Path OUTPUT = Path.of("src/main/resources/mcp/mcp-tools.json");
    private static final Set<String> DENIED = Set.of("value", "token", "accessToken", "signingSecret",
        "clientSecret", "privateKey", "encryptedVariables", "variables", "output", "terraformPlan", "tcl");
    private final ObjectMapper mapper = new ObjectMapper().enable(
        com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Map<String, TypeModel> types = new TreeMap<>();

    @Test
    void definitionsMatchExport() throws Exception {
        var model = mapper.readValue(MODEL.toFile(), ResourceModel.class);
        assertThat(model.problems()).isEmpty();
        model.types().forEach(t -> types.put(t.name(), t));
        var reviewed = new HashSet<>(ReadCatalog.EXCLUDED.keySet());
        List<ReadDefinition> definitions = new ArrayList<>();
        for (var read : ReadCatalog.resources()) {
            assertThat(reviewed.add(read.type())).isTrue();
            generate(read, definitions);
        }
        assertThat(reviewed).containsExactlyInAnyOrderElementsOf(types.keySet());
        assertThat(definitions).extracting(ReadDefinition::name).doesNotHaveDuplicates();
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(definitions) + "\n";
        if (Boolean.getBoolean("mcp.update")) {
            Files.createDirectories(OUTPUT.getParent());
            Files.writeString(OUTPUT, json);
        }
        assertThat(Files.readString(OUTPUT)).isEqualTo(json);
    }

    private void generate(ReadCatalog.ReadResource read, List<ReadDefinition> result) {
        var inputs = new LinkedHashMap<String, Object>();
        TypeModel type = null;
        var path = new StringBuilder();
        boolean many = true;
        for (String segment : read.path().split("/")) {
            if (type == null) {
                type = types.get(segment);
                assertThat(type.root()).isTrue();
            } else {
                if (many) {
                    path.append(id(type, inputs));
                }
                var rel = type.relationships().stream().filter(r -> r.name().equals(segment)).findFirst().orElseThrow();
                type = types.get(rel.target());
                many = rel.many();
            }
            path.append('/').append(segment);
        }
        assertThat(type.name()).isEqualTo(read.type());
        var row = new TreeMap<String, Object>();
        row.put("id", Map.of("type", "string"));
        assertThat(DENIED).isNotEmpty();
        for (String field : read.fields()) {
            assertThat(field).isNotIn(DENIED);
            var attribute = type.attributes().stream().filter(a -> a.name().equals(field)).findFirst()
                .orElseThrow(() -> new IllegalStateException(read.type() + "." + field));
            assertThat(attribute.optional() || attribute.computed()).as(field).isFalse();
            var schema = scalar(attribute.type());
            row.put(field, attribute.nullable() ? Map.of("anyOf", List.of(schema, Map.of("type","null"))) : schema);
        }
        var required = List.copyOf(inputs.keySet());
        String alias = switch (type.name()) {
            case "version" -> "provider_version";
            case "globalvar" -> "global_variable";
            case "federated" -> "federated_credential";
            case "vcs" -> "vcs_connection";
            case "item" -> "collection_item";
            case "runTrigger" -> "run_trigger";
            case "workspacetag" -> "workspace_tag";
            default -> type.name();
        };
        String context = type.description() == null ? "" : " " + type.description();
        if (many) {
            var list = new TreeMap<>(inputs);
            for (var filter : read.filters()) {
                assertThat(read.fields()).contains(filter);
                var attr = type.attributes().stream().filter(a -> a.name().equals(filter)).findFirst().orElseThrow();
                list.put(filter, scalar(attr.type()));
            }
            list.put("limit", Map.of("type","integer","minimum",1,"maximum",100,"default",20));
            list.put("offset", Map.of("type","integer","minimum",0,"maximum",100000));
            var output = Map.<String,Object>of("items",Map.of("type","array","items",object(row,List.of("id"))));
            String plural = switch (alias) {
                case "history" -> "histories";
                case "project_summary" -> "project_summaries";
                case "address" -> "addresses";
                case "access", "project_access", "ssh" -> alias + "_entries";
                default -> alias + "s";
            };
            result.add(new ReadDefinition("list_" + plural, "List " + plural.replace('_',' ')
                + " with optional exact filters and pagination." + context, path.toString(), type.name(), read.fields(),
                read.filters(), true, object(list, required), object(output,List.of("items"))));
        }
        if (many) {
            if (type.root()) {
                inputs.clear();
                path.setLength(0);
                path.append('/').append(type.name());
            }
            path.append(id(type, inputs));
        }
        result.add(new ReadDefinition("get_" + alias, "Get one " + alias.replace('_',' ') + "." + context,
            path.toString(), type.name(), read.fields(), List.of(), false, object(inputs,List.copyOf(inputs.keySet())),
            object(row,List.of("id"))));
    }

    private String id(TypeModel type, Map<String,Object> inputs) {
        String name = type.name() + "Id";
        inputs.put(name, scalar(type.idType()));
        return "/{" + name + "}";
    }

    private Map<String,Object> object(Map<String,Object> fields, List<String> required) {
        return Map.of("type","object","properties",fields,"required",required,"additionalProperties",false);
    }

    private Map<String,Object> scalar(TypeDescriptor value) {
        return switch (value) {
            case TypeDescriptor.Str s -> s.format() == null ? Map.of("type","string") : Map.of("type","string","format",s.format());
            case TypeDescriptor.Bool _ -> Map.of("type","boolean");
            case TypeDescriptor.Num n -> Map.of("type","decimal".equals(n.format()) ? "number" : "integer");
            case TypeDescriptor.EnumOf e -> Map.of("type","string","enum",e.values());
            case TypeDescriptor.DateTime _ -> Map.of("type","string");
            default -> throw new IllegalArgumentException("Unsafe read type " + value);
        };
    }
}
