# Android A14 Host-Independent Translation Routing Proof

Minimal pure Kotlin/JVM feasibility module for Leaf's `A14` cloud-translation routing core, built independently of Android host selection (`EA01`), Keystore, Reader integration, UI, and live vendor networking.

## Scope

- Implements the host-independent routing state machine in `org.leafreader.translation.routing`:
  - [TranslationRoutingTypes.kt](src/main/kotlin/org/leafreader/translation/routing/TranslationRoutingTypes.kt)
  - [TranslationRoutingContracts.kt](src/main/kotlin/org/leafreader/translation/routing/TranslationRoutingContracts.kt)
  - [CloudTranslationCoordinator.kt](src/main/kotlin/org/leafreader/translation/routing/CloudTranslationCoordinator.kt)
- Preserves desktop `TranslationCoordinator` / `CLOUD-TRANSLATION.md` semantics:
  - Initial unset `current` provider (`null`), rejecting local/retired provider IDs (`ollama`, `aws`) at the Android contract boundary.
  - Fixed exhaustion-only fallback scan (`microsoft` -> `zpk` -> `lara` -> `traduck` -> `deepl`), restarting from the first provider and skipping attempted, unconfigured, and already-exhausted candidates.
  - Persists the next `current` provider through the injected `TranslationStateStore` before attempting it, and keeps it current if that attempt stops on a non-exhaustion error.
  - At most one attempt per configured provider per explicit `translate` call; explicit manual `checkAvailability` is the only exhaustion recovery path (unknown/explicit failures preserve prior exhaustion).
  - Per-request selection/session validity (`SelectionValidity`) and `TranslationRequestContext.isCurrent()` checked before logical dispatch, before ZPK/Lara `Guten Tag.` diagnostic probes, before state commits, and before logical result acceptance.
  - Bounded selection admission (non-blank, `<= 5,000` chars) and bounded output (non-blank, `<= 20,000` chars).
  - Zero persistence or logging of selected or translated text, credentials, or raw exception causes.

## Concurrency, Store Ownership, and Error Boundaries

- **Short critical section (no locks across suspension):** `CloudTranslationCoordinator` linearizes all synchronous state transitions—epoch increments, cancellation, `onAccountSaved` / `onAccountRemoved` / `setCurrentProvider` mutations, configuration/revision checks, store commits, progress updates, and logical result acceptance—inside one short `synchronized` critical section. The coordinator lock is **never** held across suspending `CloudTranslationAdapter` calls.
- **Logical dispatch/commit vs Android transport and UI delivery:**
  - The coordinator guards before logical dispatch and passes a live `TranslationRequestContext` into the adapter (which ZPK/Lara adapters must check via `isCurrent()` immediately before dispatching the fixed `Guten Tag.` diagnostic probe). Once the lock is released for adapter execution, stopping an in-flight HTTP request requires real transport/socket cancellation in Android (`A15`); cancellation cannot retract bytes already sent.
  - The coordinator atomically linearizes post-adapter validation, conditional store commit, progress completion, and logical result acceptance. On Android (`A16`/`A17`), the UI layer must still verify active session/selection/lifecycle validity before rendering a returned result on the main thread.
- **Store ownership / atomic conditional-write contract:**
  - *Recommended integration:* Route all routing-state and account-lifecycle mutations through `CloudTranslationCoordinator` so its critical section owns all writes.
  - *Direct external store writes:* If another native Android component mutates account state directly in `TranslationStateStore`, every account save/replace/remove must atomically increment `getAccountRevision(provider)`, and `setAvailabilityIfRevisionMatches` must check configured state + `expectedAccountRevision` atomically with the write (e.g., in a single SQLite transaction). The coordinator observes isolated pre-commit store revision changes even when the coordinator epoch does not change.
- **Privacy-safe exception normalization:**
  - Unexpected `Exception`s from `TranslationStateStore` normalize to `CloudFailureCode.STORAGE` (`cause == null`, message `"storage"`); store `CloudTranslationFailure`s (`STORAGE`, `NOT_CONFIGURED`) are preserved.
  - Unexpected `Exception`s from `CloudTranslationAdapter` normalize to `CloudFailureCode.SERVICE_ERROR` (`cause == null`, message `"service_error"`); domain `CloudTranslationFailure`s are preserved (or converted to `CANCELLED` if the operation was invalidated).
  - Coroutine `CancellationException` while invalidated by coordinator/selection/revision state surfaces as `CloudFailureCode.CANCELLED`; coroutine cancellation while still logically valid cleans up active state and propagates a privacy-safe `CancellationException("cancelled")` so structured concurrency is preserved.
  - JVM `Error`s are never caught or suppressed.

## Running the Tests

The module references the shared `tests/fixtures/cloud-translation-routing.json` fixture by explicit path rather than copying or forking it.

From `android/translation-routing-proof` on Windows PowerShell (with `JAVA_HOME` pointing to JDK 17+ or the spike JDK 21):

```powershell
$env:JAVA_HOME = '<path-to-jdk-21>'
.\gradlew.bat test --offline -PcloudTranslationRoutingFixture='<repository-root>\tests\fixtures\cloud-translation-routing.json' --rerun-tasks
```

## Out of Scope / Remaining A14–A15 Gaps

- Real Android Keystore (`AES/GCM`) encryption, backup exclusion, and unreadable-keystore recovery UI.
- Durable SQLite / transactional state persistence (this proof uses a test-only `InMemoryTranslationStateStore`).
- Native HTTPS provider adapters (`A15`), TLS/redirect denial, real HTTP/socket cancellation wiring, timeouts, response byte caps, and real-account qualification (`A20`).
- Reader integration, main-thread UI delivery guards, Settings/Reader UI (`A16`/`A17`), and host selection (`EA01`).
