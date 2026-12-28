package io.terrakube.api;

import org.springframework.test.context.TestPropertySource;

/** Run the entire broker and servlet flow through the canonical /api forward. */
@TestPropertySource(properties = {
    "io.terrakube.public-url=https://localhost:8080",
    "io.terrakube.hostname="
})
class McpSingleDomainIntegrationTest extends McpIntegrationTest {
    @Override
    String prefix() {
        return "/api";
    }
}
