# Cloud provider request/auth conformance fixture

`cloud-provider-request-auth.json` is a language-neutral request-format and authentication matrix for Leaf's five cloud translation adapters (Microsoft, ZPK, Lara, Traduck, DeepL). It contains synthetic canary text and synthetic non-secret credentials only: no live calls, real credentials, book text, vendor response classification, or coordinator routing.

Response parsing/classification and routing live in their own fixtures. This file asserts only what leaves the host.

## Schema

- `fixedClock`: the UTC instant used for deterministic Lara `X-Lara-Date` and signature expectations.
- `syntheticSelectionText`: a fixed, clearly synthetic German canary used as the selected text.
- `syntheticProbePhrase`: the one fixed probe sentence (`Guten Tag.`).
- `redirectPolicy`: always `error`; every request must deny redirects.
- `providers` / `operations`: stable provider IDs and the two supported adapter operations.
- `syntheticConfigurations`: fake configurations keyed by name. They are placeholders and must never be replaced with live credentials.
- `cases[].responses`: minimal synthetic triggers that let the operation reach the expected requests. They do not assert response classification.
- `cases[].expect.requests`: every outbound request in order:
  - `url`, `method`, `redirect`, `headers`: exact expected values.
  - `body`: expected parsed JSON value. Property order is not significant.
  - `textKind`: `selection`, `probe`, or `none`. It records whether the request may carry the canary selection, only the fixed probe, or no text at all.
- `cases[].expect.rejects`: optional completion marker for diagnostic cases. It is not a response-classification matrix.

## Conformance rules

- Fixed trusted hosts, HTTP method, exact query string, exact headers, and `redirect: "error"` are part of the contract.
- Microsoft region is optional: omit `Ocp-Apim-Subscription-Region` when no region is configured, and keep the URL plain-text German-to-English query.
- DeepL derives `api-free.deepl.com` from a key ending in `:fx` and `api.deepl.com` otherwise. Manual availability uses `GET /v2/usage` with no body, so it sends no text.
- Lara v2 authentication signs the compact auth body bytes with HMAC-SHA256 over `POST\n/v2/auth\n<content-md5>\napplication/json\n<date>`. The fixed date, `Content-MD5`, and `authorization` values use the synthetic keys and `fixedClock`. Translation keeps `X-No-Trace: true`, faithful plain text, and reasoning/cache disabled.
- ZPK sends its application ID and API key in the body. Traduck sends bearer auth. Both use fixed German-to-English language fields.
- Manual availability checks use only `Guten Tag.`. An unclear ZPK/Lara failure performs one fixed diagnostic probe with the same phrase; it never resubmits the selection, and a successful diagnostic still leaves the original failure.

## Kotlin consumer

1. Copy or resource-link the JSON into the Android test source set without changing its content.
2. Parse it into small data classes matching the schema.
3. For each case, construct the native adapter with the named synthetic configuration and inject a queued fake transport that returns the case's `responses` in order.
4. Run the declared operation with `syntheticSelectionText` for `translate`, or no text for `checkAvailability`.
5. Assert the exact request count and, for each request, `url`, `method`, `redirect`, headers, and parsed body. Assert `textKind`: `selection` requests contain the canary and not the probe, `probe` requests contain the probe and not the canary, and `none` requests contain neither.
6. Keep the fixture read-only and do not add live credentials or recorded vendor responses to it.

The desktop consumer is `tests/cloud-provider-request-auth-conformance.test.ts`, which drives the real `createCloudAdapters` with injected fake fetch, a fixed clock, and a guard that fails on any built-in fetch fallback.
