# Contract: Publish API (`api` service)

New controller root `/provider/v1`. It must be added to `docs/single-domain/route-table.yaml`; `RouteTableDriftTests` fails otherwise.

## Common rules

- **Authentication**: `Authorization: Bearer <token>`. Accepted: a UI session token, a personal access token, a team token, a federated token.
- **Authorization**: the caller must have "manage providers" (`RbacService.canManageProvider`) on a team of the organization in the path. Every internal token (workspace executor, executor service, registry service, unknown internal) is refused with `403`. Without a bearer token the API's security chain refuses the request before the controller (`403`); an expired or invalid token is `401`. Nothing is read from the body before this check passes.
- **Path values**: `{organization}` is the organization name. `{provider}` is the provider name. `{version}` is a semantic version without a leading `v`. `{filename}` must be a standard release name for this provider and version, and for a package its `os` and `arch` must be known values. Values that fail validation return `400` before any lookup and before the body is read.
- **Target**: an organization that does not exist is refused like one the caller may not publish to (`403 forbidden`), so the endpoint does not reveal which organizations exist. The provider must exist (`404 provider_not_found`) and have `hosted = true` (`409 provider_not_hosted`).
- **Body**: the raw file. `Content-Length` is checked against the limit before reading, and the stream is cut at the limit.
- **Errors**: JSON, in the shape the UI already reads.

```json
{ "errors": [ { "status": "422", "code": "checksum_mismatch",
  "detail": "terraform-provider-internal_1.0.0_linux_amd64.zip: SHA-256 is 9f2c…, but SHA256SUMS lists 41ab….",
  "meta": { "file": "terraform-provider-internal_1.0.0_linux_amd64.zip" } } ] }
```

## `PUT /provider/v1/organization/{organization}/provider/{provider}/version/{version}/file/{filename}`

Uploads one release file. `{filename}` decides the role:

| `{filename}` | Role | Limit |
|---|---|---|
| `terraform-provider-{provider}_{version}_SHA256SUMS` | checksums file | `max-checksums-size-bytes` |
| `terraform-provider-{provider}_{version}_SHA256SUMS.sig` | binary detached signature | 64 KiB |
| `terraform-provider-{provider}_{version}_manifest.json` | protocol versions | 64 KiB |
| `terraform-provider-{provider}_{version}_{os}_{arch}.zip` | platform package | `max-package-size-bytes` |

Any other name returns `400` with code `unexpected_file_name` and the expected pattern.

### Behavior

The files of a version are uploaded in this order: checksums file, signature, then manifest and packages in any order.

1. **Checksums file**: creates the version as a draft if it does not exist. The first checksums file a version receives is kept. An identical upload returns `200`. A different one returns `409 version_exists`; this is what the second of two pipelines publishing the same version receives. A version with status `removed` refuses every upload (`409 version_removed`).
2. **Signature**: requires the checksums file (`409 checksums_required` otherwise). It is verified on arrival against the stored checksums file and the organization's signing keys. On success the version becomes verified, refers to the key, and both files are written to storage. On failure the signature is refused and nothing is stored, so a correct one can be uploaded. After verification an identical upload returns `200`, a different one `409 version_exists`.
3. **Manifest**: requires a verified version. Must match its entry in the checksums file. Sets the version's `protocols` from `metadata.protocol_versions`.
4. **Platform package**: requires a verified version. Checks, in order: an entry exists in the checksums file; the SHA-256 of the body equals the entry; the body is a zip archive that contains a file whose name starts with `terraform-provider-{provider}`. Then the file is written to storage and the platform row is created. If the platform is already published, with a row that matches the entry and an object that exists, the response is `200` and nothing changes; otherwise the object and row are written again.

A checksums file uploaded by mistake is corrected by deleting the draft version and starting again.

### Responses

