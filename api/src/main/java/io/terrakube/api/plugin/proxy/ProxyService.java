package io.terrakube.api.plugin.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Variable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ProxyService {

    private static final Pattern VAR_PATTERN = Pattern.compile("\\{\\{var\\.(\\w+)\\}\\}");

    private final ProxyRequestLimiter limiter;
    private final ProxyTransport transport;
    private final TransactionTemplate variableRead;
    private final ObjectMapper objectMapper;
    private final WorkspaceRepository workspaceRepository;
    private final ProxyAccessService accessService;
    private final VariableRepository variableRepository;
    private final GlobalVarRepository globalVarRepository;
    private final DestinationUrlValidator destinationUrlValidator;

    public record ResolvedVar(String value, boolean sensitive) {
        public ResolvedVar {
            // Keep the marker for precedence, but never retain a secret for substitution.
            if (sensitive) {
                value = null;
            }
        }
    }

    private static final class SensitiveVariableException extends IllegalArgumentException {
        SensitiveVariableException() {
            super("Sensitive variable substitution is strictly forbidden in proxy requests");
        }
    }

    public ProxyService(
            WorkspaceRepository workspaceRepository,
            ProxyAccessService accessService,
            VariableRepository variableRepository,
            GlobalVarRepository globalVarRepository,
            DestinationUrlValidator destinationUrlValidator,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactions,
            ProxyTransport transport,
            ProxyRequestLimiter limiter) {
        this.limiter = limiter;
        this.transport = transport;
        this.variableRead = new TransactionTemplate(transactions);
        this.variableRead.setReadOnly(true);
        this.workspaceRepository = workspaceRepository;
        this.accessService = accessService;
        this.variableRepository = variableRepository;
        this.globalVarRepository = globalVarRepository;
        this.destinationUrlValidator = destinationUrlValidator;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ResponseEntity<String> proxyRequest(RequestEntity<String> requestEntity, String targetUrl, String proxyHeadersJson, UUID workspaceId) {
        return limiter.execute(workspaceId, () -> forward(requestEntity, targetUrl, proxyHeadersJson, workspaceId));
    }

    private ResponseEntity<String> forward(RequestEntity<String> requestEntity, String targetUrl,
            String proxyHeadersJson, UUID workspaceId) {
        HttpMethod method = requestEntity.getMethod();
        HttpHeaders headers = new HttpHeaders();

        // 1. Fetch workspace variables into request-scoped map
        Map<String, ResolvedVar> vars = variableRead.execute(status -> fetchWorkspaceVars(workspaceId));

        // 2. Interpolate targetUrl allowing ONLY non-sensitive variables
        try {
            targetUrl = replaceVarsInUrl(targetUrl, vars);
        } catch (SensitiveVariableException e) {
            return blockedVariable(workspaceId, "URL", e);
        }

        // 3. Validate target URL against SSRF
        try {
            destinationUrlValidator.validate("proxy", targetUrl);
        } catch (Exception e) {
            log.warn("Blocked proxy destination for workspace {}", workspaceId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Target URL destination is not allowed");
        }

        // 4. Add custom headers
        if (proxyHeadersJson != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, String> customHeaders = objectMapper.readValue(proxyHeadersJson, Map.class);
                customHeaders.forEach((key, value) -> headers.set(key, replaceVars(value, vars)));
            } catch (SensitiveVariableException e) {
                return blockedVariable(workspaceId, "headers", e);
            } catch (Exception e) {
                log.warn("Invalid proxy headers for workspace {}", workspaceId);
                return ResponseEntity.badRequest().body("Invalid proxyheaders format");
            }
        }

        // 5. Interpolate body
        String body = requestEntity.getBody();
        if (body != null) {
            try {
                String decodedBody = URLDecoder.decode(body, StandardCharsets.UTF_8);
                JsonNode jsonNode = objectMapper.readTree(decodedBody);
                JsonNode proxyBodyNode = jsonNode.get("proxyBody");
                if (proxyBodyNode != null) {
                    body = replaceVars(proxyBodyNode.asText(), vars);
                }
            } catch (SensitiveVariableException e) {
                return blockedVariable(workspaceId, "body", e);
            } catch (Exception e) {
                log.warn("Could not parse proxy body for workspace {}", workspaceId);
            }
        }

        try {
            return transport.forward(method, targetUrl, headers, body);
        } catch (Exception e) {
            log.warn("Proxy forwarding failed: {}", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Error forwarding request");
        }
    }

    private ResponseEntity<String> blockedVariable(UUID workspaceId, String location, SensitiveVariableException error) {
        log.warn("Blocked sensitive variable reference in proxy {} for workspace {}", location, workspaceId);
        return ResponseEntity.badRequest().body(error.getMessage());
    }

    public Map<String, ResolvedVar> fetchWorkspaceVars(UUID workspaceId) {
        Map<String, ResolvedVar> vars = new HashMap<>();
        Workspace workspace = workspaceRepository.findById(workspaceId).orElseThrow(() -> new IllegalArgumentException("Invalid workspace ID"));
        Organization organization = workspace.getOrganization();

        var caller = SecurityContextHolder.getContext().getAuthentication();
        if (accessService.canReadGlobalVariables(caller, organization)) {
            for (Globalvar global : globalVarRepository.findByOrganization(organization)) {
                vars.put(global.getKey(), new ResolvedVar(global.getValue(), global.isSensitive()));
            }
        }

        List<Variable> variables = variableRepository.findByWorkspace(workspace).orElse(new ArrayList<>());
        variables.forEach(variable -> vars.put(variable.getKey(), new ResolvedVar(variable.getValue(), variable.isSensitive())));
        return Collections.unmodifiableMap(vars);
    }

    public String replaceVarsInUrl(String input, Map<String, ResolvedVar> vars) {
        return interpolate(input, vars, true);
    }

    public String replaceVars(String input, Map<String, ResolvedVar> vars) {
        return interpolate(input, vars, false);
    }

    private String interpolate(String input, Map<String, ResolvedVar> vars, boolean inUrl) {
        if (input == null) {
            return null;
        }

        Matcher matcher = VAR_PATTERN.matcher(input);
        StringBuilder buffer = new StringBuilder();

        while (matcher.find()) {
            String key = matcher.group(1);
            ResolvedVar var = vars.get(key);
            if (var != null && var.sensitive()) {
                throw new SensitiveVariableException();
            }
            String replacement = matcher.group(0);
            if (var != null) {
                replacement = Objects.requireNonNullElse(var.value(), inUrl ? "" : replacement);
            }
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }
}
