# Android source-access proof (A02 feasibility slice)

Status: implemented proof slices (classifier + bounded identity + transactional erasure/lifecycle); locally verified 2026-12-08 with Temurin 21.0.13.1+2 using
`--release 17 -Xlint:all -Werror` (`AccessClassifierTest`: `54 passed, 0 failed`;
`BoundedIdentityTest`: `32 passed, 0 failed`; `TransactionalErasureTest`: `12 passed, 0 failed`).
Independent re-review accepted the transactional erasure and bounded identity/classifier JVM proofs (`antigravity/gemini-4-hydrogen`, verdict `ACCEPT`, zero remaining findings); candidate-integrated Android runtime work remains.
The A02 story is still incomplete and this module is not production host code.

## Purpose

A02 requires a native access/deletion state machine that erases Leaf data only on documented
positive deletion evidence. Provider behavior is Android-specific, but the evidence decision is
not. This module isolates that decision in plain Java so its safe precedence can be reviewed and
tested before candidate-integrated runtime work after A01.

The classifier answers one question for one stored document reference: is the reference readable,
temporarily unavailable, permission-lost, or positively confirmed deleted? Only confirmed deletion
permits erasing the library record and progress. Every ambiguous outcome preserves both.

## Scope and boundaries

In scope:

- Plain JVM Java 17 classifier (`--release 17 -Xlint:all -Werror`), no Android imports and no
  external dependencies.
- The four required A02 states: readable, temporarily unavailable, permission lost, and confirmed
  deleted.
- Explicit evidence kinds for authoritative deletion versus ambiguous missing, null query/open
  descriptor results, exception, offline, moved, revoked-grant, stale/future-generation,
  ownership-ambiguous, and unknown evidence.
- Internal trust gating: the public/default classifier trusts no provider for permanent deletion;
  only a package-private test-only factory is narrowly pinned to the exact synthetic authority.
- Exact stable `content://` URI and provider-authority consistency checks without broad host
  normalization, plus current-generation and confirmed-ownership binding checks.
- Executable JVM tests that run without Gradle, Maven, a device, or a network connection.

Out of scope (deliberately not modeled or claimed):

- Real providers (`ContentResolver`, `DocumentsProvider`, `DocumentFile`, local storage, removable
  storage, and cloud provider authorities).
- SAF intents (`ACTION_OPEN_DOCUMENT`, `ACTION_VIEW`, `ACTION_SEND`), persisted URI grants
  (`takePersistableUriPermission`), and picker re-authorization flows.
- Real devices, emulators, `adb`, UI, databases, sessions, or reboot / process-death grant
  persistence. No pretend reboot is included.
- Real Android transactional storage, real `ParcelFileDescriptor` / `DocumentsProvider` streaming,
  and external-EPUB pre/post SHA-256 verification on device.
- Copying, modifying, moving, or deleting original EPUB files.
- Enabling absence-based erasure for any real provider.

## Evidence model

Deletion trust is never supplied by callers in `AccessQuery` or `AccessObservation`. The public
constructor `new AccessClassifier()` trusts **no** provider for permanent deletion. Only the
package-private `AccessClassifier.forControlledTestProvider()` trusts the single exact synthetic
authority `org.leafreader.test.controlled` to model a controlled test fixture, not a claim about
any Android OEM, removable-storage, or cloud provider. Real providers remain unable to confirm
deletion on both the default classifier and the controlled test classifier; A05 provider evidence
and independent review must add any future production rule.

| Evidence kind | Classification | Record | Reason |
| --- | --- | --- | --- |
| `READABLE` | `READABLE` | preserve | `READABLE` |
| `AUTHORITATIVE_DELETION`, current generation, exact authority + `content://` URI, ownership confirmed, controlled test classifier on exact `org.leafreader.test.controlled`, unanimous | `CONFIRMED_DELETED` | erase | `CONFIRMED_DELETION` |
| `AUTHORITATIVE_DELETION` on default classifier or any non-pinned/real provider, alone | `TEMPORARILY_UNAVAILABLE` | preserve | `ABSENCE_AUTHORITY_UNVERIFIED` |
| `AUTHORITATIVE_DELETION` stale/future generation, misbound authority/URI, or ownership unconfirmed, alone | `TEMPORARILY_UNAVAILABLE` | preserve | `STALE_EVIDENCE`, `OWNERSHIP_AMBIGUOUS`, or `CONTRADICTORY_EVIDENCE` |
| `NULL_RESULT` | `TEMPORARILY_UNAVAILABLE` | preserve | `NULL_RESULT` |
| `FILE_NOT_FOUND` | `TEMPORARILY_UNAVAILABLE` | preserve | `FILE_NOT_FOUND` |
| `EXISTS_FALSE` | `TEMPORARILY_UNAVAILABLE` | preserve | `EXISTS_FALSE` |
| `MISSING_ROW` | `TEMPORARILY_UNAVAILABLE` | preserve | `MISSING_ROW` |
| `PROVIDER_EXCEPTION` | `TEMPORARILY_UNAVAILABLE` | preserve | `PROVIDER_ERROR` |
| `OFFLINE` | `TEMPORARILY_UNAVAILABLE` | preserve | `OFFLINE` |
| `MOVED` | `TEMPORARILY_UNAVAILABLE` | preserve | `MOVED` |
| `REVOKED_GRANT` | `PERMISSION_LOST` | preserve | `PERMISSION_REVOKED` |
| `UNKNOWN` | `TEMPORARILY_UNAVAILABLE` | preserve | `UNKNOWN_EVIDENCE` |
| no observations | `TEMPORARILY_UNAVAILABLE` | preserve | `NO_EVIDENCE` |

