# Registry provider network mirror

The registry implements the provider network mirror protocol. Terraform and OpenTofu can install any provider through it, not only the ones published in Terrakube. The mirror serves provider files that an operator has uploaded to the registry storage. Optionally, it fetches missing providers from allowlisted public registries and keeps them (pull-through).

## Client configuration

The mirror URL is scoped to an organization: `https://<registry>/terraform/providers/mirror/v1/<organization>/`. The JSON endpoints need a token for a member of that organization, the same as private modules. Use `terraform login <registry>` or `tofu login <registry>`, or a `credentials` block with a Terrakube token.

Terraform reads `~/.terraformrc` (`%APPDATA%\terraform.rc` on Windows) or the file named in `TF_CLI_CONFIG_FILE`:

```hcl
provider_installation {
  network_mirror {
    url = "https://terrakube-registry.example.com/terraform/providers/mirror/v1/simple/"
  }
}

credentials "terrakube-registry.example.com" {
  token = "<terrakube token>"
}
```

OpenTofu reads `~/.tofurc` (`%APPDATA%\tofu.rc` on Windows) or the file named in `TF_CLI_CONFIG_FILE`. The blocks are the same, including the credentials (or run `tofu login` first):

```hcl
provider_installation {
  network_mirror {
    url = "https://terrakube-registry.example.com/terraform/providers/mirror/v1/simple/"
  }
}

credentials "terrakube-registry.example.com" {
  token = "<terrakube token>"
}
```

Both CLIs report a missing or invalid token and a token without membership in the organization the same way: "host ... rejected the given authentication credentials". Check that the token's user belongs to the organization in the mirror URL.

Through a network mirror, `init` records only the hashes it computes for the current platform, and prints "Incomplete lock file information". To lock other platforms, run `terraform providers lock -platform=linux_amd64 -platform=darwin_arm64 ...` (or `tofu providers lock`) against the mirror.

Add `include = ["registry.terraform.io/*/*"]` to the `network_mirror` block, plus a `direct {}` block, if only some providers should come from the mirror.

## Endpoints

| Request | Answer |
| --- | --- |
| `GET .../v1/{org}/{hostname}/{namespace}/{type}/index.json` | `{"versions":{"<version>":{}}}` |
| `GET .../v1/{org}/{hostname}/{namespace}/{type}/{version}.json` | `{"archives":{"<os>_<arch>":{"url":"...","hashes":["zh:..."]}}}` (pull-through gives `zh:` hashes; uploaded files keep the hashes they were uploaded with) |
| `GET .../v1/{org}/{hostname}/{namespace}/{type}/{version}/{os}_{arch}.zip?ticket=...` | The archive, or a redirect to a presigned storage URL |

- The JSON endpoints answer `403` when the caller is not a member of the organization, and `401` without a token.
- Archive URLs in `{version}.json` are relative to the document and carry a short-lived download ticket (`io.terrakube.registry.ticket-ttl-seconds`, 300 s by default). Clients send no credentials for the archive itself. A module download ticket is not accepted for a mirror archive, and the other way round.
- When the storage backend presigns URLs (`AwsS3PresignedRedirectEnabled`, `AzureBlobPresignedRedirectEnabled` or `GcpPresignedRedirectEnabled`), the archive request redirects to storage. Otherwise the registry streams it.
- Path parts are checked before use: hostname `[a-z0-9.-]`, namespace and type `[A-Za-z0-9_-]`, version `[0-9A-Za-z.+-]` without `..`, platform `<os>_<arch>`. Anything else is `400`.
- A missing provider index or archive is `404`. An authorized query for a version the mirror lacks returns `200` with `{"archives":{}}` so the CLI can check the next configured installation method.
- An upstream failure during pull-through is `502`. A stored `{version}.json` that is not valid JSON is `500`, with the file named in the registry log. When every pull-through download slot is busy, the archive request is `503` with `Retry-After: 10`.

## Uploading providers

The mirror reads the layout that `terraform providers mirror` and `tofu providers mirror` write, under the key prefix `mirror/` in the registry storage:

```text
mirror/{hostname}/{namespace}/{type}/index.json
mirror/{hostname}/{namespace}/{type}/{version}.json
mirror/{hostname}/{namespace}/{type}/terraform-provider-{type}_{version}_{os}_{arch}.zip
```

Create the files from a configuration that lists the providers, then copy the output directory under `mirror/`:

```bash
terraform providers mirror -platform=linux_amd64 -platform=darwin_arm64 ./mirror-out
aws s3 cp --recursive ./mirror-out "s3://<AwsStorageBucketName>/mirror/"
```

| Storage | Location |
| --- | --- |
| AWS S3 or S3-compatible | bucket `AwsStorageBucketName`, keys `mirror/...` |
| Azure Blob | container `registry`, blobs `mirror/...` |
| GCS | bucket `GcpStorageBucketName`, objects `mirror/...` |
| Local | `~/.terraform-spring-boot/local/mirror/...` on the registry host |