| Status | Code | When |
|---|---|---|
| `201` | | The file was accepted. |
| `200` | | The same file was already accepted. Nothing changed. |
| `400` | `invalid_name`, `invalid_version`, `unknown_platform`, `unexpected_file_name` | A path value is not valid. |
| `400` | `incomplete_upload` | The body ended before `Content-Length` bytes arrived. Nothing was stored. |
| `401` / `403` | `forbidden` | See Common rules. |
| `404` | `provider_not_found` | The organization has no provider with this name. |
| `409` | `provider_not_hosted`, `version_removed`, `version_exists`, `checksums_required` | `version_exists`: the version already has a different checksums file or signature. `checksums_required`: a signature arrived before the checksums file, or a package or manifest before the signature was verified. |
| `413` | `file_too_large` | The detail states the limit. |
| `422` | `checksum_mismatch`, `not_in_checksums`, `invalid_checksums_file`, `signature_invalid`, `signature_armored`, `signing_key_unknown`, `not_a_provider_package`, `invalid_manifest` | `signing_key_unknown` names the key id the signature was made with. |
| `503` | `storage_unavailable` | With `Retry-After`. Nothing is recorded. |

Success body:

```json
{ "data": { "provider": "internal", "version": "1.0.0", "file": "terraform-provider-internal_1.0.0_linux_amd64.zip",
  "role": "package", "os": "linux", "arch": "amd64", "sizeBytes": 18234511, "result": "published",
  "versionState": "published", "warnings": [] } }
```

`result` is `stored` (checksums file), `verified` (signature), `published` (manifest, package), or `unchanged`. `versionState` is `draft`, `verified`, or `published`. `warnings` carries, for example, "The signing key expired on 2026-03-01." or "Consumers see new versions within 60 seconds."

## `PUT /provider/v1/organization/{organization}/provider/{provider}/version/{version}/documentation`

Uploads or replaces the documentation set of a version. Body: a zip archive of the documentation directory (`Content-Type: application/zip`).

- The version must exist and must not be `removed`. It need not be verified.
- Accepted entries: `index.md`, and `*.md` under `resources/`, `data-sources/`, `functions/`, `guides/`, `ephemeral-resources/`, `actions/`, `list-resources/`. One leading directory (`docs/`) is ignored. Legacy `r/`, `d/`, `.html.md`, and `.html.markdown` are mapped to the current kinds.
- Directory entries are ignored. Every other file is skipped and listed in `skipped`. A page that is too large, is not UTF-8 text, or has unreadable frontmatter is skipped with a reason.
- The whole set replaces the previous one in one transaction.

| Status | Code | When |
|---|---|---|
| `201` / `200` | | Created / replaced. |
| `404` | | Unknown organization, provider, or version. |
| `409` | `provider_not_hosted`, `version_removed` | |
| `413` | `documentation_too_large` | Archive, uncompressed total, or entry count over the limit. The detail states the limit. |
| `422` | `not_a_zip_archive`, `no_documentation_pages` | No accepted page was found. |

```json
{ "data": { "provider": "internal", "version": "1.0.0", "pageCount": 7, "totalBytes": 48211,
  "skipped": [ { "file": "resources/big.md", "reason": "Page is 1.4 MiB; the limit is 1 MiB." },
               { "file": "images/diagram.png", "reason": "Not a documentation page." } ] } }
```

## Pipeline usage (reference)

```bash
BASE="https://terrakube-api.example.com/provider/v1/organization/acme/provider/internal/version/1.1.0"
for f in dist/*_SHA256SUMS dist/*_SHA256SUMS.sig dist/*_manifest.json dist/*.zip; do
  curl --fail-with-body -sS -T "$f" -H "Authorization: Bearer $TERRAKUBE_TOKEN" "$BASE/file/$(basename "$f")"
done
(cd docs && zip -qr ../docs.zip .) && curl --fail-with-body -sS -T docs.zip \
  -H "Authorization: Bearer $TERRAKUBE_TOKEN" -H "Content-Type: application/zip" "$BASE/documentation"
```

Running the loop again after an interruption completes the release: finished files return `200`.