`NULL_RESULT` (a `null` `Cursor` from `ContentResolver.query(...)` or a `null` descriptor/stream
from `openFileDescriptor(...)` / `openInputStream(...)`), `FileNotFoundException`,
`DocumentFile.exists() == false`, and a missing provider row are separate evidence kinds because
Android can produce each without proving deletion. AndroidX's existence helper also returns false
when its query throws, so none of these signals may erase progress.

## Safe precedence

1. **Query authority and URI must be strictly consistent.** `query.documentUri()` must start with
   exact lowercase `content://`, contain no whitespace, include a non-empty path after the
   authority, and carry an exact authority token (no `/`, `?`, `#`, `@`, or `:`) equal to
   `query.providerAuthority()` with no host normalization, case folding, trimming, or prefix
   matching. Any mismatch preserves the record as `TEMPORARILY_UNAVAILABLE` / `OWNERSHIP_AMBIGUOUS`.
2. **Erasure is unanimous and narrow.** Every observation must be a current-generation,
   exact-provider, exact-document, ownership-confirmed `AUTHORITATIVE_DELETION` on an
   internally trusted authority. One mixed, stale, future-generation, unbound, or unverified
   observation retains the record.
3. **Non-deletion precedence is permission lost, then readable, then unavailable.** A current
   `REVOKED_GRANT` wins over `READABLE` so contradictory `READABLE` + `REVOKED_GRANT` resolves
   safely to `PERMISSION_LOST` (`CONTRADICTORY_EVIDENCE`, `canOpen() == false`,
   `requiresUserReauthorization() == true`). Readable otherwise wins over unavailable evidence.
4. **Contradictions never erase.** If deletion evidence is mixed with readable, revoked, offline,
   null-result, provider-error, missing, unknown, stale/future, or unbound evidence, the state
   falls back to the safe non-deletion category and the reason is `CONTRADICTORY_EVIDENCE`.
5. **Generation and ownership are exact binding checks.** An observation is usable only when its
   `generation` equals the query generation (both past and future generations are rejected as
   `STALE_EVIDENCE`), its `providerAuthority` and `documentUri` equal the query's exact values, and
   `ownershipConfirmed` is true.
6. **Public/default classifier and real providers cannot establish absence.** An
   authoritative-looking deletion signal on `new AccessClassifier()` or for any real/unrecognized
   provider authority is recorded as `ABSENCE_AUTHORITY_UNVERIFIED` and retains.

Because only `CONFIRMED_DELETED` returns `eraseRecordAndProgress() == true`, none of the precedence
choices above can delete data by accident. `AccessDecision.preserveRecord()` is the inverse, and
`requiresUserReauthorization()` is true only for `PERMISSION_LOST`.

## Bounded EPUB identity slice (`org.leafreader.spike.sourceaccess.identity`)

Status: implemented plain-JVM proof slice (pending independent review and candidate-integrated
Android runtime work). This distinct slice sits beside the intact classifier package above without
modifying the 7 classifier source files or `AccessClassifierTest`.

### What this slice proves

- **Bounded streaming SHA-256 (`BoundedSha256Fingerprinter`)**: reads non-seekable, unknown-length
  `InputStream`s using a single fixed-size `byte[]` scratch buffer (wiped in `finally`), never
  buffering the stream and never writing copies or fixtures to disk.
