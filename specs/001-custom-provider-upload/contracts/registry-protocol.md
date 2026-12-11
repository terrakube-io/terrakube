# Contract: Registry protocol for hosted providers (`registry` service)

The two existing endpoints keep their paths, authorization, and behavior for providers that are not hosted. This file states what changes for a provider with `hosted = true`, and the one new endpoint.

The registry reads `hosted`, `verified`, the ids, and the signing key through a Feign client of its own (`RegistryProviderClient`), because the response classes of the shared client library do not carry these fields.

## `GET /terraform/providers/v1/{organization}/{provider}/versions` (existing)

- A version is listed only if it is `verified`, has at least one platform, and its status is not `removed`.
- `platforms` lists the platforms that are published.
- `warnings` for deprecated versions is unchanged.

## `GET /terraform/providers/v1/{organization}/{provider}/{version}/download/{os}/{arch}` (existing)

Authorization is unchanged: a token of a member of the organization, or the token of a run of that organization. For a hosted provider the response is built by the registry, not copied from the row:

```json
{
  "protocols": ["6.0"],
  "os": "linux",
  "arch": "amd64",
  "filename": "terraform-provider-internal_1.0.0_linux_amd64.zip",
  "download_url": "../../../../../files/{organizationId}/{providerId}/{versionId}/terraform-provider-internal_1.0.0_linux_amd64.zip?ticket=1765400000.9a1f…",
  "shasums_url": "../../../../../files/{organizationId}/{providerId}/{versionId}/terraform-provider-internal_1.0.0_SHA256SUMS?ticket=1765400000.77c2…",
  "shasums_signature_url": "../../../../../files/{organizationId}/{providerId}/{versionId}/terraform-provider-internal_1.0.0_SHA256SUMS.sig?ticket=1765400000.e04b…",
  "shasum": "41ab…",
  "signing_keys": { "gpg_public_keys": [ { "key_id": "51852D87348FFC4C", "ascii_armor": "-----BEGIN PGP PUBLIC KEY BLOCK-----…" } ] }
}
```

- The three URLs are relative to this response and resolve to the file endpoint below (`/terraform/providers/v1/files/...`). The ids are those of the organization, provider, and version rows.
- `signing_keys` comes from the signing key the version refers to.
- The response is sent with `Cache-Control: no-store`, because it carries tickets. Tickets are created per request, after the cached lookup.
- `404` when the version is not listed or the platform is not published.

## `GET /terraform/providers/v1/files/{organizationId}/{providerId}/{versionId}/{filename}` (new)

Serves one stored file of a hosted provider version. The path is the storage key `providers/{organizationId}/{providerId}/{versionId}/{filename}`.

- **Security chain**: `permitAll` for `GET` on this pattern, because the CLIs send no credentials here.
- **Authorization**: `?ticket=` is required. It must be valid for exactly this path and not expired. A missing, malformed, expired, or foreign ticket is `403`. A bearer token is neither needed nor used.
- **Stateless**: the endpoint validates the path values and the ticket and then reads storage. It makes no call to the API and no other lookup. Without a valid ticket it does not touch storage.
- **Ticket**: `"{exp}.{hex(HMAC-SHA256(path + "/" + exp))}"` with `path = "provider-file/{organizationId}/{providerId}/{versionId}/{filename}"`, keyed with the internal secret, lifetime `io.terrakube.registry.ticket-ttl-seconds` (300 s). Compared in constant time. The service refuses to issue or accept tickets when the internal secret is blank.
- **Path values**: the three ids must be UUIDs. `{filename}` must match the pattern of a standard release file name (package, checksums file, or signature). Anything else is `404` before the ticket is checked.
- **Response**: `302` to a presigned storage URL when presigned redirects are enabled; otherwise `200` with the object streamed. `Cache-Control: no-store`. Response buffering by the ETag filter is turned off for this endpoint. A missing object is `404`.
- **Errors**: `503` with `Retry-After` when storage is unavailable (existing handler).
- **After a version is removed or deleted**: the `download` endpoint stops issuing tickets once its 60 s cache has expired. A ticket issued before that works until it expires or until the stored files are deleted, whichever comes first. The file can therefore be fetched for at most about 6 minutes after the change.

## Not changed

- `/.well-known/terraform.json` and service discovery.
- The provider network mirror. It does not serve hosted providers.
- The 60 s provider caches. A newly published version, a new platform, and a deletion reach consumers within that time.
