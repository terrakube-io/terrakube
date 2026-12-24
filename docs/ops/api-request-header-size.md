# Request header size

The API and the registry each refuse a request whose request line and headers together are larger than `server.max-http-request-header-size`. Tomcat answers `400 Bad Request` before the request reaches Terrakube, so the response has no CORS headers. The UI shows "Network Error", the browser console reports that no `Access-Control-Allow-Origin` header is present, and the service logs:

```text
o.apache.coyote.http11.Http11Processor : Error parsing HTTP request header
java.lang.IllegalArgumentException: Request header is too large
```

The largest header is usually the `Authorization` bearer token. A Dex token carries one `groups` entry for each group the user belongs to, so a user in many Microsoft Entra ID groups can have a token larger than Spring Boot's default limit of 8 KB. A personal access token copies the same `groups` claim, so `terraform init` can fail against the registry for the same user.

## Setting

The API and the registry have the same setting:

| Property | Default | Environment variable |
| --- | --- | --- |
| `server.max-http-request-header-size` | `32KB` | `MaxHttpRequestHeaderSize` |

The same tokens reach both services, so set `MaxHttpRequestHeaderSize` to the same value on the API and the registry containers, for example to `64KB`. With the Helm chart, add it to both `api.env` and `registry.env`. Spring Boot's own environment variable, `SERVER_MAX_HTTP_REQUEST_HEADER_SIZE`, also works and takes precedence.

The executor only receives internal tokens from the API, so it keeps Spring Boot's default.

Tomcat allocates a header buffer of this size for each connection it is serving, so a higher limit uses more memory per concurrent connection.

## Proxies in front of the services

An ingress controller or load balancer in front of the API or the registry has its own header limit and can refuse the request before it reaches Tomcat. For the NGINX Ingress Controller, raise `large-client-header-buffers` (default `4 8k`) in its ConfigMap.

A user's token has to fit every limit it passes, so the effective limit is the smallest of the ingress, the registry and the API.
