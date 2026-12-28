# API response compression

The API served large JSON and plain-text responses uncompressed even when the client sent `Accept-Encoding: gzip`. Confirmed live: a `/context/v1/{jobId}` response for a job with 12,014 resources returned 7,255,849 bytes with no `Content-Encoding` header, for a workspace with a tiny real diff (14 resources) buried in thousands of routine refresh entries. JSON and plain text compress very well (typically 80-95% for repetitive, structured data like a plan's resource list), so enabling compression cuts transfer size for every large response with no application logic change.

## Setting

| Property | Value |
| --- | --- |
| `server.compression.enabled` | `true` |
| `server.compression.mime-types` | `application/json,application/vnd.api+json,application/octet-stream,text/plain` |
| `server.compression.min-response-size` | `1KB` |

Applies to the structured plan/apply context (`/context/v1/{jobId}`), Elide's own JSON:API endpoints under `/api/v1/...` (served as `application/vnd.api+json`, not plain `application/json` - confirmed live that a workspace fetch needed this entry before compression applied), and any other JSON or plain-text response over the size threshold. Raw step-log downloads (`/tfoutput/v1/...`) are not compressed: they support HTTP Range requests (`Accept-Ranges: bytes`), and the embedded server correctly refuses to compress a range-capable resource, since byte offsets into a compressed stream don't map to the original content.

## Tomcat refuses to compress a response with a pre-set Content-Length

The deployed API runs on an embedded Tomcat server, not the embedded Jetty some test suites use, and the two differ here: Tomcat will not compress a response that already carries an explicit `Content-Length` header, no matter how well it qualifies by content-type and size. A `ResponseEntity<String>` body gets exactly that kind of `Content-Length` by default from Spring's message converter, so the setting above alone did not help `/context/v1/{jobId}` - confirmed live at every size from 8 KB to 7.26 MB, with no `Content-Encoding` header despite a qualifying content type and a size well over `server.compression.min-response-size`. The symptom was easy to miss during development: it worked under the Maven test suite's embedded Jetty, and only failed silently once deployed.

`ContextController.getContextHttp` works around this by wrapping the body in a `StreamingResponseBody` (the same pattern already used in `BinaryCacheController.streamBinaryContent`), which writes to the response output stream directly instead of returning a sized body, so no `Content-Length` is ever committed and the server falls back to chunked transfer encoding, which compression can wrap. The response's `Content-Type` has to be set explicitly on the builder in this path too - the `@GetMapping(produces = ...)` attribute alone does not set it for a `StreamingResponseBody` body, confirmed live (the header was simply missing without it, and Traefik then substituted its own default `text/plain` downstream).

Confirmed live after the fix: a 7,255,849-byte context (job 1, 12,014 resources) compressed to 262,560 bytes (96.4% smaller), decoded back to the identical byte count through `curl --compressed`.

The internal `ContextController.getContext(int, Principal)` method is kept unchanged and un-annotated for this reason - several unit tests call it directly and expect a plain `ResponseEntity<String>`. Only the new, `@GetMapping`-annotated `getContextHttp` wraps its result for the real HTTP path.

## Why `text/event-stream` is excluded

`/context/v1/{jobId}/stream` serves live job updates over Server-Sent Events. Compression buffers output until it has enough data to produce a block, which would delay delivery of events a user is watching in real time. Live streaming responses are deliberately left uncompressed; only completed, one-shot responses benefit here.

## Proxies in front of the API

A reverse proxy (Traefik, an ingress controller, a load balancer) can also compress responses, or can decompress and re-serve them uncompressed depending on its own configuration. Check that an upstream proxy's compression settings do not conflict with or redundantly duplicate this one, and that it forwards `Accept-Encoding` to the API instead of stripping it.
