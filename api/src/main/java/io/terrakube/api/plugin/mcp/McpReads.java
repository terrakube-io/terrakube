package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yahoo.elide.core.request.route.RouteResolver;
import com.yahoo.elide.jsonapi.JsonApi;
import com.yahoo.elide.spring.security.HttpServletRequestUser;
import io.terrakube.api.plugin.logs.StepLogService;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.security.job.JobLogAccessService;
import io.terrakube.api.plugin.security.state.StateService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

@Component
@ConditionalOnProperty(name = "io.terrakube.mcp.enabled", havingValue = "true")
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
class McpReads {
    private static final String LIMIT = "limit";

    private final JsonApi api;
    private final RouteResolver routes;
    private final PublicUrls urls;
    private final ObjectMapper mapper;
    private final JobLogAccessService logAccess;
    private final StepLogService logs;
    private final StateService state;
    private final StorageTypeService storage;

    // No caller-controlled paths, RSQL operators, relationship traversal or sort expressions.
    static String path(ReadDefinition read, Map<String,Object> args) {
        String path = read.path();
        for (var arg : args.entrySet()) {
            String placeholder = "{" + arg.getKey() + "}";
            if (path.contains(placeholder)) {
                String value = arg.getValue().toString();
                if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException();
                path = path.replace(placeholder, value);
            }
        }
        if (path.contains("{")) throw new IllegalArgumentException();
        return path;
    }

    static Map<String,List<String>> query(ReadDefinition read, Map<String,Object> args) {
        Map<String,List<String>> params = new LinkedHashMap<>();
        params.put("fields[" + read.type() + "]", List.of(String.join(",",read.fields())));
        if (read.collection()) {
            params.put("page[limit]", List.of(Integer.toString(bound(args,LIMIT,20,1,100))));
            params.put("page[offset]", List.of(Integer.toString(bound(args,"offset",0,0,100000))));
            params.put("sort", List.of(read.type().equals("job") ? "-id" : "id"));
            List<String> filters = new ArrayList<>();
            for (String name : read.filters()) {
                if (!args.containsKey(name)) continue;
                String text = args.get(name).toString();
                if (!text.matches("[\\p{L}\\p{N} ._:/-]{1,160}")) throw new IllegalArgumentException();
                filters.add(name + "=='" + text + "'");
            }
            if (!filters.isEmpty()) params.put("filter[" + read.type() + "]",List.of(String.join(";",filters)));
        }
        return params;
    }

    private static int bound(Map<String,Object> args, String name, int fallback, int min, int max) {
        int n = Integer.parseInt(args.getOrDefault(name, fallback).toString());
        if (n < min || n > max) throw new IllegalArgumentException();
        return n;
    }

    Object execute(ReadDefinition read, Map<String,Object> args, HttpServletRequest request) throws java.io.IOException {
        if (!(request.getUserPrincipal() instanceof Authentication auth) || !auth.isAuthenticated()) {
            throw new SecurityException();
        }
        if ("get_workspace_outputs".equals(read.name())) return outputs(auth,args,request);
        if ("get_step_log".equals(read.name())) return diagnostics(auth,args);
        String path = path(read,args);
        var params = query(read,args);
        var user = new HttpServletRequestUser(request);
        var response = fetch(path,params,user);
        int offset = 0;
        // Elide cannot push pagination down when a permission is evaluated per row.
        // Only retry that precise error. Apply the requested window AFTER Elide authorizes rows.
        if (read.collection() && response.getStatus() == 400 && ("Cannot paginate " + read.type()).equals(
                mapper.readTree(response.getBody()).at("/errors/0/detail").asText())) {
            params.remove("page[limit]");
            params.remove("page[offset]");
            response = fetch(path,params,user);
            offset = bound(args,"offset",0,0,100000);
        }
        log.debug("Elide MCP {} status {}",read.name(),response.getStatus());
        if (response.getStatus() != 200) throw new SecurityException();
        var data = mapper.readTree(response.getBody()).required("data");
        if (!read.collection()) return project(read,data);
        if (!data.isArray()) throw new IllegalStateException();
        int end = Math.min(data.size(),offset + bound(args,LIMIT,20,1,100));
        List<Object> rows = new ArrayList<>();
        for (int i = offset; i < end; i++) rows.add(project(read,data.get(i)));
        return Map.of("items",rows);
    }

    private com.yahoo.elide.ElideResponse<String> fetch(String path, Map<String,List<String>> params,
                                                        HttpServletRequestUser user) {
        var route = routes.resolve(JsonApi.MEDIA_TYPE, urls.apiBaseUrl() + "/api/v1",path,
            new HashMap<>(),new LinkedHashMap<>(params));
        return api.get(route,user,UUID.randomUUID());
    }

    static Map<String,Object> project(ReadDefinition read, JsonNode data) {
        if (!read.type().equals(data.path("type").asText())) throw new SecurityException();
        Map<String,Object> row = new LinkedHashMap<>();
        row.put("id",data.required("id").asText());
        for (var field : read.fields()) {
            JsonNode value = data.path("attributes").get(field);
            if (value != null && value.isValueNode()) row.put(field,scalar(value));
        }
        return row;
    }

