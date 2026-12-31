# Read-only MCP for Terrakube

The optional Streamable HTTP servlet at `/mcp` serves the signed-in user's Elide resources. It uses the Java SDK's stateless transport with an `initialize` handshake. Codex CLI 0.179.0 requested protocol revision 2025-06-18. No model or model credentials run inside Terrakube.

## Enable on a dedicated API hostname

1. Register `https://<api-host>/mcp-oauth/callback` on the existing public OIDC client used by the broker. Keep its other redirects. Require TLS and ensure the API, client and browser trust the CA. The provider must return email, subject and groups. Refresh requires offline access and a fresh ID token when renewing the grant.
2. Create a separate Kubernetes Secret containing a single-line standard base64 value for at least 32 random bytes. Use the same Secret on every API replica. For example, in the intended namespace run the following once.

```sh
openssl rand -base64 32 | tr -d '\n' | kubectl create secret generic terrakube-mcp --from-file=McpSecret=/dev/stdin
```

3. Set the chart values below. Outside Helm, set `McpEnabled=true` and inject `McpSecret` from a secret manager. The default is disabled. Leave the Terraform CLI login flag unchanged.

```yaml
api:
  mcp:
    enabled: true
    existingSecret: terrakube-mcp
```

   Docker Compose reads `MCP_ENABLED`, `MCP_SECRET` and optional `MCP_METADATA_URLS` from the environment. Use a dedicated random base64 key of at least 32 bytes. The bundled Dex configurations include the localhost callbacks. Adjust the redirect URI when using a custom domain.

4. Route `/mcp`, `/mcp-oauth/*`, `/.well-known/oauth-protected-resource/mcp` and `/.well-known/oauth-authorization-server/mcp` to the API. Preserve Host and Authorization. Restrict public registration and authorization request rates and body sizes at ingress. Keep OAuth callback query strings and authorization headers out of access logs.
5. Add the server and complete browser consent. A custom Origin is rejected. Use the native client. For a local CA use Codex's CA configuration, never disable verification.

```sh
codex mcp add terrakube --url https://<api-host>/mcp
codex mcp login terrakube
```

Check `/mcp` in Codex. Use `codex mcp logout terrakube` to remove local credentials. To invalidate a session on the server, POST its access or refresh token as the form parameter `token` to `/mcp-oauth/revoke` over TLS. Disable MCP and roll out all API replicas to remove these endpoints. Replacing the dedicated key invalidates existing grants and registrations. Schedule a coordinated restart and have clients register again.

## When the grant store is unavailable

A temporary grant-store failure returns HTTP 503 on affected OAuth requests. If the API cannot verify a session, `/mcp` returns 503 without a bearer challenge and no tool runs. Missing, invalid or revoked credentials still return 401 on `/mcp`.

