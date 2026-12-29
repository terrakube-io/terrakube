# API response compression

The API served large JSON responses uncompressed even when the client sent `Accept-Encoding: gzip`. For example, a `/context/v1/{jobId}` response for a job with 12,014 resources returned 7,255,849 bytes with no `Content-Encoding` header. Structured JSON like a plan's resource list typically compresses by 80-95%, so enabling compression for JSON cuts transfer size with no application logic change.

## Setting

| Property | Value |
| --- | --- |
| `server.compression.enabled` | `true` |
| `server.compression.mime-types` | `application/json,application/vnd.api+json` |
| `server.compression.min-response-size` | `1KB` |

This applies to:

- The structured plan/apply context, `/context/v1/{jobId}` (`application/json`).
- Elide's JSON:API endpoints under `/api/v1/...`, which are served as `application/vnd.api+json`, not plain `application/json`, so they need their own entry.
- Any other JSON response over the size threshold.

## Why step logs (`application/octet-stream`) and `text/plain` are excluded

Raw step-log downloads (`/tfoutput/v1/organization/{org}/job/{job}/step/{step}`) are range-capable (`Accept-Ranges: bytes`). The UI (`ui/src/domain/Jobs/fetchStepLog.ts`) first sends a `HEAD` request and reads `Content-Length`. For a log of 2 MiB or more it then asks only for the tail with `Range: bytes=-262144`.

If `application/octet-stream` is in the compression list, Tomcat compresses the `HEAD` response for a client that sends `Accept-Encoding: gzip`. A compressed response has no known length, so `Content-Length` is dropped. A range `GET` still returns `206`, but without the length the UI cannot decide to fetch only the tail and downloads the whole log instead. Reproduced on Tomcat 11.0.30 with a 3 MiB log. `text/plain` is excluded for the same reason, since range-capable plain-text responses would behave the same way.

`ResponseCompressionTests.largeStepLogKeepsContentLengthOnHeadAndServesATailRange` covers this: `HEAD` on a 3 MiB log returns the full `Content-Length` and no `Content-Encoding`, and the follow-up `Range: bytes=-262144` request returns `206`, the matching `Content-Range` and a 262,144-byte body.

## Tomcat notes

- Tomcat 11 compresses a qualifying JSON response even when its length is known, so `ContextController.getContext` keeps returning a plain `ResponseEntity<String>`. Confirmed on Tomcat 11.0.30, both manually and by `ResponseCompressionTests` (which runs the full application over real HTTP on embedded Tomcat).
- Compression changes the response to chunked transfer encoding, so a compressed response never carries `Content-Length`. That is harmless for JSON but breaks the step-log flow above, which is why compression is limited to the two JSON types.

## Why `text/event-stream` is excluded

`/context/v1/{jobId}/stream` serves live job updates over Server-Sent Events. Compression buffers output until it has enough data to produce a block, which would delay delivery of events a user is watching in real time. Live streaming responses are deliberately left uncompressed; only completed, one-shot responses benefit here.

## Proxies in front of the API

A reverse proxy (Traefik, an ingress controller, a load balancer) can also compress responses, or can decompress and re-serve them uncompressed depending on its own configuration. Check that an upstream proxy's compression settings do not conflict with or redundantly duplicate this one, and that it forwards `Accept-Encoding` to the API instead of stripping it. A proxy that compresses `application/octet-stream` itself will drop `Content-Length` on step-log `HEAD` responses in the same way.
