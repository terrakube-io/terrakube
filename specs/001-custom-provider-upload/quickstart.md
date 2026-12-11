# Quickstart: validating custom provider upload

This guide proves the feature end to end in the local devcontainer. It is a run and validation guide; interface details are in [contracts/](contracts/) and data details in [data-model.md](data-model.md).

## Prerequisites

- The devcontainer stack is running (`.devcontainer`, see `.agents/skills/terrakube-devcontainer/SKILL.md`): UI `https://terrakube.localhost`, API `https://terrakube-api.localhost`, registry `https://terrakube-registry.localhost`.
- `terraform` and `tofu` on the host, `gpg`, `zip`, `curl`, `jq`, `sha256sum` (or `shasum -a 256`).
- An organization (the examples use `simple`), a user in a team with "Manage providers", and a second user in a team without it.
- A personal access token for each user: `MANAGER_TOKEN`, `VIEWER_TOKEN`.

```bash
export API=https://terrakube-api.localhost
export REG=terrakube-registry.localhost
export ORG=simple
```

## 1. Build a test release

Any provider binary works for install tests. Take the `null` provider and package it under the name `internal`.

```bash
mkdir -p /tmp/rel && cd /tmp/rel
for p in linux_amd64 darwin_arm64; do
  curl -sSLo null.zip "https://releases.hashicorp.com/terraform-provider-null/3.2.4/terraform-provider-null_3.2.4_${p}.zip"
  rm -rf bin && mkdir bin && unzip -q null.zip -d bin
  mv bin/terraform-provider-null_* bin/terraform-provider-internal_v1.0.0
  (cd bin && zip -q "../terraform-provider-internal_1.0.0_${p}.zip" terraform-provider-internal_v1.0.0)
done
rm -rf null.zip bin
echo '{"version":1,"metadata":{"protocol_versions":["5.0"]}}' > terraform-provider-internal_1.0.0_manifest.json
sha256sum terraform-provider-internal_1.0.0_*.zip terraform-provider-internal_1.0.0_manifest.json \
  > terraform-provider-internal_1.0.0_SHA256SUMS

export GNUPGHOME=/tmp/rel/gnupg && mkdir -p -m 700 "$GNUPGHOME"
gpg --batch --passphrase '' --quick-generate-key 'Quickstart <quickstart@example.com>' rsa4096 sign never
gpg --batch --detach-sign terraform-provider-internal_1.0.0_SHA256SUMS      # binary .sig
gpg --armor --export quickstart@example.com > public.asc
```

## 2. Publish (User Story 1 and 2)

```bash
ORG_ID=$(curl -sS -H "Authorization: Bearer $MANAGER_TOKEN" "$API/api/v1/organization?filter[organization]=name==$ORG" | jq -r '.data[0].id')
J='Content-Type: application/vnd.api+json'

# signing key
jq -n --rawfile a public.asc '{data:{type:"provider_signing_key",attributes:{asciiArmor:$a}}}' |
  curl -sS -X POST -H "Authorization: Bearer $MANAGER_TOKEN" -H "$J" -d @- "$API/api/v1/organization/$ORG_ID/providerSigningKey" | jq '.data.attributes.keyId'

# provider
curl -sS -X POST -H "Authorization: Bearer $MANAGER_TOKEN" -H "$J" \
  -d '{"data":{"type":"provider","attributes":{"name":"internal","description":"Quickstart","hosted":true}}}' \
  "$API/api/v1/organization/$ORG_ID/provider" | jq '.data.attributes.hosted'

# release
BASE="$API/provider/v1/organization/$ORG/provider/internal/version/1.0.0"
for f in *_SHA256SUMS *_SHA256SUMS.sig *_manifest.json *_linux_amd64.zip; do
  curl --fail-with-body -sS -T "$f" -H "Authorization: Bearer $MANAGER_TOKEN" "$BASE/file/$f" | jq -c '.data | {file, result, versionState}'
done
```

**Expected**: the key id is printed; `hosted` is `true`; the four uploads report `stored`, `verified`, `unchanged`, `published`, with `versionState` going `draft`, `verified`, `verified`, `published`. The manifest is not stored: it only sets the version's protocols, which start as `5.0`, so a manifest that declares `5.0` reports `unchanged` (one that declares other protocols reports `published`).

