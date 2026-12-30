# Publishing custom providers

An organization can publish providers it built itself to Terrakube's private provider registry. Terrakube stores the release files, checks them, and serves them to Terraform and OpenTofu. No file hosting outside Terrakube is needed.

A provider published this way is a *custom provider* (`hosted = true` in the API). For providers from the public Terraform Registry, see [Refreshing imported providers](#refreshing-imported-providers).

## How it works

1. A manager registers the organization's public signing key, once.
2. A manager creates the custom provider, once.
3. For each release, a publisher uploads the files that release tooling produced: the checksums file, its signature, optionally the manifest, and one package per platform.
4. Terrakube stores the checksums file as a draft. It verifies the signature with a registered key before accepting packages and checks each package against its signed SHA-256.
5. Terraform and OpenTofu find the version through the private registry protocol and download the files through short-lived links the registry hands out.

Who may do what:

- Steps 1 to 3 need "Manage providers" on a team of the organization. A personal access token or a team token with that permission works for a pipeline.
- Installing needs a token of a member of the organization (`terraform login` or a `credentials` block). Runs of the organization's workspaces already have one.

## Refreshing imported providers

The API checks `registry.terraform.io` for missing platform metadata when an import commits and every five minutes on new schedules. On startup it restores missing schedules and leaves existing schedules, including paused ones, alone. The API needs outbound HTTPS access. The [network mirror](registry-provider-mirror.md) handles package storage separately.

Each refresh can fetch metadata for up to 100 missing packages with four requests in flight per provider. Supported targets are Linux and macOS on amd64 and arm64, and Windows on amd64. A failed request leaves the package eligible for a later refresh. Completed packages stay in place. Removed versions, manually managed providers and custom providers are skipped.

A platform without a public signing key stays eligible for refresh. For an existing import, Terrakube fills in a missing key only when the filename, checksum, download and signature locations and any recorded key ID still match. If they differ, verify the release with the publisher before replacing that platform. Existing keys are never replaced by a refresh.

If a platform is missing, check that the upstream version advertises it and look for `Refreshed provider <id>` in API logs. A registry rate limit stops new requests for that batch. Allow several refreshes for a large catalogue.

## Build and sign a release

Use the GoReleaser configuration from the [provider scaffolding](https://github.com/hashicorp/terraform-provider-scaffolding-framework). It produces, in `dist/`:

| File | What it is |
| --- | --- |
| `terraform-provider-{name}_{version}_{os}_{arch}.zip` | One per platform. Holds the executable `terraform-provider-{name}_v{version}`. |
| `terraform-provider-{name}_{version}_manifest.json` | `{"version":1,"metadata":{"protocol_versions":["6.0"]}}`. Optional; without it the version gets protocol `5.0`. |
| `terraform-provider-{name}_{version}_SHA256SUMS` | `sha256sum` output for the packages and the manifest. |
| `terraform-provider-{name}_{version}_SHA256SUMS.sig` | A **binary** detached signature of the checksums file (`gpg --detach-sign`, not `--armor`). |

Rules:

- `{name}` is the provider's name in Terrakube: 1 to 32 lowercase letters, digits and hyphens, not starting or ending with a hyphen.
- `{version}` is a semantic version without a leading `v`, for example `1.4.0` or `2.0.0-rc.1`.
- `{os}_{arch}` are Go platform names, such as `linux_amd64`, `darwin_arm64` or `windows_amd64`.
- Sign with an RSA or DSA key. The registry hands the public key to the CLIs, which refuse a release they cannot verify.

To sign by hand:

```bash
gpg --batch --detach-sign dist/terraform-provider-internal_1.4.0_SHA256SUMS
```

## Set up the organization

### Register the signing key

In the UI: **Settings → Provider signing keys → Add key**, and paste the output of `gpg --armor --export <key id>`.

Or through the API:

```bash
jq -n --rawfile a public.asc '{data:{type:"provider_signing_key",attributes:{asciiArmor:$a,description:"Release key"}}}' |
  curl --fail-with-body -sS -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/vnd.api+json' \
    -d @- "$API/api/v1/organization/$ORG_ID/providerSigningKey"
```

- Terrakube derives the key id, fingerprint, algorithm and identity, and never asks for or stores the private key. Pasting a private key block is refused with a message that says so, and nothing is stored.
- A key cannot be deleted while a published version was signed with it: those versions would stop installing. Register a new key for later releases, and delete the old one when no version uses it.
- An expired key still verifies, with a warning in the upload response.

### Create the custom provider

In the UI: **Registry → Providers → Publish provider**.

Or through the API:

```bash
curl --fail-with-body -sS -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/vnd.api+json' \
  -d '{"data":{"type":"provider","attributes":{"name":"internal","description":"Internal APIs","hosted":true}}}' \
  "$API/api/v1/organization/$ORG_ID/provider"
```

The name is the provider's address in the registry. It must be unique in the organization (letter case does not matter) and cannot be changed later.

## Publish a release

### From the UI

Open the provider, choose **Publish version**, and select the files from `dist/`. If you omit the manifest, enter the plugin protocols the provider supports. The UI sends the checksums and signature first, confirms the protocols, then uploads up to two packages at a time. The version becomes installable on each platform as its package is accepted.

**Checking** means the browser has sent the file and is waiting for a response. If a file fails, keep the drawer open. You can replace a refused file with the correct signed artifact and retry just the failed and skipped files. A busy server may ask you to wait before retrying. Use **Add platform** later for other packages listed in the same signed checksums.

### Test a pull request with a signed preview

1. Choose **Publish version → Prepare a preview**. Enter a base version such as `1.5.0`, a label such as `pr42` and the full 40-character commit SHA from the review. **Copy version** gives you a prerelease such as `1.5.0-preview.pr42.g7a153feccad5`.
2. Have your pipeline verify the checkout against the full SHA and build with that exact version. Keep signing keys in a trusted release step. Terrakube verifies the signature and file hashes. The commit prefix in the version is a label and provides no proof of the source.
3. Upload the resulting release files with their original names. Ask reviewers to pin `version = "1.5.0-preview.pr42.g7a153feccad5"` in the provider requirement for their test workspace. The preview has the same access rules as other versions of this provider.
4. Use a fresh version for each new build. For a stable release, build and sign the stable version separately.

| Preparing a preview | Retrying a single platform |
| --- | --- |
| ![Preview version and expected release filenames](../images/registry/provider-preview.png) | <img src="../images/registry/provider-retry.png" alt="Retry the refused Linux package without resending the published macOS package" width="260" /> |

### From a pipeline

One `PUT` per file, raw body, to:

```text
PUT $API/provider/v1/organization/{organization}/provider/{provider}/version/{version}/file/{file name}
```

The order matters: the checksums file first, then the signature, then the manifest and the packages in any order.

```bash
#!/usr/bin/env bash
set -euo pipefail
: "${API:?}" "${ORG:?}" "${PROVIDER:?}" "${VERSION:?}" "${TERRAKUBE_TOKEN:?}"
BASE="$API/provider/v1/organization/$ORG/provider/$PROVIDER/version/$VERSION"
PREFIX="dist/terraform-provider-${PROVIDER}_${VERSION}"

upload() {
  curl --fail-with-body -sS -T "$1" -H "Authorization: Bearer $TERRAKUBE_TOKEN" "$BASE/file/$(basename "$1")"
  echo
}

upload "${PREFIX}_SHA256SUMS"
upload "${PREFIX}_SHA256SUMS.sig"
[ -f "${PREFIX}_manifest.json" ] && upload "${PREFIX}_manifest.json"
for package in "${PREFIX}"_*.zip; do
  upload "$package"
done

# Optional: the documentation of this version (see "Documentation" below).
if [ -d docs ]; then
  (cd docs && zip -qrD ../docs.zip .)
  curl --fail-with-body -sS -T docs.zip -H "Authorization: Bearer $TERRAKUBE_TOKEN" -H 'Content-Type: application/zip' \
    "$BASE/documentation"
  echo
fi
```

- Retry an interrupted upload with the original checksums file, signature, optional manifest and packages. Matching files already in place return `200` with `"result": "unchanged"`. You can still add missing packages listed in the signed checksums.
- The first accepted checksums file fixes the filenames and hashes, even if two pipelines run at once. A different checksums file or a change to a verified signature returns `409 version_exists`.
- Publish changed packages under a new version, such as `1.4.1` for a fix to `1.4.0`. A lock file can reject a replacement under the same version. [Deprecate the old version](#manage-versions) while consumers migrate.
- A new version becomes visible to consumers within 60 seconds, because the registry caches version lists.

Each response is JSON:

```json
{ "data": { "provider": "internal", "version": "1.4.0", "file": "terraform-provider-internal_1.4.0_linux_amd64.zip",
  "role": "package", "os": "linux", "arch": "amd64", "sizeBytes": 18234511, "result": "published",
  "versionState": "published", "warnings": [] } }
```

### Refusals

A refused upload stores nothing and returns `{"errors":[{"status","code","detail","meta":{"file"}}]}`. Check the error code before retrying.

| Status | Code | Meaning |
| --- | --- | --- |
| `400` | `invalid_name`, `invalid_version`, `unexpected_file_name`, `unknown_platform` | The URL does not name a release file of this provider and version. |
| `400` | `incomplete_upload` | The body ended early. Upload the file again. |
| `403` | `forbidden` | The token may not publish in this organization, or the organization does not exist. Internal tokens never may. |
| `404` | `provider_not_found` | Create the custom provider first. |
| `409` | `provider_not_hosted` | Only custom providers accept uploads. Manually managed and imported providers use external packages. |
| `409` | `checksums_required` | Upload the checksums file (and then its signature) first. |
| `409` | `version_exists` | The version already has a different checksums file or signature. |
| `409` | `version_removed` | Restore the version before retrying its original files. Use a new version for changed packages. |
| `413` | `file_too_large` | The file is over the limit, which the detail states. |
| `422` | `invalid_checksums_file`, `invalid_manifest` | The file is not in the expected format. |
| `422` | `signature_armored` | Sign without `--armor`. |
| `422` | `signing_key_unknown` | The signature was made by a key that is not registered. The detail names its key id. |
| `422` | `signature_invalid` | The signature does not match the checksums file. |
| `422` | `not_in_checksums`, `checksum_mismatch` | The package is not listed in the checksums file, or its content differs from it. |
| `422` | `not_a_provider_package` | The file is not a zip archive holding the provider executable. |
| `422` | `signing_key_revoked` | The signing key carries a revocation signature. |
| `503` | `storage_unavailable`, `too_many_uploads` | File storage is down, or the instance is busy with other uploads. Retry after the `Retry-After` seconds. |

## Install a published provider

Reference the provider by the registry host, the organization name, and the provider name:

```hcl
terraform {
  required_providers {
    internal = {
      source  = "terrakube-registry.example.com/acme/internal"
      version = "~> 1.4"
    }
  }
}
```

- **On a member's machine**, log in first (`terraform login terrakube-registry.example.com` or `tofu login ...`), or add a `credentials` block with a Terrakube token. `init` then installs the provider and checks its signature.
- **In a Terrakube workspace** of the same organization, nothing needs to be configured: runs already carry a token for the registry.

Commit `.terraform.lock.hcl` with your configuration to preserve the selected provider versions and package hashes. To include hashes for multiple platforms, run the following command.

```bash
terraform providers lock -platform=linux_amd64 -platform=darwin_arm64 -platform=windows_amd64
```

This also works with `tofu`.

If `init` reports a checksum mismatch, stop and keep the lock file. Confirm the provider address and version, then compare the SHA-256 of your platform package with the publisher's signed checksums. `init -upgrade` can select a newer allowed version. It cannot explain a mismatch for the locked version. For an intentional upgrade, review the lock file diff and the plan before applying.

Deprecated versions still install, and `init` shows the deprecation message. Removed and deleted versions are no longer offered.

## Documentation

Each version can carry its documentation, which members read on the provider's page in Terrakube (**Documentation**). It is optional: a version without it installs the same way, and a problem in the documentation never blocks the packages.

Upload a zip of the `docs` directory that the [documentation generator](https://github.com/hashicorp/terraform-plugin-docs) writes, from the UI (**Upload documentation** on a version) or with `PUT .../version/{version}/documentation` as in the script above. Uploading again replaces the whole set at once; the version's packages, checksums and signature do not change.

Layout:

| Path in the archive | Page |
| --- | --- |
| `index.md` | Overview |
| `resources/*.md` | Resources |
| `data-sources/*.md` | Data sources |
| `ephemeral-resources/*.md`, `list-resources/*.md`, `actions/*.md`, `functions/*.md` | The matching kinds |
| `guides/*.md` | Guides |

- One leading `docs/` (or `website/docs/`) directory is ignored. The legacy `r/` and `d/` directories and the `.html.md` and `.html.markdown` extensions are read as resources and data sources.
- The frontmatter keys `page_title`, `subcategory` and `description` are used; a page without `page_title` is titled after its file name. Subcategories group the navigation; "Beta" and "Deprecated" come last.
- Other files (images, `README.md`, deeper directories) are skipped and listed in the response under `skipped`, as are pages over the size limit, pages that are not UTF-8, and pages whose frontmatter cannot be read.
- Pages may link to each other with relative links (`../resources/widget.md`); the reader opens them for the same version. Images stored next to the pages are not shown (their alternative text is); link to images hosted elsewhere instead.
- Scripts, event handlers and other active content in a page are removed before it is shown.
- Documentation of a removed or deleted version is not shown. A manager can delete a version's documentation without deleting the version.

Limits: see `ProviderMaxDocumentation*` under [Settings](#settings-api). An archive with no page is refused with `422 no_documentation_pages`, one that is not a zip with `422 not_a_zip_archive`, and one over a limit with `413 documentation_too_large`.

## Manage versions

- **Deprecate or remove a version**: on the provider page in the UI, or with `PATCH .../version/{id}` and `status`/`deprecationMessage`.
- **Delete a platform**: the platform is no longer offered. Its stored file is removed when the version is deleted.
- **Delete a version** to discard an abandoned draft or retire a release no workspace needs. Deletion frees the number and leaves existing configurations, state and lock files unchanged. Delete the provider only when no workspace needs any of its versions. Terrakube schedules cleanup of files and documentation after deletion.
- Every publish, verification, platform, documentation change, deletion and signing key change is recorded with the actor and time, and shown under **Activity** on the provider page.

## Operations

### Settings (API)

| Variable | Property | Default | Meaning |
| --- | --- | --- | --- |
| `ProviderMaxPackageSizeBytes` | `io.terrakube.provider.publish.max-package-size-bytes` | `524288000` (500 MiB) | Largest platform package. |
| `ProviderMaxChecksumsSizeBytes` | `io.terrakube.provider.publish.max-checksums-size-bytes` | `1048576` (1 MiB) | Largest checksums file. |
| `ProviderMaxDocumentationSizeBytes` | `io.terrakube.provider.publish.max-documentation-size-bytes` | `20971520` (20 MiB) | Largest documentation set, as uncompressed page text. |
| `ProviderMaxDocumentationPageSizeBytes` | `io.terrakube.provider.publish.max-documentation-page-size-bytes` | `1048576` (1 MiB) | Largest single documentation page. |
| `ProviderMaxDocumentationPages` | `io.terrakube.provider.publish.max-documentation-pages` | `2000` | Most pages (and archive entries) in one set. |
| `ProviderMaxConcurrentPackageUploads` | `io.terrakube.provider.publish.max-concurrent-package-uploads` | `4` | Package uploads one API instance accepts at once. A further one waits up to 10 s, then gets `503 too_many_uploads` with `Retry-After`. |

The signature and the manifest are limited to 64 KiB each.

The registry's download links use `io.terrakube.registry.ticket-ttl-seconds` (300 by default, as for module downloads). After a version is removed or deleted, a link handed out before can work for up to that long, plus the 60 seconds of the registry's version cache.

### Storage

- The API writes the release files and the registry reads them, so both must use the **same storage**: the same S3 or GCS bucket, the same Azure storage account (container `registry`), or, for local storage, the same home directory. This is the default when both use the same storage variables, and module deletion needs it already.
- Files are stored under `providers/{organization id}/{provider id}/{version id}/`. Only checked files are stored. Deleting a version or provider removes its prefix after the database change commits.
- When the registry's presigned redirects are enabled for its storage (the `AwsS3Presigned*`, `AzureBlobPresigned*` or `GcpPresigned*` settings), a download is redirected to a short-lived storage link. Otherwise the file is streamed through the registry.

### Request size and temporary disk

- The API streams each package to a temporary file in `java.io.tmpdir`, checks it, stores it and deletes it. Give the API a writable temporary directory of at least `ProviderMaxConcurrentPackageUploads` times the package limit (2 GiB with the defaults).
- Every proxy in front of the API must accept request bodies up to the package limit (for example `nginx.ingress.kubernetes.io/proxy-body-size: 512m` on an NGINX ingress), and a request timeout long enough for the largest upload.

### Network mirror

The provider network mirror does not serve custom providers. With `TerrakubeProviderMirrorOnly=true` on the executors, runs cannot install them; see [Registry provider network mirror](registry-provider-mirror.md#providers-in-terrakubes-private-provider-registry).

## Importing a public provider

In **Public Registry Search**, open the provider and choose a version. Terrakube selects the newest stable release with a supported platform when one is available. Choose **Add to Terrakube** to [review the platforms](../images/registry/provider-import.png), then **Add** to save the provider, version and available platform metadata together.

If no platform metadata can be downloaded, Terrakube saves nothing. [Try again in the open dialog](../images/registry/provider-import-retry.png). After a timeout, check your registry before trying again.

If only some platforms fail, Terrakube saves the available ones and names the missing platforms in a warning. Some API versions skip existing releases during refresh. Check the saved version’s platform list before running `terraform init`.