If revocation returns 503, assume the token is still valid and retry revocation after recovery, as described in [RFC 7009](https://www.rfc-editor.org/rfc/rfc7009.html#section-2.2.1). A successful revocation and an unknown or already revoked token return 200. A missing token parameter returns 400.

An interrupted login or refresh may already have consumed a single-use credential. Start a new login if the flow cannot continue. Replaying a used refresh token revokes the session.

## Grant protection and preview upgrades

Each API replica uses HKDF-SHA256 with separate versioned purpose labels to derive an AES-256-GCM grant key and an HS256 signing key from the same dedicated `McpSecret`. Grant encryption uses a fresh 96-bit IV per write and a 128-bit authentication tag. The API shares the AES-GCM implementation with Terrakube's internal encryption service. MCP never uses the internal token or the legacy Base36 decoder. Rotating the root secret rotates both keys together.

Before upgrading a preview installation, disable MCP across all replicas or stop the old API writers. Wait for the rollout to finish before deploying the new version. A one-time Liquibase change removes pre-v2 rows from `mcp_grant`, including client registrations, pending authorizations, sessions and refresh grants. Other Terrakube credentials are unaffected. After all replicas run the same version, enable MCP, register clients again and sign in. For Codex, run `codex mcp logout terrakube` followed by `codex mcp login terrakube`.

For rollback, disable MCP first and keep it disabled on the previous preview build. Rolling back the application cannot restore cleared grants. Return to the current version on all replicas before reconnecting clients.

## Single domain

Use the same enablement and key settings as above. Set `TerrakubePublicUrl` to the shared HTTPS origin and leave `TerrakubeHostname` unset. Register `https://<host>/api/mcp-oauth/callback` on the broker's Dex client. Route these paths to the API without rewriting them.

| Purpose | Public path |
|---|---|
| Streamable HTTP, resource and issuer | `/api/mcp` |
| Registration, consent, callback, token and revocation | `/api/mcp-oauth/*` |
| Protected resource metadata | `/.well-known/oauth-protected-resource/api/mcp` |
| Authorization server metadata | `/.well-known/oauth-authorization-server/api/mcp` |

The [shared route table](../single-domain/route-table.yaml) covers the API prefix and both exact discovery routes. Check that the deployed chart or proxy includes them. An unauthenticated POST to `/api/mcp` should return 401 and advertise the protected resource metadata URL. Both discovery URLs should return JSON. A UI page usually means the proxy is missing an exact route.

```sh
codex mcp add terrakube-single --url https://<host>/api/mcp
codex mcp login terrakube-single
```

Ask Codex to list organizations using only `terrakube-single`. Check that the response matches the signed-in account.

## Local devcontainer

The VS Code development setup rebuilds `.envApi` before each compound launch. To enable MCP across restarts, create a private `.envMcp` in the repository root inside the devcontainer. Run this once. The command refuses to overwrite an existing file.

```sh
(umask 077 && set -C && key=$(openssl rand -base64 32) && printf 'McpEnabled=true\nMcpSecret=%s\n' "$key" > .envMcp)
```

The setup script copies only `McpEnabled`, `McpSecret` and optional `McpMetadataUrls` into the API environment. Both files are ignored by Git. Launch **Terrakube Postgresql**. If Dex was already running before the callback was added, restart it with the updated configuration in `scripts/setup/devcontainer`. For the default split-domain setup, run on the host with the development CA trusted.

```sh
codex mcp add terrakube-dev --url https://terrakube-api.localhost/mcp
codex mcp login terrakube-dev
```

To disable local MCP, set `McpEnabled=false` in `.envMcp` and relaunch the compound.

## Access and storage

Dynamic registration accepts exact HTTPS or HTTP loopback redirect URIs without query strings or fragments. Clients are unverified. Check the destination before granting access. The API limits registrations and login starts per replica and expires registrations after 30 days. Optional `api.mcp.metadataUrls` (`McpMetadataUrls`) is a comma-separated list of trusted public HTTPS client metadata document URLs. Fetches occur at startup. Allow only operator-vetted sites with controlled DNS and restrict outbound network access. A fetch failure stops startup.

The broker uses PKCE S256, browser-bound login, explicit consent and single-use codes. MCP tokens have a separate key, issuer and audience and authorize only `mcp:read`. Each request checks the session. Access tokens last up to ten minutes. Refresh rotates the grant, obtains current IdP claims and stops after eight hours. Reusing a consumed refresh token revokes the session. The database holds grant hashes, encrypted payloads (including upstream refresh credentials when provided) and expiry times. Never share CLI tokens, PATs or the seed operator's login with Codex.

Lists default to 20 items and accept up to 100 and an offset up to 100000. Filters are exact matches on approved fields. When Elide rejects explicit pagination for per-row permissions, MCP follows successive batches by ID under the same permissions and filters. Deep offsets can require several reads. Jobs are ordered by descending ID and other collections by ascending ID. Results over 64 KiB fail. Variable values and credential material are excluded from projections. Names and descriptions can contain user-authored text. Treat it as untrusted and keep secrets out of these fields.

`get_step_log` returns diagnostic categories and resource addresses from stored step output. Free-form log lines are withheld. `get_workspace_outputs` checks state access and organization membership and returns only non-sensitive scalar outputs in version 4 state. Terraform and OpenTofu omit a false sensitivity flag. Mark confidential outputs sensitive. Complex outputs and unknown types are withheld. MCP reads at most 16 MiB plus one detection byte and rejects oversized state before parsing.

## Regenerate the catalog

The API export drives both UI types and MCP. From the repository root, run the following in order. The first command needs Docker for PostgreSQL.

```sh
mvn -pl api -am test -Dtest=ResourceModelExportTest -Dapi.model.update=true -Dsurefire.failIfNoSpecifiedTests=false
mvn -pl api -am test -Dtest=McpDefinitionExportTest -Dmcp.update=true -Dsurefire.failIfNoSpecifiedTests=false
(cd ui && yarn api-types:generate && yarn api-types:test)
```

Review `api/src/test/java/io/terrakube/api/schema/ReadCatalog.java` for the approved paths, fields and filters. The current catalog covers 48 of 50 types. It excludes the GitHub app token resource because it issues credentials and `module_share` because it names consuming organisations. There are 94 generated reads and two custom tools. Check new resources for read side effects and sensitive fields before adding them. A new field stays hidden unless selected. Run the export tests without update flags to verify committed files.

## One end-to-end Codex scenario

Use an isolated Minikube profile, test LDAP users and an internal AWS emulator. In a disposable copy of [the demo](https://github.com/terrakube-io/terrakube-aws-emulator-demo), configure only the emulator endpoints and test credentials. Use `./demo.sh init --profile minimal` with the demo hostnames, or seed only the two scenarios below with the Minikube fixture pattern. The demo's registry address is hardcoded. For an isolated cluster with different hostnames, copy only Terraform files into a disposable Git repository, use the local S3 module and separately register its `s3-bucket/1.0.0` tag. Target the cluster-local emulator for EC2, STS and S3.

As a fixture operator in `simple-aws-emulator`, trigger Plan and Apply for `08-chaos-plan-fail` and `12-drift-manual-remediate` (folder `workspaces/11-drift-s3-app`, bucket_name `terrakube-drift-manual-demo`). Wait for terminal states. Record the job and step IDs, output, module version, job counts and state histories through the native API. Sign into MCP separately. Ask Codex the following question.

> Use only Terrakube MCP. In simple-aws-emulator, explain the latest failure in 08-chaos-plan-fail. Give the job ID, step and resource. Report the bucket_id output of 12-drift-manual-remediate and look up the available s3-bucket version in the private registry.

Compare the tool results with the fixture. Expect a failed Plan lookup for `data.aws_vpc.missing`, bucket `terrakube-drift-manual-demo` and module version `1.0.0`. Compare job counts and state histories before and after. No new jobs or state versions should appear. Revoke temporary test access when finished.