## 3. Install (User Story 1)

```bash
mkdir -p /tmp/use && cd /tmp/use
cat > main.tf <<EOF
terraform {
  required_providers {
    internal = { source = "$REG/$ORG/internal", version = "1.0.0" }
  }
}
resource "null_resource" "x" { provider = internal }
EOF
cat > cli.rc <<EOF
credentials "$REG" { token = "$VIEWER_TOKEN" }
EOF
export TF_CLI_CONFIG_FILE=$PWD/cli.rc
terraform init && terraform plan
rm -rf .terraform .terraform.lock.hcl && tofu init && tofu plan
```

**Expected** (on `linux_amd64`; wait up to 60 s after publishing): both CLIs install `internal` 1.0.0 and report it as signed; `plan` shows one resource to add. On `darwin_arm64` the install fails with "no package for this platform" until step 4.

Also run it in a Terrakube workspace of the organization that uses the same `main.tf` (CLI-driven or VCS). **Expected**: the plan step installs the provider with no credentials configured by the user.

## 4. Add a platform, repeat, lock (User Stories 2 and 3)

```bash
cd /tmp/rel
for f in *_SHA256SUMS *_SHA256SUMS.sig *_manifest.json *.zip; do
  curl --fail-with-body -sS -T "$f" -H "Authorization: Bearer $MANAGER_TOKEN" "$BASE/file/$f" | jq -c '.data | {file, result}'
done
cd /tmp/use && terraform providers lock -platform=linux_amd64 -platform=darwin_arm64
```

**Expected**: every file reports `unchanged` except the `darwin_arm64` package, which reports `published`. The lock file gets `zh:` hashes for both platforms.

## 5. Refusals

Run each and compare the status and `errors[0].code` with [contracts/publish-api.md](contracts/publish-api.md).

| Action | Expected |
|---|---|
| Upload any file with `VIEWER_TOKEN` | `403`; nothing stored |
| Upload with no token | `401` |
| Append a byte to a zip and upload it for a new platform entry | `422 checksum_mismatch` |
| Upload a different `SHA256SUMS` for 1.0.0 | `409 version_exists` |
| New version 1.0.1: upload the signature first, or a zip before the signature | `409 checksums_required` |
| New version 1.0.2: start two publish loops with different release directories at the same time | every file of 1.0.2 comes from one of them; the other gets `409 version_exists` on its checksums file |
| New version 1.0.1: sign with a key that is not registered | `422 signing_key_unknown`, naming the key id |
| New version 1.0.1: upload `gpg --armor --detach-sign` output | `422 signature_armored` |
| Upload `terraform-provider-internal_1.0.0_beos_m68k.zip` | `400 unknown_platform`, before the body is read |
| `PUT` with `Content-Length` above the package limit | `413 file_too_large`, stating the limit |
| Register the output of `gpg --armor --export-secret-keys` as a signing key | refused; the message says a private key was submitted |
| Delete the signing key | refused; names version 1.0.0 |
| `POST` a `version` or an `implementation` for the hosted provider through JSON:API, and the same mutations through GraphQL | `403` |
| `PATCH` the hosted provider's `name`, `imported`, or `registryNamespace` | `403`; no refresh job is scheduled |
| `PATCH` a hosted `implementation`'s `filename` or `shasum` | `403` |
| Take `download_url` from an authenticated `.../1.0.0/download/linux/amd64` response and fetch it with no token | `200` or `302`; the file matches its checksum |
| The same URL without `?ticket=`, with the ticket of another file, or with a valid member token instead of a ticket | `403` |
| The same URL with its ticket, after 5 minutes | `403` |
| A manager token of another organization on this organization's publish path | `403` |

## 6. Documentation (User Story 4)

