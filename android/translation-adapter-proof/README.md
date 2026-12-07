# Android A15 Host-Independent Protocol Proof — All Five Cloud Providers

Status as of 2026-12-07. Independent review accepted the provider-protocol proof. The Android
spike checkout passed 125 Kotlin/JVM tests covering 64 response cases and 15 request/auth cases for
Microsoft Translator, ZPK, Lara Translate, Traduck, and DeepL with fake transport. The
[A15 evidence ledger](../../docs/product/epics/ANDROID-DELIVERY.md#a15-five-provider-kotlin-adapter-proof-2026-12-07)
tracks verification. HTTPS transport, durable transactional routing and credential storage,
coordinator wiring, Reader and Settings UI, and live-account checks remain open for `A15` and `EA04`.

## Purpose

`A15` requires native adapters for all five cloud providers plus a shared cross-platform conformance
suite. This module isolates the *provider protocol* half for all five providers so request
formatting, authentication signing, bounded transport policy, unclear-failure diagnostics, and
response classification can be reviewed and tested on a plain JVM before Android networking,
credential storage, or app integration exist.

Nothing here performs network I/O. There is no HTTP client, TLS stack, Keystore access, Android
dependency, or credential. The only vendor interaction is through an injected `ProviderTransport`
that the tests implement as a controlled fake.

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
protocol cases assert the exact transport call count (catching silent retries or extra probes) and
the normalized result/error/availability. Fake transport faults exercised: `network`, `stall`,
`stalled-body`, `oversized-stream`, pre-dispatch abort, and mid-request abort (`ZPK-014`).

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

## Running the tests

Requirements: JDK 17+ (this slice was verified with Temurin 21.0.13.1+2) and Gradle 8.14.3. No
network access is needed once the Gradle/Kotlin/dependency caches are warm (`--offline`).

This module deliberately has **no Gradle wrapper of its own**. Reuse the pinned A14 wrapper from the
repository root via the project path:

```powershell
$env:JAVA_HOME = '<path-to-jdk-21>'
& .\android\translation-routing-proof\gradlew.bat -p .\android\translation-adapter-proof test --offline --rerun-tasks
```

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

`gradlew … test --offline --rerun-tasks` on 2026-12-07:

| Suite | Tests | Result |
| --- | --- | --- |
| `ProviderProtocolConformanceTest` | 70 | passed, 0 failed |
| `ProviderRequestAuthConformanceTest` | 21 | passed, 0 failed |
| `AdapterControlledTransportTest` | 34 | passed, 0 failed |
| **Total** | **125** | **passed, 0 failed, 0 skipped** |

## Deliberately out of scope / remaining gaps

- **Android transport (`A15` real work):** no HTTPS client, TLS/certificate verification, redirect
  refusal at the socket layer, proxy behavior, DNS pinning, or real socket/coroutine cancellation.
  The executor *requires* these properties; the fake transport only models the policy and fault
  shapes.
- **Redirect responses:** no fixture case models a 3xx response; the bounded executor refuses
  any 3xx as `network` without reading its body, but real socket-level refusal and DNS/proxy
  behavior still require a controlled Android transport test.
- **Keystore, durable storage, and app integration:** no Android Keystore credential storage,
  backup exclusion, unreadable-keystore recovery, durable transactional routing store, A14
  coordinator wiring, reader/settings UI, or main-thread delivery guards.
- **Live vendors (`A20`):** no real payloads, credentials, accounts, quotas, or German-to-English
  checks. All responses are controlled fakes.
- **Acceptance:** this proof is not evidence that `A15` or `EA04` is complete, and it claims no
  device, staging, or release qualification. Independent review is required.
