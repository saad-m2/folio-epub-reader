# Cloud translation routing conformance fixture

`cloud-translation-routing.json` is a language-neutral routing matrix for the desktop and Android translation coordinators. It contains synthetic German selection text only: no CFI, book metadata, credentials, tokens, or live provider responses.

## Schema

- `providerOrder` / `providers`: the fixed five-provider order and stable IDs (`microsoft`, `zpk`, `lara`, `traduck`, `deepl`).
- `diagnosticPhrase`: the one fixed probe sentence (`Guten Tag.`) authorized after an unclear ZPK/Lara failure.
- `cases[].setup`: initial `current`, `configured`, and persisted `availability` (`available`, `exhausted`, `unknown`).
- `cases[].adapterScript`: queued adapter outcomes per provider. `translate` outcomes are `success`, a normalized failure code, or `ambiguous` with a `diagnostic` result. `checkAvailability` outcomes are availability states or a normalized failure code.
- `cases[].steps`: ordered `translate` or `checkAvailability` actions and their expected result, error code, or recovered state. A step may also assert partial `availability` after it runs. `translate` actions may declare `invalidateSelectionDuringAttempt` or `invalidateBeforeDiagnostic` to model the selection becoming stale at that moment.
- `cases[].expect`: adapter attempt order with the current provider observed before each attempt, diagnostic probes, final current provider, final availability, and `silent` (configured providers that must receive no adapter operation).

## Conformance rules

- `ambiguous` is evaluated at the adapter boundary and is only valid for `zpk` and `lara`. A conforming adapter performs one fixed `Guten Tag.` probe after an unclear failure: an unclear probe becomes `exhausted`; a successful probe preserves the original `service_error`; an explicit probe failure stays that failure. Vendor HTTP status/body mapping belongs in separate adapter tests.
- The diagnostic probe runs only while the operation is still current: `isCurrent` is checked before the probe. A stale selection cancels without sending the probe and without recording a diagnostic.
- Validity is per request. Invalidation during one `translate` call surfaces as `cancelled` and must not leak into a later request or change the current provider.
- Every declared adapter outcome must be consumed. An operation that was not declared is a failure; intended non-attempts are listed in `expect.silent`, not left as quietly unused scripts.
- Synthetic success text is visibly labelled (`Synthetic English: ...`) so a translation result can never be mistaken for the diagnostic probe.
- `exhausted` falls back in fixed provider order, restarting from the first provider and skipping attempted, unconfigured, and already-exhausted candidates. Manual availability checks keep a persisted `exhausted` state when the probe is `unknown` or fails with an explicit error, and a successful probe restores eligibility.

## Kotlin consumer

1. Copy or resource-link the JSON into the Android test source set without changing its content.
2. Parse it with any JSON library (for example `kotlinx.serialization`, Moshi, or Gson) into small data classes matching the schema.
3. For each case, construct the native coordinator with the case's `current`, `configured`, and `availability` state. Queue the declared adapter outcomes on fake adapters keyed by provider ID.
4. Run `steps` in order. Assert each expected result/error/recovered state and any per-step availability, then assert `expect.attempts` (including `currentBeforeAttempt`), `expect.diagnostics`, `expect.current`, `expect.availability`, and that `expect.silent` providers were never called.
5. Assert every queued adapter outcome was consumed, and fail on any undeclared adapter operation.
6. Keep the fixture read-only in the Android test and do not add vendor credentials or recorded live responses to it.

The desktop consumer is `tests/cloud-translation-routing-conformance.test.ts`, which drives the real `TranslationCoordinator` and `TranslationStore` and resolves the fixture with `import.meta.url`.
