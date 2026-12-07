# Android architecture spike

Status: the [Candidate A diagnostic](../../android/candidate-a/README.md) ran on Android 16. The startup guard blocked the forced legacy connection. One bundled EPUB opened through the shared adapter, and its frames passed the direct bridge check. Styling, native selection, semantic location capture, and closing and reopening the fixture were exercised. Broader isolation checks and architecture qualification remain pending. The [architecture proposal](ANDROID-PROPOSAL.md) owns the alternatives and safeguards. The [product requirements](../product/ANDROID-REQUIREMENTS.md) own behavior and scope.

## Decision to make

Can Leaf retain its epub.js adapter on Android with publication isolation, durable original-file access, bounded resource use and a reliable mobile reading experience? If so, which host arrangement achieves that with the least ongoing custom integration? If not, does a small Kotlin/Readium implementation pass the same applicable checks?

Evaluate candidates in this order, stopping investment in a failed arrangement rather than completing its UI:

1. **A: Capacitor shell and epub.js in one WebView.** Test the expected reuse advantage first. A working screen with an exposed bridge is a failure.
2. **B: A separate trusted reader WebView containing epub.js.** The Capacitor app bridge stays outside it. Only a narrowly scoped trusted reader-control channel connects native services and reader code; publication frames remain unprivileged. Try this if A cannot satisfy isolation without extensive changes. Measure the extra memory, event routing, selection/focus and lifecycle work. If Capacitor becomes merely a redundant second shell, compare a minimal native shell around the same reader before recommending B.
3. **C: Kotlin UI and the established Readium EPUB navigator.** Evaluate if A/B fail or need ongoing host/engine surgery. Use a pinned stable toolkit release; do not choose experimental navigator APIs merely because they use Compose. Test Leaf's restrictions explicitly, including original-file access without persistent copying, both reading modes, selection, restoration and network/script behavior.

Do not build three full apps. Use one shared fixture/evidence specification, a minimal implementation per attempted candidate, and a recorded reason for each transition. The experiments compare required behavior, not identical internals: A/B must prove the existing adapter's DOM integration, while C uses real Readium APIs for selection, styling and semantic restoration without being required to expose epub.js DOM or CFIs. Storage-provider ambiguity is a shared Android constraint; an engine switch is not a remedy for missing deletion evidence.

## Timebox and scope

Allocate an initial **3-5 engineering days after prerequisites are ready**. Aim to answer the isolation question and run the surviving candidate through a small real-reader slice. This is a stop-and-assess timebox, not a promise to pass every gate. Do not pre-allocate time for a full Readium port or physical-device qualification within it.

At expiry, deliver evidence already obtained and one specific next action: proceed after all architecture gates pass, extend a named unresolved experiment with a bounded estimate, test another candidate, or stop. A build blocked by SDK/device access is incomplete, not a failed architecture. A failed security boundary is a failed candidate even if other experiments are incomplete.

Build only: native document access, transient publication transport, the actual reader/adapter, minimal appearance/mode controls, a persisted locator checkpoint, and a fake translation operation with a simple result surface. Use minimal transactional storage for the persistence experiments; choosing Room and designing the final schema are not prerequisites.

Exclude the polished library/settings UI, font catalog/download manager, real translation credentials/providers, update flow, local inference, Bluetooth and shared-package extraction. Sample a bundled and a local test font to exercise styling/reflow. Stub translation tests do not count as cloud-provider qualification. Brief background translation behavior remains undecided; do not implement a background service or infer authorization from this spike.

## Preparation and reproducibility

- Work under `android/` in an isolated development checkout when implementation begins. Include the current proposal/requirements in the checkout; uncommitted root documents are not automatically carried into another worktree.
- Use a separate application ID and disposable emulator/app data. Never use the owner's real library, provider accounts or production signing key. Synthetic originals live outside app-managed storage and are hashed before/after ownership tests.
- Record commit, dependency/patch versions, JDK/SDK/Gradle/Node versions, min/target/compile SDK, device model/RAM, OS API, WebView package/version and build configuration. Inspect the exact pinned bridge source and license/dependency provenance. Pin dependencies; record and reproduce the installed WebView version rather than assuming the app controls its updates.
- Cover Android 12 and the latest stable Android release available at execution, plus phone and tablet widths. Emulators establish early behavior. Before accepting the architecture, obtain physical phone and tablet evidence, including a representative lower-memory device. Record the actual matrix and gaps; an emulator does not qualify touch selection, TalkBack or memory behavior on a phone.
- Keep fixture generators, runner instructions and sanitized results reviewable in the repository. Put raw logs, captures and measurements under the already-ignored `release-artifacts/android-spike/`. Evidence records use fixture IDs and metrics, never private paths, credentials or user book/translation text. Any additional generated outputs need ignore rules before creation.
- Record exact build/install/test commands once the scaffold exists. No commands or expected outputs here are claimed to have run.