```bash
mkdir -p /tmp/docs/{resources,guides} && cd /tmp/docs
printf -- '---\npage_title: "internal Provider"\n---\n# internal\n\n-> A note.\n\nSee [widget](resources/widget.md).\n\n```hcl\nprovider "internal" {}\n```\n' > index.md
printf -- '---\npage_title: "internal_widget"\nsubcategory: "Widgets"\n---\n# internal_widget\n\n<script>window.pwned=1</script>\n\n| a | b |\n|---|---|\n| 1 | 2 |\n' > resources/widget.md
printf -- '---\npage_title: "Getting started"\n---\n# Getting started\n' > guides/start.md
zip -qrD ../docs.zip . && curl --fail-with-body -sS -T ../docs.zip -H 'Content-Type: application/zip' \
  -H "Authorization: Bearer $MANAGER_TOKEN" "$BASE/documentation" | jq '.data'
```

**Expected**: `pageCount: 3`, nothing skipped. Then, signed in to the UI as the viewer:

1. Open the provider. The Documentation section shows the overview of 1.0.0 with a note block and a copy button on the example.
2. The navigation groups `internal_widget` under Resources / Widgets and "Getting started" under Guides. Typing `wid` narrows it.
3. The `widget` link opens the resource page inside the UI. The table is rendered. `window.pwned` is `undefined` in the browser console.
4. Copy the address, open it in a new tab: the same page and version open.
5. Publish 1.1.0 without documentation, switch to it: the UI says this version has no documentation.
6. As the manager, upload a changed `docs.zip` for 1.0.0: the reader shows the new text; `terraform init` for 1.0.0 is unaffected; the activity list shows who replaced it.

## 7. Manage and delete (User Story 3)

1. In the UI, deprecate 1.0.0 with a message. `terraform init` still installs it and prints the message.
2. Delete one platform of 1.0.0 in the UI. After 60 s that platform is no longer offered; upload the same package again and it is offered again.
3. Delete version 1.0.0 and confirm, once through the UI and, in a second run, with a single JSON:API `DELETE` of the version and with the GraphQL mutation. Its platforms and documentation rows are gone. After 60 s `terraform init` reports that the version is not available, and the storage prefix `providers/<orgId>/<providerId>/<versionId>/` is empty.
4. Publish 1.0.0 again with a rebuilt zip and new checksums. It is accepted. A workspace with the old lock file fails with a checksum error until `terraform init -upgrade`.
5. Delete the provider. It disappears from the list; its files and documentation are gone; the activity records remain.

## 8. Checks for the open items in research.md

| Item | Check |
|---|---|
| O1 | Point the stack at S3-compatible storage. Publish a 500 MiB package (`head -c 500M /dev/urandom` inside a zip that also holds the provider binary). It is stored and installs. |
| O2 | Repeat steps 1 to 3 with an Ed25519 key. Record whether Terraform and OpenTofu install. |
| O3 | Repeat step 3 with the oldest supported Terraform and OpenTofu releases. |
| O5 | Step O1 through the devcontainer proxy succeeds without a `413` from the proxy. |
| SC-002 | Build a ten-platform release of about 20 MiB per package and time the publish loop of step 4 from first to last request: under 10 minutes. |
| SC-010 | Generate a documentation set with 500 resource pages, upload it, and measure in the browser's network panel: the navigation request and one page request together finish in under 2 seconds, and no request returns the text of more than one page. |
| O6 | The delete runs in step 7.3 pass through JSON:API and GraphQL. |
| O7 | A second `POST` of a provider with the same name, and a direct duplicate insert in a test, are rejected. |
| O8 | Repeat steps 1 to 3 with a key created with `--quick-generate-key ... rsa4096 sign 1d`, after it has expired. Record whether Terraform and OpenTofu install. |

## Automated tests

```bash
# API (JDK 25)
mvn -pl api -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest='ProviderPublish*Test,ProviderSigningKey*Test,ProviderDocumentation*Test,ProviderHosted*Test,ProviderRefresh*Test,RouteTableDriftTests'
# Registry
mvn -pl registry test -Dtest='ProviderTests,ProviderFile*Test,ProviderServiceImpl*Test,ModuleDownloadTicketService*Test,RouteTableDriftTests'
# Generated model (after entity or Liquibase changes)
mvn test -pl api -am -Dtest=ResourceModelExportTest -Dsurefire.failIfNoSpecifiedTests=false -Dapi.model.update=true
# UI
cd ui && yarn api-types:generate && yarn check
```

**Expected**: all pass; `git status` shows no difference in the generated files after the last two commands have been committed.
