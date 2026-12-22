# Terraform CLI through a local authenticating proxy

When the UI/API sit behind an authenticating proxy (Google IAP or oauth2-proxy) and the machine hosts (`TerrakubeHostname`, `AzBuilderRegistry`) only accept CI and executor traffic, engineers can reach Terrakube from a laptop through a local proxy that adds credentials, then point Terraform at it with a `.terraformrc` `host` block. By default, several responses carry absolute URLs on the machine hosts. Terraform follows those URLs directly and the requests are rejected. Three opt-in settings, all off by default, keep those requests on the local proxy.

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `TfeRelativeStateDownloadUrls` (API, `io.terrakube.tfe.relative-state-download-urls`) | `false` | Return `hosted-state-download-url` and `hosted-json-state-download-url` as root-relative URLs, including `apiPathPrefix` in single-domain mode. go-tfe resolves them against the discovered TFE endpoint and sends the bearer token. |
| `TfeCliBaseUrlHeader` (API, `io.terrakube.tfe.cli-base-url-header`) | empty | Name of a request header, for example `X-Terrakube-Cli-Base-Url`, carrying the base URL of the client's local proxy, such as `http://127.0.0.1:3791/api`. When valid, configuration `upload-url`, plan/apply `log-read-url`, `hosted-state-upload-url` and `hosted-json-state-upload-url` use it instead of `TerrakubeHostname`. |
| `RegistryRelativeDownloadUrls` (registry, `io.terrakube.registry.relativeDownloadUrls`) | `false` | Return `X-Terraform-Get` as `../../../../download/{org}/{module}/{provider}/{version}/module.zip?ticket=...`, relative to the download request. |

## Behavior

- Header values are accepted only for `http` or `https` URLs on `127.0.0.1`, `localhost` or `::1`, without userinfo, query or fragment. Trailing slashes are trimmed. Anything else falls back to `TerrakubeHostname`, so a forged header cannot send an upload ticket or log token to another host.
- The header only changes where links point. Authorization, tickets and log capability tokens are unchanged.
- Executor-facing URLs (job override source, HTTP state backend `/tfstate/v1/...`) are unchanged.
- Clients that call the machine hosts directly, such as executors and CI, keep working because relative links resolve against the host they called.
- `RegistryDirectStorageDownload` takes precedence over relative module links. The relative link works without a ticket service; the ticket is appended when one is configured.
- Provider downloads need no setting because the provider registry already returns relative `download_url` and `shasums_url`. A `network_mirror` cannot be used through a local HTTP proxy because Terraform requires HTTPS for mirrors; alias `providers.v1` instead.
- Do not route `/remote` or `/tfstate` through the authenticating proxy on the machine host. The executor's HTTP state backend uses the same host without proxy credentials.

## Client setup

Use any local proxy that adds the required credentials and sends the base-URL header. For example:

```text
# Generic proxy: listen on 127.0.0.1:3791 and forward to
# https://terrakube.example.com. Send
# X-Terrakube-Cli-Base-Url: http://127.0.0.1:3791/api.
```

Add this to `.terraformrc`:

```hcl
host "api.terrakube.example.com" {
  services = {
    "tfe.v2"   = "http://127.0.0.1:3791/api/remote/tfe/v2/"
    "tfe.v2.1" = "http://127.0.0.1:3791/api/remote/tfe/v2/"
    "tfe.v2.2" = "http://127.0.0.1:3791/api/remote/tfe/v2/"
    "state.v2" = "http://127.0.0.1:3791/api/remote/state/v2/"
  }
}

host "registry.terrakube.example.com" {
  services = {
    "modules.v1"   = "http://127.0.0.1:3791/api/private-registry/terraform/modules/v1/"
    "providers.v1" = "http://127.0.0.1:3791/api/private-registry/terraform/providers/v1/"
  }
}
```

Set `TF_TOKEN_api_terrakube_example_com` and `TF_TOKEN_registry_terrakube_example_com` to a Terrakube token. The proxy must pass the `Authorization` header through.

The host name in the `host` block is the one used in the `backend "remote"` `hostname` and module `source`. Adjust it if modules use a different registry host name.

## Manual verification

1. Enable the three settings and set `TfeCliBaseUrlHeader=X-Terrakube-Cli-Base-Url`.
2. Start the local proxy and use the `.terraformrc` above.
3. Run `terraform init` with a `backend "remote"` configuration and a private registry module. State and module downloads should go through the proxy.
4. With a remote workspace, run `terraform plan`. Configuration should upload and logs should stream.
5. With a local-execution workspace, run `terraform apply` to save state, then verify `terraform state push` succeeds.
6. Turn the settings off and repeat init. It should fail with `Error downloading state`, and module downloads should fail as before.

## Troubleshooting

| Symptom | Cause or action |
| --- | --- |
| `Error downloading state` | Relative state URLs are off. Enable `TfeRelativeStateDownloadUrls`. |
| `Failed to upload configuration files: 403` or `Error saving state ... 403` | `TfeCliBaseUrlHeader` is off, the proxy is not sending the configured header, or its value is not a loopback URL. |
| Module download returns `403` | `RegistryRelativeDownloadUrls` is off. |
| Workspace stays locked after a failed state save | Unlock it in the UI or with `PATCH /api/v1/organization/{org}/workspace/{id}` and `{"locked": false}`. `terraform force-unlock` is not supported. |