## Experiment 1: isolation and real reader access

This is the first stop/go test. Use a tiny EPUB with known text, a local image and CSS, then run the actual candidate reader integration for styling, selection and semantic location capture. Draw the concrete trust boundary in the evidence: native services, trusted shell, trusted reader context, publication frames and resource routes. Name every channel, its caller validation and its allowed operations.

Test the normal pinned host, missing modern bridge support and bridge-registration failure/fallback. If feature/failure conditions cannot be produced naturally, use isolated harness fault injection and distinguish that evidence from device behavior. The shipping arrangement must reject unsupported configurations before exposing book content; test-only changes do not count as the production solution.

Use synthetic fixtures for inline/external scripts, event handlers, nested frames, attempted parent/native calls, remote CSS/images/fonts, local/content/file destinations, redirects, unexpected navigation and downloads. Observe native call counters and denied/attempted resource requests as well as successful traffic. Include a legitimate trusted-app call as a positive control so a disconnected bridge cannot falsely pass.

Inspect publication-frame globals from trusted instrumentation to establish **absence of the app bridge**, independently of whether scripts run or calls are rejected. Test same-origin parent access and document creation/navigation paths. Assert zero publication script execution, zero publication-authorized privileged calls and zero unauthorized outbound/local resource access. Keep scripts disabled in the real reader; any isolated diagnostic variant must be labeled and cannot replace the real-configuration test.

At the same time, demonstrate native long-press selection, styling and semantic-location capture with the actual reader. For A/B, simply removing same-origin DOM access or replacing the adapter with a mock cannot pass. For C, use its real engine interfaces and inspect the pinned navigator's frame/channel implementation. For B/C, inspect reader channels just as rigorously as the Capacitor bridge: they must not recreate a general app API in publication frames.

**Pass:** all boundary assertions and real reader operations succeed in the tested arrangement, including fail-closed behavior for unsupported bridge configurations. **Fail:** bridge presence in book frames, unexpected resource access, publication script execution, lost required DOM functionality, or a solution requiring unrestricted native calls. Record any patches and supported extension points. Move to B/C if correction needs a persistent framework fork, disabling safeguards, or substantial replacement of reader internals; do not call such a result a simple port.

## Experiment 2: source access, identity and deletion