    // Elide and the SDK use different Jackson versions. Pass plain Java values across that boundary.
    private static Object scalar(JsonNode value) {
        if (value.isNull()) return null;
        if (value.isNumber()) return value.numberValue();
        if (value.isBoolean()) return value.booleanValue();
        return value.asText();
    }

    private static String uuid(Map<String,Object> args, String key) {
        return UUID.fromString((String)args.get(key)).toString();
    }

    private Object outputs(Authentication auth, Map<String,Object> args, HttpServletRequest request) throws java.io.IOException {
        String org = uuid(args,"organizationId");
        String workspace = uuid(args,"workspaceId");
        if (!state.hasReadStatePermission(auth,org,workspace)) throw new SecurityException();
        var binding = fetch("/organization/" + org + "/workspace/" + workspace,
            Map.of("fields[workspace]", List.of("name")), new HttpServletRequestUser(request));
        if (binding.getStatus() != 200 || !workspace.equals(mapper.readTree(binding.getBody()).at("/data/id").asText()))
            throw new SecurityException();
        byte[] body = storage.getCurrentTerraformState(org,workspace);
        if (body == null || body.length > 16 * 1024 * 1024) throw new IllegalStateException();
        return approvedOutputs(mapper.readTree(body));
    }

    static Object approvedOutputs(JsonNode state) {
        JsonNode outputs = state.required("outputs");
        if (!outputs.isObject() || !state.path("version").isInt() || state.path("version").intValue() != 4)
            throw new IllegalArgumentException();
        Map<String,Object> safe = new TreeMap<>();
        outputs.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue().path("value");
            // Terraform and OpenTofu state v4 both encode false with json:"sensitive,omitempty".
            JsonNode sensitive = entry.getValue().path("sensitive");
            boolean publicValue = sensitive.isMissingNode() || (sensitive.isBoolean() && !sensitive.booleanValue());
            boolean valid = switch (entry.getValue().path("type").asText()) {
                case "string" -> value.isTextual();
                case "bool" -> value.isBoolean();
                case "number" -> value.isNumber();
                default -> false;
            };
            if (publicValue && valid && value.asText().length() <= 2048) {
                safe.put(entry.getKey(),scalar(value));
            }
        });
        return Map.of("outputs",safe);
    }

    private Object diagnostics(Authentication auth, Map<String,Object> args) throws java.io.IOException {
        String org = uuid(args,"organizationId");
        String job = Integer.toString(Integer.parseInt(args.get("jobId").toString()));
        String step = uuid(args,"stepId");
        if (logAccess.checkAccess(auth,org,job,step) != JobLogAccessService.LogAccessResult.ALLOWED) {
            throw new SecurityException();
        }
        var log = logs.resolve(org,job,step);
        if (!log.isExists()) return Map.of("available",false,"diagnostics",List.of());
        byte[] bytes = log.getBody();
        if (bytes == null) {
            try (var stream = logs.openStream(org,job,step,null,log.isIncomplete())) {
                bytes = stream.getContent().readNBytes(1024 * 1024);
            }
        }
        return Map.of("available",true,"diagnostics",summarize(new String(bytes, StandardCharsets.UTF_8),
            bound(args,LIMIT,20,1,50)));
    }

    // Free-form log lines can contain arbitrary credentials. Emit diagnostic categories and
    // resource addresses only, never provider messages, interpolated values or source excerpts.
    private static final Pattern ADDRESS = Pattern.compile("\\bwith ((?:module\\.\\w+\\.)*(?:data\\.)?[\\w-]+\\.[\\w-]+),");
    private static final Pattern REFRESH = Pattern.compile("^(data[.][a-zA-Z0-9_-]+[.][a-zA-Z0-9_-]+): Refreshing.*");
    static List<String> summarize(String log, int limit) {
        List<String> result = new ArrayList<>();
        for (var line : log.replaceAll("\\x1b\\[[0-9;]*m","").lines().toList()) {
            var match = ADDRESS.matcher(line);
            var refresh = REFRESH.matcher(line);
            if (refresh.matches() && refresh.group(1).length() <= 160) result.add("Reading " + refresh.group(1));
            else if (match.find() && match.group(1).length() <= 160) result.add("Resource: " + match.group(1));
            else if (line.contains("Error:")) {
                result.add(errorCategory(line));
            } else if (line.contains("Warning:")) result.add("Terraform warning (details withheld)");
            else if (line.contains("Apply complete!")) result.add("Apply complete");
            if (result.size() >= limit) break;
        }
        return result;
    }

    private static String errorCategory(String line) {
        String msg = line.toLowerCase(Locale.ROOT);
        if (msg.contains("no matching") || msg.contains("not found")) return "No matching resource found";
        if (msg.contains("accessdenied") || msg.contains("access denied")) return "Access denied";
        if (msg.contains("timeout")) return "Operation timed out";
        return "Terraform error (details withheld)";
    }
}