`index.json` is returned as stored. In `{version}.json` the registry keeps `hashes` and replaces every `url` with its own archive URL; the archive is always read from the key above, whatever the file's `url` says. Upload a new version by writing its files and updating `index.json`. Nothing is cached, so the change is visible on the next request.

Files are stored once for the whole registry, not per organization. The `{org}` part of the URL decides who may read the mirror, but every organization's mirror URL serves the same files. Do not upload a provider that only some organizations may see.

## Pull-through

Pull-through is off by default. When it is on and a provider's hostname matches one of the upstream registries exactly, the registry:

1. Lists versions from the upstream registry API (`/.well-known/terraform.json`, then `{providers.v1}{namespace}/{type}/versions`) for `index.json`.
2. Builds `{version}.json` from the upstream platforms, with `zh:` hashes from the release `SHA256SUMS`.
3. On the first request for an archive that is not in storage, downloads it, checks its SHA-256 against the `shasum` from the upstream registry and against the archive's entry in the release `SHA256SUMS`, and stores it under `mirror/`. A mismatch stores nothing and answers `502`. Later requests are served from storage.

The first download of a platform blocks until the archive is stored, which can take a while for large providers. Each replica runs at most `RegistryMirrorMaxConcurrentFetches` downloads at once; a request for another archive waits up to 10 s for a slot and then gets `503` with `Retry-After`; run `init` again once the running downloads finish. Concurrent requests for the same archive on one replica share one download (and one slot); replicas that download the same archive at the same time write identical objects. Upstream metadata is cached for `RegistryMirrorMetadataCacheTtlSeconds`, so a new upstream release can take that long to appear. The cache holds at most 64 Mi characters of documents per replica. A hostname that is not an upstream is served from uploaded files only.

| Variable | Property | Default | Meaning |
| --- | --- | --- | --- |
| `RegistryMirrorPullThroughEnabled` | `io.terrakube.registry.mirror.pull-through-enabled` | `false` | Fetch missing archives from the upstreams. |
| `RegistryMirrorUpstreams` | `io.terrakube.registry.mirror.upstreams` | `https://registry.terraform.io,https://registry.opentofu.org` | Comma-separated `https` base URLs. The provider hostname must equal the URL's host. |
| `RegistryMirrorMetadataCacheTtlSeconds` | `io.terrakube.registry.mirror.metadata-cache-ttl-seconds` | `600` | How long upstream discovery, version lists and checksums are cached. |
| `RegistryMirrorMaxArchiveSizeMb` | `io.terrakube.registry.mirror.max-archive-size-mb` | `1024` | Larger downloads are aborted and nothing is stored. |
| `RegistryMirrorDownloadTimeoutSeconds` | `io.terrakube.registry.mirror.download-timeout-seconds` | `300` | Deadline for one upstream request, including the body and redirects. |
| `RegistryMirrorMaxConcurrentFetches` | `io.terrakube.registry.mirror.max-concurrent-fetches` | `4` | Archive downloads one replica runs at once. |

The registry needs outbound HTTPS to the upstream registries and to the hosts their `download_url` and `shasums_url` point at.

### Integrity

The registry checks each archive against the SHA-256 in the upstream's download details and against the release `SHA256SUMS`, which is also where the `zh:` hashes in `{version}.json` come from, so a stored archive matches the hashes clients are given. An upstream without a `SHA256SUMS` gets neither the cross-check nor `zh:` hashes. It does not verify the upstream GPG signature (`SHA256SUMS.sig` and the `signing_keys` of the download details). Integrity rests on fetching the checksums over TLS from an allowlisted upstream: a compromised upstream, or a compromised TLS connection to it, could serve a matching archive and checksum.

### Safeguards for outbound requests

- Only allowlisted upstreams are contacted, and only for providers whose hostname matches one exactly. The scheme and port come from the configuration.
- Every request must be `https`. Redirects are followed by the registry, at most 5, and each hop is checked again.
- A hop whose host resolves to a loopback, private, link-local, unique-local, any-local or multicast address is refused, and so is one in `0.0.0.0/8`, `100.64.0.0/10`, `198.18.0.0/15` or `240.0.0.0/4` (including `255.255.255.255`). For NAT64 (`64:ff9b::/96`), 6to4 (`2002::/16`) and IPv4-compatible (`::a.b.c.d`) IPv6 addresses, the embedded IPv4 address is checked the same way.
- Downloads are capped by `RegistryMirrorMaxArchiveSizeMb`. Connecting times out after 10 s, and every request has the overall deadline above.

Known limit: the address check and the connection resolve the host separately. A DNS answer that changes between the two (DNS rebinding) is not caught. This is acceptable because upstreams come from the operator's allowlist; do not add upstreams you do not trust.

