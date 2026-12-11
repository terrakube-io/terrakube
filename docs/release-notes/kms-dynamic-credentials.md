# AWS KMS dynamic credential signing

The API can sign dynamic provider credentials with an asymmetric RSA AWS KMS key
instead of a mounted private key. PEM remains the default. See the
[AWS setup guide](../../dynamic-credential-setup/aws/README.md) for configuration,
permissions, and key cutover instructions.

## Breaking upgrade behavior

When dynamic credentials are enabled, a missing or invalid private PEM signing key now
fails job dispatch. Previously, Azure, AWS, and GCP jobs could proceed with an empty
token when no key was configured. This change intentionally prevents execution
without the requested workload identity.

Before upgrading, either configure valid public and PKCS#8 private PEM keys, select
and configure AWS KMS signing, or disable dynamic credentials for workspaces that
do not use them. Valid PEM configurations retain the same RS512 token format.

The `ENABLE_DYNAMIC_CREDENTIALS_AZURE`, `ENABLE_DYNAMIC_CREDENTIALS_AWS`,
`ENABLE_DYNAMIC_CREDENTIALS_GCP`, and `ENABLE_DYNAMIC_CREDENTIALS_VAULT` environment
variables retain presence-based opt-in, except that an explicit `false` now
turns credentials off (case-insensitive, with surrounding whitespace ignored).
Legacy values such as `1`, empty strings, and other non-`false` values remain
enabled; these jobs must still obtain credentials before dispatch. Use `true`
for new configurations. Upgrade the API and executor together so both honor
explicitly disabled AWS/GCP flags and preserve existing credential file paths.

PEM JWKS discovery retains HTTP 200 with an empty key set when the public-key
file is missing or unreadable. Malformed key data remains an error; missing or
invalid private keys still prevent credential issuance.

## KMS availability and failure handling

- After `ApplicationReadyEvent`, a best-effort background task loads and validates
  the KMS public key. It does not delay readiness or fail startup, and logs lookup
  failures. JWKS or signing can also initiate a lookup if the key is not loaded.
  Successful results are cached for the lifetime of the signer. Failed lookups
  are cached for 10 seconds, including access-denied and throttling responses.
- Only one key lookup runs at a time. Signing waits up to 3 seconds for an
  in-flight lookup and reuses its result; interrupted or timed-out waits remain
  retryable. Public JWKS callers fail promptly instead of queuing behind KMS.
- Warm-up validates `kms:GetPublicKey` access and RS512 compatibility; it does
  not exercise `kms:Sign`, whose permission is checked when issuing a token.
- Missing `kms:GetPublicKey` permission, unsupported keys, or an unavailable KMS
  service affect JWKS and dynamic-credential jobs, while the rest of the API
  remains available. Key loading retries after the failure cache expires, so
  recovery does not require an API restart.
- KMS calls have a 10-second total timeout, including SDK retries, and a 3-second
  timeout per attempt.
- Key lookup and signing failures caused by throttling, service 5xx responses, network I/O, or
  SDK call timeouts use the existing bounded dispatch retry policy. The executor
  is not submitted until credentials have been generated successfully. Access
  denial, invalid keys, and missing AWS credentials fail dispatch immediately.
- Retry errors include the KMS error code and HTTP status without service messages
  or request/response bodies.
- An unset or blank `DynamicCredentialSigningProvider` selects PEM. Unknown
  values stop startup with an error listing `pem` and `aws-kms` as supported values.