- **Inclusive cap with overflow-safe one-byte probe and untrusted sizes**: enforces an inclusive
  `maxBytes` cap by reading up to `maxBytes` and probing one additional byte at exact capacity
  (`-1` -> `OK`, any extra byte -> `LIMIT_EXCEEDED` without draining the rest of the stream,
  saturating reported `bytesRead` at `Long.MAX_VALUE` if an overrun probe occurs at
  `Long.MAX_VALUE`). Never calls `available()`, `mark()`, `reset()`, or `skip()`, and never trusts
  provider-reported sizes.
- **Cooperative cancellation and guaranteed cleanup**: checks `CancellationSignal` before, during,
  and after reading; always closes the stream in `finally`; fails closed (`CLOSE_ERROR`) if
  `close()` throws on an otherwise clean pass; preserves primary failure status (`LIMIT_EXCEEDED`,
  `CANCELLED`, `READ_ERROR`) on secondary close errors; remains stateless and reusable after any
  failure.
- **Safe fixed diagnostics and sanitized `toString()`**: fixed static error messages and explicit
  `toString()` implementations on every value/result type (`ContentFingerprint`,
  `FingerprintResult`, `LibraryIdentityRecord`, `CandidateIdentity`, `IdentityDecision`) format
  only status, counts, safe enums, and numerics - omitting synthetic SHA-256 hashes, book IDs, raw
  URIs, filenames, package ID hints, stream content, and underlying exception messages.
- **Read-only identity conflict/confirmation evaluator (`IdentityEvaluator`)**: distinguishes
  same-source unchanged, identical bytes at distinct sources, changed bytes at the same source, and
  different content sharing an optional exact non-blank `packageIdHint`. Decisions only raise
  conflicts or confirmation requirements (`hasIdentityConflict()`,
  `requiresExplicitReplacementApproval()`, `requiresReferenceChangeConfirmation()`) and never grant
  EPUB validity, reader access, or automatic replacement.

### Identity decision rules

| Case | Outcome (`IdentityDecision.Kind`) | Duplicate? | Conflict / confirmation | Existing entry & progress |
| --- | --- | --- | --- | --- |
| Same source, identical bytes | `IDENTICAL_SAME_SOURCE` | yes | no identity conflict (separate publication validation still required) | untouched |
| Distinct source, identical bytes | `DUPLICATE_CONTENT_AT_DISTINCT_SOURCE` | yes | ask before changing existing reference | untouched |
| Same source, changed bytes | `SOURCE_CONTENT_CHANGED` | no | explicit replacement approval + separate publication validation required | untouched |
| Distinct source, different bytes, matching exact `packageIdHint` | `PACKAGE_REPLACEMENT_CANDIDATE` | **no** | explicit Replace / Add separately / Cancel + separate publication validation | untouched |
| Distinct source, different bytes, absent/non-matching `packageIdHint` | `DISTINCT_NEW_BOOK` | no | no identity conflict (separate publication validation still required) | untouched |

`packageIdHint` is an optional exact non-blank `String` used purely as a non-authoritative identity
hint, matched by exact string equality with no trimming, case folding, or normalization. There is
no caller-asserted trust flag. A same-package-hint match with different bytes is never classified as
a content duplicate and never auto-replaces.

### Same-byte, TOCTOU, and downstream validation gaps

1. **Single-pass same-byte scope (TOCTOU gap):** a `ContentFingerprint` attests **only** to the
   exact bytes consumed during the single bounded stream pass that produced it. It must **never**
   be equated with the content of an independently reopened stream from the same Android
   `content://` URI, because the underlying document can change between opens. Android integration
   (`A02`/`A08`/`A09`) must either:
   - **Bind to a single pass (preferred):** compute the bounded SHA-256 on the exact same bounded
     stream pass that feeds publication validation and transient session loading (without writing a
     disk copy), so the validated/opened bytes are cryptographically identical to the fingerprinted
     bytes; or
   - **Revalidate on reopen:** if the URI must be reopened for validation or session loading,
     recompute the bounded SHA-256 during that reopened pass and verify it equals the expected
     `ContentFingerprint` before activating the session, failing closed (`SOURCE_CONTENT_CHANGED`)
     on any mismatch.
2. **Downstream publication validation gap:** this slice does **not** parse ZIP/OCF/OPF containers,
   verify EPUB structural validity, extract `dc:identifier`, or authorize reader access or library
   replacement. Even when `IdentityDecision.hasIdentityConflict()` is `false`
   (`IDENTICAL_SAME_SOURCE` or `DISTINCT_NEW_BOOK`), callers must still perform separate real
   publication validation (and explicit user replacement/reference-change approval whenever flagged)
   before opening a book or mutating library state. Matching bytes across two sources prove only
   byte equality for those passes, not that the bytes are a valid EPUB.

