---
name: terrakube-mcp
description: Extend or debug Terrakube's read-only Java MCP server, Elide tool generation, field projections, OAuth broker and Codex integration. Use for MCP development and regression testing. For ordinary infrastructure queries use the configured Terrakube tools directly.
---

# Terrakube MCP development

Start in the Terrakube repository root. Read [the operator guide](../../../docs/ops/mcp.md) for enablement, regeneration commands and the Codex acceptance scenario.

## Trace the change

- For Elide entities, inspect the exported type, relationship aliases, cardinality and attribute flags in `ui/src/domain/generated/resource-model.json`. The Java exporter and MCP generator live under `api/src/test/java/io/terrakube/api/schema`. The UI's TypeScript field definitions and MCP are independent consumers of this model. Check both when changing the exporter.
- For a generated read, edit `ReadCatalog`. Start the path at an Elide root and follow relationship aliases. For example, `workspace/job` uses the workspace ID. Select the minimum scalar attributes and add exact filters only for reviewed fields. Check the entity's read permissions and read hooks. Explicitly exclude a type with a reason if reading it issues credentials or has another side effect.
- For custom reads, follow the registrations in `McpServerConfiguration` and handlers in `McpReads` under `api/src/main/java/io/terrakube/api/plugin/mcp`. Verify permissions and parent ownership before storage access. Keep logs summarized and restrict state output to approved non-sensitive scalars.
- Keep the caller's authenticated principal through the Elide GET. Do not accept caller-provided paths, arbitrary filters, credentials or identity claims. Keep both sparse field selection and response projection. A new API field must stay hidden until reviewed. Check denied and cross-organization reads as well as the happy path.

## Check authentication and local setup

Trace discovery and the bearer challenge in `McpSecurity`, client registration in `McpClients`, browser consent and PKCE in `McpOAuthController`, and session rotation in `McpGrants`. The shared `DexExchangeClient` also serves Terraform CLI login. Preserve separation of credentials and callback URLs. Test both brokers after shared changes.

Keep `application.properties` and `application-demo.properties` aligned. For devcontainer redirects change both the Dex template and the generated example under `scripts/{template,setup}/devcontainer`. Check the configured public API URL including any path prefix. Keep keys, consent URLs, tokens and raw traces out of commits.

For single-domain changes, keep `/api/mcp` and `/api/mcp-oauth/*` behind the canonical forward. OAuth discovery inserts the well-known prefix **before** the full resource path. Keep both exact paths in `docs/single-domain/route-table.yaml`, the Helm chart copy, and both Traefik rules. Run `python3 scripts/check-route-table.py` and verify discovery through ingress as well as the servlet.

## Verify

Regenerate the shared JSON first when the schema changed. Then regenerate both consumers following the operator guide. Inspect the diff for tool renames, added fields, newly permitted filters and accidental schema changes. Run the following without update flags to detect stale artifacts.

```sh
mvn -pl api -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=Mcp*Test,RouteTableDriftTests,ResourceModel*Test,*Login*Test,DexExchangeClientTest,OAuthBrokerPrefixTest,RemoteStateScopeTest'
(cd ui && yarn api-types:test)
```

Use Docker for the PostgreSQL export test. Exercise disabled endpoints, invalid input, allowed and denied users, and omitted sensitive fields. When testing with Codex, use a dedicated server name for a second environment. Confirm the tool responses against the fixture and compare job counts and state history before and after. Distinguish unavailable reads from empty collections.
