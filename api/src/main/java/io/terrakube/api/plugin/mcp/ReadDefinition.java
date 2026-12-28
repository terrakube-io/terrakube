package io.terrakube.api.plugin.mcp;

import java.util.List;
import java.util.Map;

/** Generated at build time. Only the two schemas and description cross the MCP boundary. */
public record ReadDefinition(String name, String description, String path, String type,
                             List<String> fields, List<String> filters, boolean collection,
                             Map<String, Object> input, Map<String, Object> output) {}