Exercise Add books (single/multiple), Open with Leaf and Share to Leaf through real intents. Persist only read grants when offered. If an intent provides temporary access, use the picker to select the saved original before creating a lasting reference. Reopen after activity recreation, process death and device reboot. Include a provider whose metadata size is unknown and a stream without random access: Android providers can return a pipe for read-only access, so a file descriptor must not be assumed seekable. [Android document-provider contract](https://developer.android.com/reference/android/provider/DocumentsProvider).

Use a minimal library record and native state machine. Record provider/authority, grant type, locally available evidence, access-state classification and action for each fixture. Test the local device provider, removable storage where supported, and a controlled provider that simulates revoked permission, temporary failure, movement and definitive deletion. Qualify any real cloud-provider behavior separately; synthetic evidence does not establish its semantics.

Use the [proposal's deletion rules](ANDROID-PROPOSAL.md#file-ownership-memory-and-isolation). Revalidate on foreground/library entry and before open; reject stale validation results. Unknown/unavailable access retains entry and progress. Only a documented positive signal permits erasure. Simulate deletion while reading and late location writes; verify session invalidation, transactional cleanup and no progress recovery after restart and re-add of identical bytes. Also exercise same-content duplicate and changed-content replacement without treating the URI as the book fingerprint.

**Pass:** durable access works without persistent book copies, originals are unchanged, and state classification never erases progress on ambiguous evidence. Provider limitations are explicitly recorded, including which providers can establish deletion and when. **Fail:** copying books is required, grants are falsely assumed durable, ambiguous access erases progress, or stale work revives removed data. If no real provider offers reliable deletion evidence, report that practical product limitation explicitly; do not present a controlled-provider success as real automatic-deletion support.

## Experiment 3: bounded archive and resource handling

Start with small fixtures and enforce a conservative temporary compressed-input cap before increasing sizes. Compare bounded chunk transfer with a session-owned resource response only as needed; keep source URIs native. A response route must not accept arbitrary paths, expose other sessions, or persist a book/extracted cache. Re-run Experiment 1 against every new route.

Implement enforcement, not just profiling. Identify the component that bounds streamed input despite absent/incorrect size metadata, entry count, per-entry/cumulative actual expanded bytes, and decoded-image resources. Check declared sizes early, then cap actual output; count overflow and incorrect declarations as rejection cases. Run metadata validation and cover extraction through the guarded path. If an engine API allocates before its limits can be checked, stop and evaluate a different parsing/resource path rather than relying on a timer after the allocation.

Measure cold open, import/cover extraction, chapter navigation and close. Record native and WebView peak/retained memory, open/turn latency, resource counts and cancellation cleanup. Include an ordinary text book, long single chapter, image-heavy book, many-entry archive, highly compressible oversized chapter/cover, large decoded image, malformed archive and truncated/unknown-length stream. Construct fixtures safely and increase stress gradually in disposable profiles.

Use discovery runs to derive numeric supported-input and device budgets. Record them **before the final pass/fail runs**, with the intended lowest-memory supported device and a reason for headroom. Then test immediately below/at/above each limit and repeat at least 20 open/close cycles and 10 rotations. Require no unexplained upward trend in retained resources; document measurement noise and any retained cache. Cancel at multiple stages and verify another ordinary book opens after each rejection/cancellation.

**Pass:** frozen limits are enforced before oversized resources are fully allocated, ordinary supported inputs stay within measured budgets, and rejected input leaves a responsive app with released resources. **Fail:** compressed-size-only protection, post-allocation rejection, an unbounded provider read/decompression path, recurring memory growth, freezes or crashes at advertised limits. If budgets or low-memory-device evidence are missing, mark incomplete. Lower limits must still support a useful agreed corpus; do not silently narrow ordinary EPUB support to obtain a pass.

## Experiment 4: mobile reading, continuity and native intents

Run reflowable EPUB 2/3 fixtures with nested TOC, images, non-ASCII text and a long chapter. Check continuous scrolling and single/double-page modes with narrow-screen fallback. Test native selection handles and toolbar together with links, independent swipe/edge-tap switches and scrolling. Sample TalkBack traversal, large system text, Android Back and keyboard/insets early enough to expose a host-level incompatibility.

Capture semantic markers at the start, middle and end of several chapters. Rotate, resize, change font/size/margins and switch mode/layout; compare the restored passage to the marker rather than page numbers. Repeated or overlapping layout events must not overwrite the saved marker with an intermediate section start. There is no in-app orientation lock.

Persist a locator during reading and checkpoint on backgrounding. Declare the save interval and intended maximum checkpoint age before lifecycle runs; measure actual recovered position after abrupt kills at different times, activity recreation and return from screen lock/app switch. Normal launch opens the library; restoring an existing task resumes its book. Record any loss instead of assuming background callbacks always finish. Keep selection/translation text out of saved state.

A fake native translation operation starts only after explicit Translate and returns bounded plain text. Count calls for selection/startup/provider-choice events (zero), and cancel/invalidate on changed selection, book, session, provider or account. Delay responses deliberately to test stale-result suppression. A minimal expandable result surface with Copy tests selection/focus behavior without committing to visual design. Do not choose the unresolved brief-background request policy here.

**Pass:** supported reading modes, passage restoration, selection and sampled accessibility work on the recorded phone/tablet matrix, with quantified checkpoint behavior and explicit-only native requests. **Fail:** repeatable passage jumps, unusable selection/scrolling, inaccessible core reading, stale results or text persistence. Missing devices or unresolved unacceptable progress loss keep this gate incomplete.

If shared Windows reader code changes, run relevant regressions, type checks and the isolated Electron proof/corpus checks required by the [agent guidelines](../workflow/AGENT-GUIDELINES.md). Verify Windows retains its section-start rule. Avoid broad production changes just to make the disposable harness convenient.

## Evidence and architecture decision

For each experiment record: candidate/configuration, fixture and device IDs, exact procedure, expected result, observed result, metrics, artifact references, and **pass / fail / unrun** status. Unavailable hardware is unrun; a source-code argument is not a runtime pass. Preserve failures that caused a switch rather than reporting only the winning configuration.

Deliver:

- A reproducible minimal APK/source harness and fixture generators for each attempted candidate, with build/run instructions and pinned dependency/patch details.
- A sanitized experiment report with measured limits, provider evidence rules, lifecycle loss and the full device/WebView matrix.
- The concrete trust-boundary/channel design and a list of reused modules, new native work, engine/host modifications and known maintenance costs.
- A recommendation naming the host/engine/transport arrangement, rejected alternatives and remaining product decisions. Re-estimate implementation and release qualification separately.

Select a candidate only when all four architecture experiments have passed their stated scope and required physical-device evidence exists. Choose the simplest passing arrangement based on measured integration cost, mobile usability and resource use; reused line count is not the deciding metric. Recheck isolation after transport/reader changes rather than combining passes from incompatible configurations. Record the selected design in an architecture decision after reviewing the report.

If the timebox expires with missing evidence, recommend a bounded next experiment without labeling the architecture accepted. If all attempted candidates fail, report the unmet requirements and options; do not weaken isolation, copy originals or alter product scope silently. A passing architecture still needs the separate [release acceptance gates](ANDROID-PROPOSAL.md#release-acceptance-gates).