### Temporary disk

A pull-through download is streamed to a temporary file in `java.io.tmpdir` (`/tmp` by default), checked, uploaded to storage and deleted. The registry therefore needs a writable temporary directory, also with a read-only root filesystem (mount an `emptyDir` at `/tmp` in Kubernetes). Size it, and any `ephemeral-storage` limit, for `RegistryMirrorMaxConcurrentFetches` times the largest archive you expect; the worst case is `RegistryMirrorMaxConcurrentFetches × RegistryMirrorMaxArchiveSizeMb` (4 GB with the defaults). In practice it is far lower: six of the largest HashiCorp providers fetched at once peaked at about 150 MB. If the JVM is killed during a download, the partial file stays in the temporary directory until the container restarts (or the directory is cleaned); nothing is written to storage.

### Storage growth

There is no total size limit for `mirror/`. With pull-through on, any member of any organization can make the registry download and keep any version and platform of a provider from an allowlisted upstream. Each archive is capped by `RegistryMirrorMaxArchiveSizeMb`, but the total is not. Watch the storage size, and use a bucket lifecycle rule or quota if needed. Deleted archives are fetched again on the next request.

## Using the mirror from Terrakube runs

Executors can install providers through the organization's mirror with no change to the workspace code. When enabled, the executor adds a `provider_installation` block to the `~/.terraformrc` it writes for the job and deletes it when the job ends. Terraform and OpenTofu both read it.

| Setting (executor) | Property | Default | Meaning |
| --- | --- | --- | --- |
| `TerrakubeProviderMirrorEnabled` | `io.terrakube.provider-mirror.enabled` | `false` | Write the mirror block for every run. |
| `TerrakubeProviderMirrorOnly` | `io.terrakube.provider-mirror.only` | `false` | Leave out the `direct {}` fallback, so a provider that is not in the mirror fails `init`. This includes providers published only in Terrakube's private provider registry (see below). |
| `TerrakubeProviderMirrorRegistryUrl` | `io.terrakube.provider-mirror.registry-url` | derived | Registry base URL: `https://<TerrakubeRegistryDomain>`, or `<TerrakubePublicUrl>/api/private-registry` when no registry domain is set. |

The run uses the token the executor already sends to the registry. The API sends the organization's name with the job for use in the mirror URL. If the name is missing, the executor can use the origin only when direct installation is allowed. Mirror-only jobs stop before `init` if the executor cannot configure the mirror.

- The block ends with `direct {}` by default. The CLI checks both the mirror and the origin for available versions and can install from the origin when the mirror lacks the package. An unreachable mirror still fails `init`. Set `TerrakubeProviderMirrorOnly` for installs without internet access.
- These settings are executor-wide, not per workspace. Set them in the executor's configuration (`application.properties` or its environment). Ephemeral executor pods read them from their environment, so add them to the ConfigMap or Secret that carries `TerrakubeRegistryDomain`. Do not set them as workspace variables or in `EPHEMERAL_JOB_ENV_VARS`: the registry URL is written into `~/.terraformrc`, so it must come from the operator, not from workspace users.
- A mirror records only the current platform's hashes (see "Client configuration"), so keep committing a `.terraform.lock.hcl` made with `providers lock` for every platform you use.

### Providers in Terrakube's private provider registry

Terrakube has two separate provider mechanisms. The private provider registry (`/terraform/providers/v1/...`, advertised as `providers.v1`) serves custom providers registered in Terrakube. The network mirror (`/terraform/providers/mirror/v1/...`) serves only the files under `mirror/` in the registry storage and, with pull-through on, the allowlisted upstream registries. The mirror never reads the private provider registry.

- Without `TerrakubeProviderMirrorOnly`, a provider that is only in the private registry works as before: the mirror answers `404` and the CLI falls back to `direct {}`, which installs it from `/terraform/providers/v1/`.
- With `TerrakubeProviderMirrorOnly=true` there is no `direct {}` block, so `init` fails for that provider even though the same registry hosts it. Either also upload its files under `mirror/<registry-hostname>/<namespace>/<type>/` (see "Uploading providers"), or leave the "only" setting off.
- Custom providers whose release files were uploaded to Terrakube ([Publishing custom providers](registry-provider-publishing.md)) are served by the private registry only, never by the mirror. The two points above apply to them too.

## Manual verification

1. Set `RegistryMirrorPullThroughEnabled=true` on the registry.
2. Point a CLI configuration at `https://<registry>/terraform/providers/mirror/v1/<org>/` with credentials, as above.
3. Run `terraform init` and `tofu init` for a configuration that uses `hashicorp/random`.
4. Objects appear under `mirror/registry.terraform.io/hashicorp/random/` and `mirror/registry.opentofu.org/hashicorp/random/`.
5. Delete `.terraform` and run `init` again. The registry log shows no new "Stored mirrored provider archive" line.