## Transactional erasure/session lifecycle slice (`org.leafreader.spike.sourceaccess.erasure`)

Status: implemented plain-JVM proof slice (pending independent review and candidate-integrated
Android runtime work). This slice adds new source/test files only; it does not modify the existing
classifier/identity source files or existing tests.

### What this slice proves

- **Transactional store boundary**: `TransactionalStoreBackend` / `InMemoryTransactionalLibraryStore`
  support atomic multi-step commit/rollback, deterministic commit-failure injection, and restart
  snapshot/restore. Snapshots deep-copy persisted records and drop in-memory active sessions.
- **Safe import lifecycle**: identical `contentSha256` preserves the existing record and progress
  (`DUPLICATE_PRESERVED`). A different fingerprint colliding with an existing `documentUri` or
  non-null `packageIdHint` requires explicit confirmation (`NEEDS_REPLACEMENT_CONFIRMATION`) and
  preserves progress/sessions until confirmed.
- **Confirmed replacement**: atomically invalidates active reader/translation sessions, increments
  `accessGeneration`, updates source identity fields, and resets progress/locator to `0%`/`null`.
  Injected commit failure rolls back with no partial state.
- **Session invalidation and late-write rejection**: `commitLocatorWrite` (reader-only) and
  `commitTranslationResult` (translation-only) reject stale/missing/generation-mismatched/wrong-kind
  sessions. Translation commits never persist translation text.
- **Erasure only on confirmed deletion**: `SourceLifecycleCoordinator.revalidate(...)` uses the
  classifier decision. Non-`CONFIRMED_DELETED` outcomes preserve record/cover/progress. Only
  confirmed deletion atomically erases record/cover/progress and invalidates active sessions.
- **Manual remove**: `removeFromLeaf` requires explicit confirmation, invalidates sessions, and
  erases record/cover/progress without touching source bytes.
- **Restart + re-import**: after confirmed erasure (or manual removal) and a simulated restart,
  re-importing identical bytes creates a fresh `0%` record (`savedLocator == null`) with no
  resurrected progress.
- **Redaction**: `ErasureRecord.toString()` and `ActiveSessionHandle.toString()` omit URIs,
  locators, paths, session IDs, book IDs, and content hashes.

### What this slice does not prove

- Real Android storage transactions, Room/SQLite, SAF grants, process death, reboot, or device
  provider behavior.
- Real session UI, translation runtime, reader rendering, or background services.
- Real file deletion; original EPUB bytes are never modified/moved/deleted by this proof.

## Source layout

- `src/main/java/org/leafreader/spike/sourceaccess/` - classifier and value types (intact).
  - `AccessClassifier.java` - exact URI/authority binding, internal test-only trust gate, and
    precedence classification.
  - `AccessState.java`, `DecisionReason.java`, `AccessDecision.java` - outcomes.
  - `EvidenceKind.java`, `AccessObservation.java`, `AccessQuery.java` - evidence input.
- `src/main/java/org/leafreader/spike/sourceaccess/identity/` - bounded EPUB identity slice (intact).
  - `BoundedSha256Fingerprinter.java`, `CancellationSignal.java`, `ContentFingerprint.java`,
    `FingerprintResult.java` - bounded streaming SHA-256 proof.
  - `IdentityEvaluator.java`, `IdentityDecision.java`,
    `LibraryIdentityRecord.java`, `CandidateIdentity.java` - read-only identity conflict/confirmation
    evaluator with optional non-authoritative `packageIdHint`.
- `src/main/java/org/leafreader/spike/sourceaccess/erasure/` - transactional erasure/session proof.
  - `ErasureRecord.java`, `ActiveSessionHandle.java`, `SessionKind.java`, `SessionWriteOutcome.java`.
  - `RevalidationOutcome.java`, `ImportOutcome.java`.
  - `TransactionalStoreBackend.java`, `StoreSnapshot.java`, `InMemoryTransactionalLibraryStore.java`.
  - `SourceLifecycleCoordinator.java`.
- `src/test/java/org/leafreader/spike/sourceaccess/AccessClassifierTest.java` - classifier tests
  (intact regression suite).
- `src/test/java/org/leafreader/spike/sourceaccess/identity/BoundedIdentityTest.java` - plain-JVM
  identity tests using ordinary in-memory toy bytes.
- `src/test/java/org/leafreader/spike/sourceaccess/ControlledClassifierTestBridge.java` - test-only
  same-package bridge exposing the package-private controlled classifier factory.
