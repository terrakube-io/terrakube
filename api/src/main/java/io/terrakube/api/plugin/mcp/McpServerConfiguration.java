package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "io.terrakube.mcp.enabled", havingValue = "true")
@lombok.extern.slf4j.Slf4j
class McpServerConfiguration {
    private static final String ORGANIZATION_ID = "organizationId";

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpServlet() {
        var servlet = HttpServletStatelessServerTransport.builder().messageEndpoint("/mcp")
            .maxRequestSize(65536)
            .contextExtractor(request -> McpTransportContext.create(Map.of("request", request))).build();
        return new ServletRegistrationBean<>(servlet, "/mcp");
    }

    @Bean
    McpStatelessSyncServer terrakubeMcp(ServletRegistrationBean<HttpServletStatelessServerTransport> mcpServlet,
                                      ObjectMapper mapper, McpReads reads) throws IOException {
        List<ReadDefinition> catalog = new ArrayList<>();
        try (var in = new ClassPathResource("mcp/mcp-tools.json").getInputStream()) {
            catalog.addAll(Arrays.asList(mapper.readValue(in, ReadDefinition[].class)));
        }
        var uuid = Map.of("type","string","format","uuid");
        catalog.add(custom("get_step_log","Read bounded, sanitized diagnostic summaries from one job step.",
            Map.of(ORGANIZATION_ID,uuid,"jobId",Map.of("type","integer"),"stepId",uuid,
                "limit",Map.of("type","integer","minimum",1,"maximum",50)),
            List.of(ORGANIZATION_ID,"jobId","stepId")));
        catalog.add(custom("get_workspace_outputs","Read non-sensitive scalar Terraform state outputs.",
            Map.of(ORGANIZATION_ID,uuid,"workspaceId",uuid),List.of(ORGANIZATION_ID,"workspaceId")));
        var tools = catalog.stream().map(read -> {
            var tool = Tool.builder(read.name(),read.input()).description(read.description())
                .outputSchema(read.output()).annotations(new ToolAnnotations(null,true,false,true,false,null)).build();
            return new SyncToolSpecification(tool, (ctx,request) -> {
                try {
                    var result = reads.execute(read, request.arguments() == null ? Map.of() : request.arguments(),
                        (HttpServletRequest) ctx.get("request"));
                    String json = mapper.writeValueAsString(result);
                    if (json.getBytes(StandardCharsets.UTF_8).length > 65536) {
                        return CallToolResult.builder().isError(true).addTextContent("Result exceeds 64 KiB. Reduce the limit.").build();
                    }
                    return CallToolResult.builder().structuredContent(result).addTextContent(json).build();
                } catch (McpReads.PaginationException _) {
                    return CallToolResult.builder().isError(true).addTextContent("Unable to continue pagination safely.").build();
                } catch (McpReads.StateTooLargeException _) {
                    return CallToolResult.builder().isError(true).addTextContent("Terraform state exceeds 16 MiB.").build();
                } catch (Exception ignored) {
                    log.debug("MCP {} rejected: {}", read.name(), ignored.getClass().getSimpleName());
                    // Elide exceptions may contain request arguments and storage locations.
                    return CallToolResult.builder().isError(true).addTextContent("Read unavailable or not permitted.").build();
                }
            });
        }).toList();
        return McpServer.sync(mcpServlet.getServlet()).serverInfo("terrakube","1.0")
            .validateToolInputs(true).immediateExecution(true).tools(tools).build();
    }

    private ReadDefinition custom(String name, String description, Map<String,Object> properties, List<String> required) {
        return new ReadDefinition(name,description,"","",List.of(),List.of(),false,
            Map.of("type","object","properties",properties,"required",required,"additionalProperties",false),
            Map.of("type","object"));
    }
}
