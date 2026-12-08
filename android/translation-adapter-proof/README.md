# Android A15 JVM feasibility checkpoint

An earlier independent re-review accepted the 125 provider protocol tests and the prior 20-test
transport checkpoint; this active-abort update expands `HttpsProviderTransportTest` to 24 transport
tests (149 total) and passed independent re-review (`antigravity/gemini-4-hydrogen`, verdict `ACCEPT`,
0 blockers/majors/minors) and full offline verification (149/149 passed, 0 failed/skipped). See the
[A15 evidence ledger](../../docs/product/epics/ANDROID-DELIVERY.md#a15-active-abort-2026-12-08).
Production transport, `A15`, `EA04`, and the `A05` host-selection gate remain open.

## Purpose

`A15` requires native adapters for all five cloud providers plus a shared cross-platform conformance
suite. This module isolates the *provider protocol* half for all five providers so request
formatting, authentication signing, bounded transport policy, unclear-failure diagnostics, and
response classification can be reviewed and tested on a plain JVM before Android networking,
credential storage, or app integration exist.

Nothing here is wired into the Android app. No vendor host, credential, or vendor response is used;
no Android dependency, Keystore access, or live account exists. Adapter behavior is exercised through
an injected `ProviderTransport` that the conformance tests implement as a controlled fake. The native
`HttpsProviderTransport` candidate is exercised only through an injected connection seam plus local
plain-socket loopback tests; it is not part of any release path.

## What is implemented

Package `org.leafreader.translation.adapters`:

- **Request formatting** (`ProviderRequests.kt`) — pure, fixed-host formatting:
  - Microsoft Translator: fixed `https://api.cognitive.microsofttranslator.com/translate` URL with
    `api-version=3.0&from=de&to=en&textType=plain`, `Ocp-Apim-Subscription-Key`, optional
    `Ocp-Apim-Subscription-Region`, and `[{"Text": …}]`.
  - DeepL: key-derived `https://api-free.deepl.com` (`:fx` suffix) or `https://api.deepl.com`,
    `/v2/translate` with `DE → EN` plus `preserve_formatting`, and the text-free `/v2/usage` check.
  - ZPK: fixed `https://zpk.systems/api/translate/text` URL with `application_id`, `api_key`, and
    one `de → ["en"]` text item in the JSON body.
  - Lara Translate: fixed `https://api.laratranslate.com/v2/auth` signed with injected-clock
    `X-Lara-Date` (IMF-fixdate / JS `toUTCString()`), `Content-MD5`, and HMAC-SHA256 over the
    actual compact UTF-8 JSON bytes (HTML escaping disabled); fixed
    `https://api.laratranslate.com/v2/translate` with `Bearer <token>`, `X-Lara-Date`,
    `X-No-Trace: true`, `de-DE → en-US`, `content_type: text/plain`, `style: faithful`,
    `reasoning: false`, and `use_cache: false`.
  - Traduck: fixed `https://traduck.com/api/v1/translate` URL with `Bearer <apiKey>` and
    `de → en` JSON body.
  - Every request pins `RedirectPolicy.DENY` (`redirect: "error"`); callers cannot supply a host.
- **Response classification** (`ProviderResponses.kt`) — pure, total mapping of status plus body:
  - Microsoft: numeric `403` + `403001` exhaustion, other `401/403` authentication, `429`
    throttling, every other non-2xx `service_error`, one English translation only, bounded
    plain-text output.
  - DeepL: `456` exhaustion, `429/529` throttling, `401/403` authentication, other non-2xx
    `service_error`, single-translation parsing, and `/v2/usage` availability with the desktop
    `unknown` boundaries (missing/non-finite/negative counters, partial per-key quota).
  - ZPK: explicit `errors[].id` / `errors[].code` authentication, rate-limit, and invalid-request
    identifiers (even inside generic HTTP 500), `401/403` authentication, `429` throttling,
    `408/504` timeout, `400/404/405/413/415/422` invalid request, `502/503` service error,
    unclear non-2xx / `success: false` classification for the approved diagnostic, and single
    English translation extraction.
  - Lara Translate: strict `/v2/auth` classification where unclear auth-stage failures always
    become `service_error` (never triggering diagnostic probes or inferred exhaustion), token
    validation (`1..16,384` chars, no whitespace or C0/DEL controls), NDJSON frame handling on
    HTTP 2xx `/v2/translate` responses (propagating non-2xx frame statuses and reading the final
    frame's `data ?? frame`), and unclear translation-stage classification for the approved
    diagnostic.
  - Traduck: `429` with `error.code == "quota_exceeded"` exhaustion vs. other `429` throttling,
    shared explicit status mappings, and unclassified non-2xx mapped to `service_error` without
    diagnostic probing or inferred exhaustion.
- **Bounded transport policy** (`TransportExecutor.kt`) — one finite timeout for headers plus body,
  case-insensitive `Content-Length` preflight (256 KiB, including HTTP OWS whitespace and decimal
  values beyond `Long.MAX_VALUE` without large numeric conversion), overflow-safe streamed byte cap,
  strict UTF-8, pre-dispatch/post-suspend/pre-mapping cancellation and freshness (`isCurrent()`)
  checks (context invalidation wins; structured coroutine cancellation propagates as a fresh
  sanitized `CancellationException` with no cause or suppressed exceptions), refusal of any 3xx
  status without reading its body, idempotent response-body `close()` cleanup in `finally` with a
  non-masking safe close policy that never swallows JVM `Error`, and privacy-safe normalization
  (network faults become `network` with no retained cause).
- **Vendor endpoint allowlist** (`VendorEndpointPolicy.kt`) — defense in depth executed before any
  connection opens: HTTPS-only, exact fixed host, path, query, allowed method, body presence,
  redirect denial, and strict header syntax/duplication rejection (including `Host`,
  `Content-Length`, transfer-encoding, connection, proxy, and `Accept-Encoding` overrides). The policy accepts only the listed hosts and default HTTPS port. The fixture suite validates
  every outbound request in the 15 request/auth cases, including both DeepL hosts.
- **Native HTTPS transport candidate** (`HttpsProviderTransport.kt`) — an internal
  `ProviderTransport` candidate built on the JDK `HttpsURLConnection`. Portability to Android
  remains unverified.
  - fixed allowlist validation, `instanceFollowRedirects = false`, `useCaches = false`,
    `Connection: close`, `Accept-Encoding: identity`, and exact fixed-length streaming of the
    validated body bytes; no custom `SSLSocketFactory`, `HostnameVerifier`, proxy, or trust option
    exists in the production constructor;
  - finite connect/read socket timeouts, clamped by the overall budget, plus a hard wall-clock
    deadline. Every blocking phase (connect, TLS handshake, request body write, status/header read,
    stream open, and each body read) runs on the I/O dispatcher while two watchdogs race it:
    caller-coroutine cancellation (`invokeOnCancellation`) and a scheduled deadline watchdog for
    `remainingMillis(deadlineNanos)`. Either one actively aborts by closing the attached stream and
    disconnecting the connection from another thread, so both a stalled handshake and a slow-drip
    peer that keeps every read under `readTimeoutMillis` are bounded by `overallTimeoutMillis`;
  - the abort state machine (`ActiveAbortController`) is race-free and idempotent: `close()` on the
    stream and `disconnect()` on the connection run at most once per attached resource, and a
    connection or stream attached after the abort is disposed by the same path and fails cleanly
    (no leak on open-after-cancel or open-after-timeout). Abort-triggered cleanup runs on a
    two-thread daemon dispatcher (bounded in worker thread count, with an unbounded queue), so a
    cancelled coroutine or a fired deadline never waits on a slow `close()`/`disconnect()`; normal
    completion and non-abort failures still close deterministically and synchronously; blocking-phase
    JVM `Error`s propagate un-normalized rather than waiting for the deadline;
  - no app-level retry: one opener call per request. `Connection: close` and fixed-length streaming
    are mitigations, not a guarantee about platform-internal retries;
  - `Content-Length` preflight (case-insensitive, OWS-tolerant, no numeric conversion for values
    beyond `Long` range), streamed byte cap with an exact-cap pass and one-byte-over fail, 3xx
    refusal before reading a body, `status < 200 || status > 599` refusal before opening a body,
    error-stream reads for 4xx/5xx, and idempotent close/disconnect on every exit path;
  - failures normalize to `network`/`timeout`/`invalid_output` with no retained cause, message, or
    suppressed exceptions, so URLs, credentials, and payloads never leak.
- **Adapters** (`ProviderAdapters.kt`) — `MicrosoftTranslatorAdapter`, `DeepLAdapter`,
  `ZpkAdapter`, `LaraAdapter` (with injectable `Clock`), and `TraduckAdapter` compose the units.
  `checkAvailability` sends only `Guten Tag.` for Microsoft, ZPK, Lara, and Traduck, and no text
  at all for DeepL. ZPK and Lara issue at most one fixed `Guten Tag.` diagnostic only after an
  unclear translation-stage failure, revalidating `isCancelled` and `isCurrent()` before dispatch,
  never retrying the selection, and never probing on explicit errors or Lara auth-stage failures.
- **Contracts** (`AdapterContracts.kt`) — `CloudProviderAdapter` and `ProviderRequestContext`
  (`isCancelled` + `isCurrent()`) mirror the A14 `CloudTranslationAdapter` /
  `TranslationRequestContext` shapes with credentials injected at construction. A14 is a separate
  Gradle project whose read-only sources are not on this module's classpath, so nothing from it is
  copied here; integration is a thin delegation that maps `AdapterFailureCode.wireId` to
  `CloudFailureCode.fromWireId`.

Privacy: failures carry only the wire code as their message and drop raw causes. Sensitive data
classes (`ProviderCredentials.Microsoft`, `ProviderCredentials.DeepL`, `ProviderCredentials.Zpk`,
`ProviderCredentials.Lara`, `ProviderCredentials.Traduck`, `ProviderRequest`,
`ProviderTransportResponse`, `ProviderReply`, and `AdapterTranslation`) redact `toString()` to safe
fixed labels, statuses, and counts. No selection text, translated text, book metadata, credentials,
or payloads are logged, persisted, or embedded in exceptions.

## Shared fixtures and coverage

Both fixtures are consumed **in place by path**; this module never copies or forks them:

- `tests/fixtures/cloud-protocol-responses.json` — all 64 of 64 cases:
  - `MS-001 … MS-013` (13, exact ID/order asserted)
  - `DL-001 … DL-018` (18, exact ID/order asserted)
  - `ZPK-001 … ZPK-017` (17, exact ID/order asserted)
  - `LARA-001 … LARA-007` (7, exact ID/order asserted)
  - `TR-001 … TR-009` (9, exact ID/order asserted)
- `tests/fixtures/cloud-provider-request-auth.json` — all 15 of 15 cases:
  - `MS-REQ-001 … MS-REQ-003` (3)
  - `DL-REQ-001 … DL-REQ-004` (4)
  - `ZPK-REQ-001 … ZPK-REQ-003` (3)
  - `LARA-REQ-001 … LARA-REQ-003` (3, using the fixture's `fixedClock`)
  - `TR-REQ-001 … TR-REQ-002` (2)

Request-auth cases assert every outbound request exactly: URL, method, redirect policy, headers,
parsed JSON body, and whether it carries the selection, the fixed probe phrase, or no text. The
protocol cases assert the exact app-level transport call count (catching app-level retries or extra
probes; platform-internal retries are outside this seam) and the normalized
result/error/availability. Fake transport faults exercised: `network`, `stall`, `stalled-body`,
`oversized-stream`, pre-dispatch abort, and mid-request abort (`ZPK-014`).

Local controlled tests (not fixture cases) add desktop-matching boundaries the fixture documents as
missing: Microsoft `400/404/405/408/413/415/422/500/502/504 → service_error`; a string `"403001"`
staying `authentication`; Microsoft availability `429` propagating `rate_limited`; DeepL usage
`401/529`; ZPK `errors[].code` fallback and explicit non-probing HTTP statuses; Lara compact UTF-8
signing without HTML escaping and single-digit UTC day formatting, auth token length/character
bounds, auth-stage unclear failures never inferring exhaustion in availability checks or diagnostic
probes, and NDJSON explicit-status/malformed-frame handling; `isCurrent()` freshness revalidation
blocking ZPK diagnostic probes, Lara `/v2/translate` after auth, and Lara diagnostic probes;
Traduck HTTP `500 → service_error` without probing or inferred exhaustion; exact 5,000-character
selection boundary; 20,000/20,001 output boundary; malformed UTF-8; blank/oversized/whitespace
secrets and invalid Microsoft regions (desktop schema parity) across all five providers before any
request; `Content-Length` preflight without reading the body; cancellation for availability checks;
fixed-host and redirect policy across all five providers (including a 3xx status normalized to
`network` without reading its body); JSON escaping of umlauts/quotes/backslashes; strict JSON
syntax matching the desktop parser; and failure-message privacy.

The 24 `HttpsProviderTransportTest` cases drive the native candidate through the injected
`HttpsConnectionOpener` seam (20) plus local loopback handshake checks (4). They assert the exact
fixed request line/headers/body framing and fixed-length streaming (including explicit
setter-recording for every connection property), bodyless GET usage checks, allowlist refusal before
any connection opens (unknown endpoint and non-HTTPS), redirect refusal with no body stream opened,
`Content-Length` preflight (plain, OWS-padded, leading zeros, a decimal beyond `Long` range, and a
mixed-case header) with no body stream opened, the streamed byte cap at the exact pass boundary and
one byte over, `status < 200 || status > 599` refusal with no body stream opened, a stuck fake read
timing out, controlled fake-stream cancellation producing a fresh sanitized `CancellationException`,
4xx error-stream reads, redacted `network`/`timeout`/`invalid_output` failures with one opener call,
bounded close/disconnect counts, and adapter-chain composition with `MicrosoftTranslatorAdapter`.

Four of those cases target the active-abort slice directly. A slow-drip fake body (one byte every
50 ms, `readTimeoutMillis = 5_000`, `overallTimeoutMillis = 200`) is ended by the hard deadline with
`timeout`, exactly one stream close, and exactly one disconnect, proving the deadline is not a
per-read socket timeout. A latched opener that returns a connection only after the coroutine was
cancelled has that late connection disconnected exactly once, with no stream opened, proving the
open-after-abort path leaks nothing. A fake `disconnect()` that blocks on a latch does not delay the
cancelled caller (`CancellationException` thrown in under 1.5 s) and still runs its cleanup exactly
once after the latch releases, proving abort cleanup is offloaded rather than run inline. A fourth
test throws a simulated JVM `AssertionError` inside `getResponseCode()` and verifies it propagates
promptly and un-normalized with deterministic disconnect rather than turning into a `TIMEOUT`.

Four loopback tests use real JDK `HttpsURLConnection` connections, three through the candidate
opener and one through the platform connection wrapper. They run against a local plain-socket listener that accepts, reads the full 5-byte TLS record header,
and then stalls. No trust override, hostname verifier, proxy, or release-path switch is configured.
They prove that the opener sends a real TLS handshake record (never plaintext) and fails closed, that
cancelling the coroutine aborts the stalled handshake promptly (under 1.5 s instead of the 8 s
socket read timeout) and throws a fresh sanitized `CancellationException`, that a 600 ms hard
deadline ends the same stalled handshake with `timeout` in under 2 s while observing real TLS
framing, and that
`HttpsURLConnection.disconnect()` from another thread unblocks it on this JVM. The last result is the
primitive the transport now uses, and independent re-review accepted the active-abort state machine
and hard deadline design on JVM (149/149 offline tests passed); Android/OkHttp runtime behavior is
still unproven.

## Running the tests

Requirements: JDK 17+ (this slice was verified with Temurin 21.0.13.1+2) and Gradle 8.14.3. No
network access is needed once the Gradle/Kotlin/dependency caches are warm (`--offline`).

This module deliberately has **no Gradle wrapper of its own**. From the Android spike repository
root, reuse the pinned A14 wrapper (`android/translation-routing-proof/gradlew.bat`) with `-p`:

```powershell
$env:JAVA_HOME = '<path-to-jdk-21>'
& .\android\translation-routing-proof\gradlew.bat -p .\android\translation-adapter-proof test --offline --rerun-tasks
```

Any other Gradle 8.14.3 installation works the same way with `-p <path-to-this-module>`; the
verification run below used a cached 8.14.3 distribution with the same dependencies through an
existing `GRADLE_USER_HOME`.

The default fixture paths are repository-relative (`<repo>/tests/fixtures/...`). A checkout without
those fixtures can point at the original read-only copies instead of copying them; the verification
run for this worktree did exactly that:

```powershell
& .\android\translation-routing-proof\gradlew.bat -p <path-to-this-module> test --offline --rerun-tasks `
  -PcloudProtocolFixture=<path-to>/cloud-protocol-responses.json `
  -PcloudRequestAuthFixture=<path-to>/cloud-provider-request-auth.json
```

`-PcloudProtocolFixture` / `-PcloudRequestAuthFixture` are also honored as
`-Dleaf.adapters.protocolFixture` / `-Dleaf.adapters.requestAuthFixture`, or via the
`CLOUD_PROTOCOL_RESPONSES_FIXTURE` / `CLOUD_PROVIDER_REQUEST_AUTH_FIXTURE` environment variables,
when tests run outside Gradle.

## Verification result

`gradle --offline … test --rerun-tasks` on 2026-12-08 (JDK 21.0.13.1+2, cached Gradle 8.14.3):

| Suite | Tests | Result |
| --- | --- | --- |
| `ProviderProtocolConformanceTest` | 70 | passed, 0 failed |
| `ProviderRequestAuthConformanceTest` | 21 | passed, 0 failed |
| `AdapterControlledTransportTest` | 34 | passed, 0 failed |
| `HttpsProviderTransportTest` | 24 | passed, 0 failed |
| **Total** | **149** | **passed, 0 failed, 0 skipped** |

The first three suites contain the 125 previously accepted tests. Request/auth conformance now
also runs each generated request through the endpoint policy. The 24 HTTPS tests cover the
connection seam, invalid request variants, active abort/watchdog behavior, and local JVM handshake
behavior.

### Measured JVM I/O behavior

On the tested JVM, cancelling the coroutine or expiring the overall budget ends a stalled
`HttpsURLConnection` handshake through a cross-thread `disconnect()` in well under a second, even
with an 8 s socket read timeout, while thread interruption alone did not unblock it. The transport
now depends on that primitive: caller cancellation and the hard deadline both abort actively and
resume the coroutine before the blocking call returns, and abort cleanup is offloaded to a
two-thread daemon dispatcher. Android's TLS stack, OkHttp, proxy/DNS behavior, and a race-free handoff on
device still need independent verification.

## Deliberately out of scope / remaining gaps

- **Android transport (`A15` real work):** a native `HttpsProviderTransport` candidate now exists,
  but it is exercised only through the injected connection seam plus local loopback handshake
  checks. Unrun: a *successful* platform-TLS session against a trusted local certificate, Android's
  own TLS stack and trust store, certificate-failure classification on Android, proxy/DNS behavior,
  and socket-level redirect refusal against a real server. The loopback tests prove that a real TLS
  handshake record is sent, that the failure path never fell back to plaintext, and how this JVM
  bounds or aborts a stalled handshake; they do not prove Android behavior.
- **Real-socket cancellation and timeouts:** the fake stream responds to close, and the JDK
  loopback handshake now ends on an active abort driven by cancellation or the hard deadline. The
  DNS phase is still outside the budget, and Android's socket/TLS behavior, OkHttp cancellation, and
  on-device timer/thread limits remain unverified.
- **Abort watchdog portability:** the two-thread daemon cleanup pool, the single deadline timer, and
  the cross-thread `disconnect()` primitive are proven only on this JVM. Android `HttpsURLConnection`
  or OkHttp may need a different abort hook, and the device may treat background threads, daemons,
  and socket closes differently.
- **Implicit retries (app-level only):** the tests prove one app-level opener call and no
  adapter-level retry for every controlled fault. They cannot prove the JDK/Android implementation
  never retries a request internally; `Connection: close` and fixed-length POST streaming are the
  mitigations, and bodyless GET behavior (DeepL `/v2/usage`) is not covered by that mechanism.
- **Redirect responses:** the seam refuses 3xx without reading the body, but a real redirect from a
  trusted server, and the interaction with platform redirect settings, still require a controlled
  Android transport test.
- **Keystore, durable storage, and app integration:** no Android Keystore credential storage,
  backup exclusion, unreadable-keystore recovery, durable transactional routing store, A14
  coordinator wiring, reader/settings UI, or main-thread delivery guards.
- **Live vendors (`A20`):** no real payloads, credentials, accounts, quotas, or German-to-English
  checks. All responses are controlled fakes or synthetic payloads.
- **Acceptance:** the A15 active-abort JVM/protocol proof is verified and accepted (`149/149` offline
  tests in [`release-artifacts/android-spike/a15-active-abort-2026-12-08/`](../../release-artifacts/android-spike/a15-active-abort-2026-12-08/)),
  but this proof is not evidence that full Android `A15` or `EA04` is complete, and it claims no
  device, staging, or release qualification. `A05` stays open.