- `src/test/java/org/leafreader/spike/sourceaccess/erasure/TransactionalErasureTest.java` - plain-JVM
  transactional erasure/session lifecycle tests.
- `scripts/build.ps1` - compile main sources with `--release 17 -Xlint:all -Werror`.
- `scripts/test.ps1` - compile main and test sources with `--release 17 -Xlint:all -Werror`, then
  run `AccessClassifierTest`, `BoundedIdentityTest`, and `TransactionalErasureTest`.

## Build and test commands

Requires a JDK 17 or newer. No Gradle, Maven, package download, Android SDK, or network access is
needed. Set `JAVA_HOME` for the current shell; do not hard-code a machine-specific path in the
repository.

```powershell
$env:JAVA_HOME = "<path to a JDK 17+ installation>"
.\scripts\build.ps1
.\scripts\test.ps1
```

Equivalent direct commands from this directory:

```powershell
$sources = @(Get-ChildItem src\main\java, src\test\java -Recurse -Filter *.java |
    Select-Object -ExpandProperty FullName)
& "$env:JAVA_HOME\bin\javac.exe" --release 17 -Xlint:all -Werror -encoding UTF-8 -d out $sources
& "$env:JAVA_HOME\bin\java.exe" -cp out org.leafreader.spike.sourceaccess.AccessClassifierTest
& "$env:JAVA_HOME\bin\java.exe" -cp out org.leafreader.spike.sourceaccess.identity.BoundedIdentityTest
& "$env:JAVA_HOME\bin\java.exe" -cp out org.leafreader.spike.sourceaccess.erasure.TransactionalErasureTest
```

`out/` is already ignored by the repository root `.gitignore`. The test runner prints one line per
case and exits non-zero on any failure.

Local verification on 2026-12-08: `.\scripts\build.ps1` and `.\scripts\test.ps1` with Temurin
21.0.13.1+2 (`--release 17 -Xlint:all -Werror`) compiled all sources with zero warnings and
reported `AccessClassifierTest`: `54 passed, 0 failed`, `BoundedIdentityTest`: `32 passed, 0
failed`, and `TransactionalErasureTest`: `12 passed, 0 failed` (saved to [`release-artifacts/android-spike/a02-transactional-erasure-2026-12-08/test-output.txt`](../../release-artifacts/android-spike/a02-transactional-erasure-2026-12-08/test-output.txt)), and passed independent re-review (`antigravity/gemini-4-hydrogen`, verdict `ACCEPT`). This is a plain-JVM unit result only;
it is not real-provider, device, reboot, persistence, real Android `ParcelFileDescriptor`/
`DocumentsProvider` streaming, external-EPUB pre/post SHA-256, EPUB publication-validation, or
integration evidence.

## Usage shape

```java
AccessDecision decision = new AccessClassifier().classify(
        new AccessQuery(providerAuthority, documentUri, generation, observations));

if (decision.eraseRecordAndProgress()) {
    // Only a transactional coordinator/runtime may erase record/cover/progress and invalidate sessions.
}
```

The caller owns observation collection, generation increments, and the later Android runtime work.
This module only proves the safe decision and a plain-JVM transactional lifecycle boundary.

## A02 remainder

Runtime and instrumentation work still required before A02 can pass:

- Exercise real `ACTION_OPEN_DOCUMENT` (single and multiple), `ACTION_VIEW`, and `ACTION_SEND`,
  with read-only `takePersistableUriPermission` and temporary-grant recovery through the picker.
- Read non-seekable pipe descriptors and unknown-size provider streams without copying originals;
  verify bounded content fingerprints, pre/post SHA-256 hashes of external fixtures, and zero
  app-private EPUB copies.
- Build the controlled test `DocumentsProvider` that emits revoked permission, null query/open
  results, query exceptions, moved files, offline providers, and definitive deletion, then wire
  these observations into the classifier through candidate-integrated runtime code.
- Record provider-by-provider evidence findings for local device storage, removable storage where
  available, and real cloud providers. Explicitly report any provider with no trustworthy deletion
  signal.
- Revalidate on foreground/library entry and before open with stale-generation rejection; test
  delete-while-reading, injected late locator writes, session invalidation, and transactional
  record/cover/progress erasure.
- Verify real device/emulator restart/reboot and process-death grant persistence, then re-add
  identical bytes and confirm a fresh `To read` (`0%`) entry with no resurrected progress.
- Keep absence capability disabled for real providers until A05 records verified evidence and an
  independent review accepts the provider-specific rule.
- Integrate only after A01/A05 select a host and the production contract exists. This slice does not
  select a host, engine, database, or UI.