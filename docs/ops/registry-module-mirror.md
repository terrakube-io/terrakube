# Registry module pull-through

The registry can serve the modules of a public registry (registry.terraform.io, registry.opentofu.org) as a pull-through cache. Nothing is published in Terrakube first: the first `init` that asks for a module version fetches it from its source and stores it, and every later `init` gets it from the registry storage. Version lists follow the upstream, so new releases show up as they are published; while the upstream is down, the last list seen is served.

This covers the modules a configuration calls and the modules those modules call. Terraform and OpenTofu have no module mirror setting, so the CLI configuration points the `modules.v1` service of the public host at the registry with a `host` block. Module sources in code stay as they are (`cloudposse/label/null`).

## Client configuration

```hcl
host "registry.terraform.io" {
  services = {
    "modules.v1" = "https://terrakube-registry.example.com/terraform/modules/mirror/v1/simple/registry.terraform.io/"
  }
}

credentials "registry.terraform.io" {
  token = "<terrakube token>"
}
```

- The URL is scoped to an organization (`simple` above), like the provider mirror: the token must belong to a member of it. The last path part is the public host the modules come from, and must be one of the registry's upstreams.
- The CLI sends the credentials of the original host (`registry.terraform.io`, or `TF_TOKEN_registry_terraform_io`), so give that host the Terrakube token. The `host` block replaces the host's service discovery, so the token only goes to the registry.
- Because the block replaces discovery, the host no longer offers `providers.v1`: install its providers through the [provider network mirror](registry-provider-mirror.md) only:

  ```hcl
  provider_installation {
    network_mirror {
      url     = "https://terrakube-registry.example.com/terraform/providers/mirror/v1/simple/"
      include = ["registry.terraform.io/*/*"]
    }
    direct {
      exclude = ["registry.terraform.io/*/*"]
    }
  }
  ```
- The `host` block is read by Terraform and OpenTofu (tested with Terraform 1.10 and OpenTofu 1.12) but is not in their documentation.

### Terrakube executor

The executor writes these blocks into each job's CLI configuration:

| Variable | Property | Default | Meaning |
| --- | --- | --- | --- |
| `TerrakubeModuleMirrorEnabled` | `io.terrakube.module-mirror.enabled` | `false` | Write a `host` and a `credentials` block per host, with the job token. |
| `TerrakubeModuleMirrorHosts` | `io.terrakube.module-mirror.hosts` | `registry.terraform.io,registry.opentofu.org` | Public hosts to redirect. |

The registry URL is the provider mirror's (`TerrakubeProviderMirrorRegistryUrl`, else `https://<TerrakubeRegistryDomain>`), and the organization is the job's. Enable the provider mirror (`TerrakubeProviderMirrorEnabled=true`) at the same time. Unless `TerrakubeProviderMirrorOnly` is set, the executor then limits the mirror to the redirected hosts (`network_mirror { include = [...] }`) and excludes them from `direct`: their providers come from the mirror only, and providers of other hosts (a private registry, for example) install directly. Both lists are needed: when the mirror does not have a provider that `direct` lists, the CLI still tries to install it from the mirror and fails.

## Registry configuration

| Variable | Property | Default | Meaning |
| --- | --- | --- | --- |
| `RegistryModuleMirrorEnabled` | `io.terrakube.registry.mirror.modules-enabled` | `false` | Serve `/terraform/modules/mirror/v1`. |

The upstream list, metadata TTL, archive size cap, download timeout and fetch slots are the provider mirror's settings (`RegistryMirrorUpstreams`, `RegistryMirrorMetadataCacheTtlSeconds`, `RegistryMirrorMaxArchiveSizeMb`, `RegistryMirrorDownloadTimeoutSeconds`, `RegistryMirrorMaxConcurrentFetches`). The two features share the outbound safeguards described there.

## Endpoints

| Request | Answer |
| --- | --- |
| `GET .../v1/{org}/{hostname}/{namespace}/{name}/{provider}/versions` | The upstream's version list |
| `GET .../v1/{org}/{hostname}/{namespace}/{name}/{provider}/{version}/download` | `204` with `X-Terraform-Get` pointing at the stored archive, with a download ticket |
| `GET .../v1/{org}/{hostname}/{namespace}/{name}/{provider}/{version}/module.zip?ticket=...` | The archive, or a redirect to a presigned storage URL |

- `401` without a token, `403` when the token's user is not a member of the organization, `404` for a host that is not an upstream, an unknown module or version, or when the feature is off.
- `502` when the upstream fails and nothing is stored, or the module source is not supported. `503` with `Retry-After: 10` when every fetch slot is busy.

## How a version is stored

1. The registry asks the upstream's download endpoint where the version comes from. The public registries answer `git::https://github.com/<owner>/<repo>?ref=<commit>`, sometimes with a `//<subdirectory>`.
2. It fetches that source and packs it as a zip with the module package at its root:
   - **git over https, any host** (`git::https://...`, and the `github.com/...` and `bitbucket.org/...` shorthands), at a tag, branch or commit. GitHub repositories are downloaded as GitHub's zip of the ref; other hosts are fetched with git, one ref at a time when a tag or branch points at the commit. The tree is read from the git objects, so no working copy is written.
   - **https archives**: `.zip`, `.tar.gz`/`.tgz`, `.tar.bz2`/`.tbz2`, or any URL with `?archive=zip|tar.gz|tar.bz2`. Other query parameters stay part of the URL, so signed URLs work.
   - A location without a scheme is resolved against the upstream's download URL, as the CLI does.
3. It stores the zip with the module subdirectory under `module-mirror/{hostname}/{namespace}/{name}/{provider}/{version}.zip` and `.json`. The `.json` is written last, so a version is served from storage only once both are there.

A stored version is never fetched again. To refetch one, delete its two objects.

### What is refused, and why

The location comes from the upstream registry, so the registry treats it as untrusted input:

- **Sources that need credentials**: ssh (`git@...`, `ssh://`), `s3::`, `gcs::`, and URLs with a user or password. The registry must never use its own keys or cloud identity on an address someone else chose. Publish such modules in Terrakube instead.
- **Mercurial, local paths, `.tar.xz`** (xz needs a library the registry does not ship), and plain https URLs that are not archives.
- **Symbolic links, hard links and git submodules** inside the source, as for published modules. Entries that would land outside the package, absolute paths, and refs or subdirectories with `..` are refused too.
- Every https request goes through the same checks as provider downloads: https only, no internal addresses on any hop, a size cap (`RegistryMirrorMaxArchiveSizeMb`, also applied to the extracted size) and a deadline. Git fetches check the host first and do not follow redirects.

A refused or failed source answers `502` and is logged with the reason.

## Outages

Version lists, service discovery and download details are kept in storage under `mirror-metadata/` every time they are fetched. When the upstream answers with an error or cannot be reached, the stored copy is served and logged. A version already stored downloads without any upstream. During an outage, `init` therefore works for every module version that was resolved at least once before it. A version first asked for during the outage fails with `502`.
