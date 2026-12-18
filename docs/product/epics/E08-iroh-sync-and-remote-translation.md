# E08: Iroh peer-to-peer sync and remote laptop translation

Status (2026-12-18): Core implementation (Phases 0–6 automated implementation & verification) complete on `main`. All automated Desktop, Android JVM, Android debug APK (16 KB ELF + `zipalign -c -P 16 -v 4` + exact permission allowlist), and Windows packaged Electron release checks pass. Physical-device hardware tests (live local Ollama GPU streaming and physical Android phone over 5G/`eduroam`) and signed production release publication remain unrun in this environment and are listed explicitly under [Verification status](#verification-status).

## Decision record (2026-12-18)

On 2026-12-18, the owner chose to replace the earlier deferred Bluetooth-only transfer concept ([ANDROID-REQUIREMENTS.md](../ANDROID-REQUIREMENTS.md#deferred-work), [ROADMAP.md](../ROADMAP.md)) with an encrypted peer-to-peer **Iroh** connection between Windows Desktop Leaf and Android Leaf supporting:
1. Local Wi-Fi, mobile 4G/5G, and restricted campus Wi-Fi (`eduroam`) sync of reading positions, global reader settings, and opt-in cloud-provider credentials (still without transferring or copying EPUB files).
2. Optional remote selected-text translation on Android backed by the owner's paired Windows laptop running Ollama (`hf.co/tencent/Hy-MT2-7B-GGUF:Q4_K_M` on `127.0.0.1:11434`), with explicit remote Load/Unload, streaming plain-text output, and a bounded remote idle VRAM expiry (`25m`). On-device Android local inference remains separately deferred.

Authority and boundaries:

- [AGENTS.md](../../../AGENTS.md), [desktop product definition](../PRODUCT.md), and [Android product requirements](../ANDROID-REQUIREMENTS.md) govern original-file ownership, explicit translation, and platform isolation.
- [Local translation decision](../../architecture/decisions/LOCAL-TRANSLATION.md) and [cloud translation decision](../../architecture/decisions/CLOUD-TRANSLATION.md) govern Ollama loopback execution, explicit Load/Unload and Translate separation, zero translation persistence/logging, and exhaustion-only cloud fallback.
- [Agent guidelines](../../workflow/AGENT-GUIDELINES.md), [small-feature workflow](../../workflow/SMALL-FEATURE-WORKFLOW.md), and [release workflow](../../workflow/RELEASE-WORKFLOW.md) govern incremental commits on `main`, tiered verification, and direct release upon completion.

---

## 1. Goals and explicit non-goals

### Goals

1. **Anywhere device-to-device connectivity without extra apps or accounts:** Connect Windows Desktop Leaf (`src/main/`) and Android Leaf (`android/leaf-app/`, `minSdk 35`, `targetSdk 36`) directly using embedded **Iroh 1.x**. Automatically use direct QUIC hole-punching where UDP/IPv6 paths succeed and fall back to WebSocket-over-HTTPS (`wss://` TCP port 443) relays on UDP-blocked or client-isolated campus networks (`eduroam`).
2. **Mutual cryptographic pairing without new Android permissions:** Pair devices using a short-lived ticket (`leaf-pair:v1:...`) displayed on Desktop as both an offline SVG QR code (`<img src="data:image/svg+xml...">`) and a copyable ticket string, verified by **mutual** 6-digit Short Authentication String (SAS) confirmation on **both** devices. Require zero added Android manifest permissions (no `CAMERA`, multicast Wi-Fi, network-state, Bluetooth, location, or storage permissions).
3. **Safe cross-device sync of reading state, settings, and opt-in cloud credentials:** Reconcile reading positions (`ReaderLocation` + book-level progress + `lastOpenedAt`), global reading preferences (`mode`, `pageLayout`, `appearance` + preferred font), and—only when explicitly opted in on both devices—cloud-provider credentials across books present in both libraries, while strictly preserving Android's confirmed-deletion erasure guarantee.
4. **Low-latency remote laptop Ollama translation on Android:** Allow Android Leaf to select **Paired Laptop (Ollama)** (`remote_ollama`) as an explicit translation service. Route validated selections over the paired Iroh tunnel to Desktop Leaf's `main` process (which connects exclusively to loopback `http://127.0.0.1:11434`), stream provisional plain-text deltas back (`stream: true`), support explicit remote **Load / Unload** with a bounded remote idle VRAM expiry (`keep_alive: "25m"`), and provide an opt-in Desktop AC-power idle-sleep blocker.

### Explicit non-goals (v1)

- **No EPUB file transfer or app-managed book folder:** Original EPUBs remain referenced in place (`source_path` on Windows, persisted SAF `content://` grants on Android). Sync updates only books present in both libraries and never creates missing-file rows.
- **No central Leaf server, user account, or cloud database:** Relays forward only end-to-end TLS 1.3 ciphertext between paired Ed25519 `EndpointId`s.
- **No automatic cross-over between remote Ollama and cloud fallback:** `remote_ollama` stays outside the automatic cloud exhaustion chain (**Microsoft → ZPK → Lara → Traduck → DeepL**). If the laptop is offline or unloaded, Android shows clear status and a 1-tap manual switch to a configured cloud provider without silently resubmitting selected text.
- **No renderer or publication-frame network access:** Neither Electron renderer/publication frames nor the Android Capacitor WebView touch Iroh sockets or peer secrets directly.
- **No background polling service on Android:** Android runs its Iroh endpoint only while Leaf is foregrounded and shuts it down on pause/destroy.

---

## 2. Architecture, security, and privacy design

### 2.1 Process placement and FFI binding strategy

- **Windows Desktop (`src/main/peer-companion.ts`):** Owns the Iroh `Endpoint`, paired-peer authorization, sync reconciliation against `LibraryRepository` ([src/main/library.ts](../../../src/main/library.ts)), and remote translation dispatch via a live getter to `LocalTranslationGateway` ([src/main/translation.ts](../../../src/main/translation.ts); accessed via getter because `beforeInstall` in [src/main/index.ts](../../../src/main/index.ts#L451-L458) replaces the gateway instance). Renderer communicates strictly via Zod-validated preload intents in [src/shared/contracts.ts](../../../src/shared/contracts.ts).
- **Android (`org.leafreader.android.peer.*` behind `LeafBridgePlugin`):** Owns the Iroh `Endpoint` on its own dedicated bounded Kotlin `CoroutineScope` (separate from `AndroidTranslationBridge`'s single-thread storage executor), Android Keystore secret unsealing, sync application via `LeafLibraryService.applySyncedLocator` ([LeafLibraryService.java](../../../android/leaf-app/core-java/src/main/java/org/leafreader/android/core/store/LeafLibraryService.java)), and remote translation streaming into `AndroidTranslationBridge` ([AndroidTranslationBridge.kt](../../../android/leaf-app/android/app/src/main/java/org/leafreader/android/AndroidTranslationBridge.kt)).
- **Version lockstep & FFI fallback gate (verified in Phase 0):** Pin the exact same Iroh `1.x` release on Windows (`@number0/iroh`) and Android (`iroh-ffi`). If upstream `@number0/iroh` and Kotlin `iroh-ffi` releases do not align on an exact `1.x` version, build one thin in-repo Rust bridge crate (`native/leaf-iroh/`) pinned by a single `Cargo.lock` exposing only Leaf's required endpoint/stream primitives via `napi-rs` (Windows x64) and `UniFFI` (Android JNI). Carry `protocolVersion: 1` in every application handshake.
- **Qualification & offline isolation:** Keep the Iroh endpoint disabled automatically whenever `E01_AUTOMATED_PROOF=1`, `E06_RELEASE_TEST=1`, or offline qualification ([src/main/offline-test.ts](../../../src/main/offline-test.ts), which only wraps JS `fetch`, not native Rust sockets) is active, unless an explicit peer-qualification test flag enables it.

### 2.2 Secret key protection, recovery, and metadata privacy

Each installation generates a persistent random `device_id` (UUID) and a 32-byte Ed25519 Iroh secret key (`EndpointId` public key) on first peer enablement:

- **Windows:** Sealed via Electron `safeStorage` (DPAPI) in `LibraryRepository.encrypted_secrets` (`iroh:node_secret_key`). If `safeStorage` is unavailable or decryption fails on a migrated profile, fail closed (`PEER_IDENTITY_UNREADABLE`) and offer an explicit **Reset device identity** action that generates a fresh keypair + `device_id` and clears `paired_peers`.
- **Android:** Sealed via `CredentialCipher` + `AndroidKeystoreCredentialKeyResolver` ([CredentialCipher.java](../../../android/leaf-app/core-java/src/main/java/org/leafreader/android/core/credential/CredentialCipher.java)) under `CredentialPurpose.PEER_IDENTITY` inside `context.noBackupFilesDir` (`leaf_peer_sync.db`) so backups/transfers never clone a live `EndpointId`.
- **Network metadata & log hygiene:** Document in Settings that enabling peer connectivity publishes the device's cryptographic `EndpointId` and active relay hint to Pkarr/DNS discovery and exposes connection metadata (IP addresses, timestamps, byte counts, never plaintext payloads) to the configured relay (`n0` public relays by default, or an optional user-configured custom `https://` `iroh-relay` URL). Force native Iroh/Rust tracing level to `ERROR` (or disabled) on both platforms and keep Capacitor `loggingBehavior: "none"`.

### 2.3 Two-ALPN pairing and mutual SAS verification

Because an active `EndpointId` is discoverable, knowing an `EndpointId` alone grants zero access:

1. **Pairing protocol (`ALPN = "leaf-pair/v1"`):**
   - Both `leaf-pair/v1` and `leaf-rpc/v1` are registered at endpoint startup (avoiding dynamic ALPN mutation across FFI boundaries), but the `leaf-pair/v1` accept handler **immediately closes incoming connections** unless the Desktop **"Pair device"** modal is actively open, no other pairing handshake is currently in flight (strictly 1 concurrent pairing session), the 180-second timer has not expired, and fewer than 3 failed attempts occurred on the current ticket.
   - Desktop generates a fresh 32-byte CSPRNG `pairingSecret` and formats `leaf-pair:v1:<desktopEndpointId>:<base64url(pairingSecret)>[:<relayUrlHint>]`.
   - Desktop renders the ticket as a main-process-generated SVG `<img src="data:image/svg+xml;base64,...">` (never `innerHTML`) plus **Copy pairing ticket**. Copying marks the Windows clipboard entry excluded from clipboard history and cloud sync (`ExcludeClipboardContentFromMonitorProcessing` / `CanIncludeInClipboardHistory=0`) and clears it upon pairing completion or modal close. On Android, the user scans via Android's built-in system QR scanner (copying text) and pastes the ticket into **Settings → Connected Devices → Pair laptop** (no `leaf-pair:` auto-pairing deep link).
   - Over the TLS 1.3 QUIC stream, both sides exchange `deviceId`, `deviceName`, `platform`, and mutual HMAC-SHA256 proofs bound to the TLS-verified peer `EndpointId`s:
     - `initiatorProof = HMAC(pairingSecret, "leaf-pair-v1:init" || androidEndpointId || desktopEndpointId)`
     - `responderProof = HMAC(pairingSecret, "leaf-pair-v1:resp" || desktopEndpointId || androidEndpointId)`
   - Both screens display a 6-digit SAS code derived via `HKDF-SHA256(pairingSecret, androidEndpointId || desktopEndpointId, "leaf-pair-v1:sas")`. **Both Desktop and Android require explicit user confirmation ("Codes match")** after proof verification before either side persists the peer `EndpointId` in `paired_peers` (preventing a phished ticket from tricking Android into sending selections to an attacker's endpoint). Desktop then zeroes `pairingSecret` and closes the pairing window.
2. **Operational RPC protocol (`ALPN = "leaf-rpc/v1"`):**
   - Split Desktop enablement into two independent toggles under **Settings → Connected Devices**: **Enable library sync** and **Host remote Ollama translation**.
   - On **every** incoming and outgoing `leaf-rpc/v1` connection, before reading any stream bytes, both sides verify the peer's TLS-authenticated `EndpointId` against `paired_peers`. Unknown `EndpointId`s are closed immediately (`401`). Unpairing removes the row and closes any active QUIC connection to that `EndpointId`.

### 2.4 Wire framing, bounds, and timeouts

- Each RPC opens one QUIC bidirectional stream (`openBi()`) framed as `uint32be` byte length + UTF-8 JSON.
- **Pre-allocation frame byte caps (checked before buffer allocation):**
  - Control, status, pairing, and translation request frames: **`64 KiB` max** (selection text capped at `limits.maxIpcText = 5,000` chars).
  - Translation stream delta frames: **`16 KiB` max**; cumulative plain-text output capped at **`20,000` chars**.
  - Sync manifest/batch frames: **`512 KiB` max** (~200–250 full `ReaderLocation` items at ~2 KB each; paginated via cursor if a library exceeds 200 matched books).
- **Timeouts & concurrency:** Cap concurrent streams per peer to **4**. Use separate **connection-establishment timeout (`10s`, allowing relay negotiation)** and **per-RPC response timeouts** (`5s` cached/loopback status, `120s` model load, `45s` overall translation + `15s` inter-chunk idle timeout).

---

## 3. Sync specification and conflict resolution

### 3.1 Book identity, edition differences, and deletion-erasure protection

- **Primary match:** `content_hash` (Windows `books.content_hash`) == `contentSha256` (Android `LibraryBookRecord.contentSha256`) — exact 64-char lowercase SHA-256 hex.
- **Different-edition `package_id` / `packageIdHint` candidates (never auto-applied):** When `content_hash` has no exact match and both libraries have at most one book with a matching non-blank `package_id`, do **not** silently overwrite progress across differing archive bytes. Surface it as an optional **"Possible edition match — review & apply"** item; if approved by the user, strip `cfi` and resolve via portable semantic fields (`href`, `quote`, `quotePrefix`, `quoteSuffix`, `navId`, `navProgress`, `resourceProgress`), resetting only if the passage cannot be located (matching desktop replacement rules in [src/main/index.ts](../../../src/main/index.ts#L192)).
- **Books present on only one device:** Skipped cleanly (`"Skipped N books not in this library"`). Sync never creates book rows.
- **Confirmed-deletion erasure & fresh-import protection ([ANDROID-REQUIREMENTS.md](../ANDROID-REQUIREMENTS.md#library-and-file-ownership)):**
  - If Android erases a book after confirmed original deletion (or the user manually removes a book on either platform) and later re-adds identical bytes, the new local record starts fresh at `0%` with `position_sync_initialized = 0`.
  - **Rule:** Any newly imported (or re-imported) local book record with `position_sync_initialized = 0` and no post-import local reading movement **never receives remote reading progress automatically**. Instead, Sync surfaces a non-destructive prompt: *"Paired device has saved progress for [Title] (62%) — Apply / Keep fresh at 0%"*. Tapping **Keep fresh** stamps a current local `0%` timestamp (`position_sync_initialized = 1`) so erased progress never returns unless explicitly requested, requiring zero deletion tombstones.

### 3.2 Schema migrations and symmetrical legacy backfill

1. **Windows SQLite Migration v3 ([src/main/library.ts](../../../src/main/library.ts)):**
   - Persist a local `deviceId` UUID in `preferences` (or `sync_meta`).
   - Extend `reading_positions` (and `saveLocator` in [src/shared/contracts.ts](../../../src/shared/contracts.ts#L69)) with `overall_progress REAL` (matching Android's book-level `0..1` `progress` alongside `resource_progress`), `updated_at INTEGER NOT NULL DEFAULT 0`, `updated_by TEXT` (`NULL` = pre-sync legacy), and `sync_initialized INTEGER NOT NULL DEFAULT 0`.
   - Backfill existing `reading_positions` rows with `updated_at = COALESCE(books.opened_at, books.added_at, 0)`, `updated_by = NULL`, `sync_initialized = 1`.
   - Add a single `reader_settings_meta(id INTEGER PRIMARY KEY CHECK (id = 1), updated_at INTEGER NOT NULL, updated_by TEXT, preferred_font_family TEXT)` row (backfilled once with `updated_at = 0, updated_by = NULL`) so desired catalog font preferences (`Atkinson Hyperlegible Reader` / `Source Serif 4 Reader`) persist separately from the active installed-font fallback in [src/main/index.ts](../../../src/main/index.ts#L249-L265).
   - Add `paired_peers(...)` and `credential_sync_meta(provider TEXT PRIMARY KEY, version_id TEXT NOT NULL, updated_at INTEGER NOT NULL, updated_by TEXT NOT NULL, tombstone INTEGER NOT NULL DEFAULT 0)`.
2. **Android SQLite Migration v2 (`leaf_library.db`) & `no_backup/leaf_peer_sync.db`:**
   - Add `position_updated_at_ms INTEGER NOT NULL DEFAULT 0`, `position_updated_by TEXT`, and `position_sync_initialized INTEGER NOT NULL DEFAULT 0` to Android's book table / `LibraryBookRecord`.
   - **Symmetrical backfill:** Existing Android books with `locator_json IS NOT NULL` backfill `position_updated_at_ms = last_opened_at_epoch_ms`, `position_updated_by = NULL` (legacy), and `position_sync_initialized = 1` (preventing Windows backfilled timestamps from clobbering newer phone progress on first sync).
   - Bump `position_updated_at_ms` **only** on meaningful user position changes in `saveLocator` (changed `href` or progress delta beyond tolerance—never on initial session open restoration, reflow, `withAvailability`, or `withRelinkedBindingPreservedProgress`), on `withReplacement(..., preserveProgress=false)` (stamping an explicit reset), and via a new session-independent `LeafLibraryService.applySyncedLocator(...)` method (validating `ReaderLocation` bounds before write).
   - Track `app_settings` explicit user edits separately from defaults (`updated_by = NULL` for untouched defaults; store `preferred_font_family` alongside active fallback), and store `device_id`, sealed Iroh key, `paired_peers`, and `credential_sync_meta` in `no_backup/leaf_peer_sync.db`.

### 3.3 Reconciliation rules

1. **First-sync legacy conflict protection:** When both devices hold differing reading positions for a book and **both** have `updated_by == NULL` (pre-E08 legacy timestamps), do **not** overwrite either automatically; present a one-time *"First sync: N books differ — choose Laptop or Phone position"* list, then stamp `updated_by` on resolution.
2. **Clock-skew check:** Exchange `senderNowMs`. If `|peerNowMs - localNowMs| > 60_000` (`60s`), pause automatic LWW merges and show `CLOCK_SKEW_DETECTED` listing the specific differing items that would change before allowing an explicit override.
3. **Normal reading-position merge:** For books with `position_sync_initialized = 1`, strictly newer `position_updated_at_ms` wins (ties broken by lexicographic `updated_by`). If the target book is currently open in an active `ReaderSession`, stage the incoming position behind a non-destructive in-reader banner (*"Newer position from Laptop (62%) — Jump / Keep current"*) rather than yanking the viewport. Reconcile `opened_at` / `lastOpenedAtEpochMs` via `MAX(local, remote)`.
4. **Settings bundle merge:** Reconcile `(mode, pageLayout, appearance, preferredFontFamily)` atomically by `(updated_at, updated_by)`. If `preferredFontFamily` is not yet downloaded locally, save `preferredFontFamily` and render safely with bundled `Liberation Sans` until the user downloads that font (never overwriting `preferredFontFamily` with the fallback on subsequent syncs).
5. **Opt-in cloud-provider credentials:** Transmitted only when **both** peers enable credential sync. Merged per `CloudProvider` using `(updated_at, updated_by)` on `credential_sync_meta`:
   - Never export or tombstone a provider whose local key is `INVALIDATED` / unreadable.
   - Synced `availability` / `resetAt` applies **only** when sender and receiver share the same `version_id` UUID (so one key's exhaustion never taints a newly entered key).
   - Route every imported save/removal through `TranslationCoordinator` (`saveProvider`/`removeProvider` on Windows; `onAccountSaved`/`onAccountRemoved` on Android) so in-flight requests invalidate cleanly; on Android, if an existing provider's Keystore key is `INVALIDATED`, remove before saving so `CredentialCipher` provisions cleanly ([AndroidTranslationStore.kt](../../../android/leaf-app/android/app/src/main/java/org/leafreader/android/translation/AndroidTranslationStore.kt#L107-L120)).
   - Disabling credential sync or unpairing never deletes credentials already saved locally.

---

## 4. Remote laptop Ollama translation design

### 4.1 Origin-aware `LocalTranslationGateway` and `keep_alive` pin ownership

Directly sharing a single global `cancelActiveTranslation()` epoch or a boolean `initiatedLoad` flag ([src/main/translation.ts](../../../src/main/translation.ts#L31-L115), [src/main/index.ts](../../../src/main/index.ts#L69-L74)) would cause ordinary desktop book opens or text selections to cancel an in-flight phone translation and cause local/remote `keep_alive` values to clobber each other.

Refactor `LocalTranslationGateway` while keeping execution serialized through `this.serial(...)`:

1. **Origin-scoped operations & cancellation:** Tag each queued/active translation with `origin: "local" | "peer:<endpointId>"`. Desktop reader/selection events (`clearTranslationSelection()`) cancel **only** `"local"` operations. Peer stream reset, disconnect, or unpairing cancels **only** that `"peer:<endpointId>"` operation. Explicit **Unload** (local or remote) or app shutdown cancels all origins.
2. **Explicit `pinOwner` state machine (`"none" | "local" | "remote" | "external"`):**
   - Inspect `/api/ps` (including `expires_at`) before Load/Translate: if the model is already loaded when `pinOwner === "none"`, treat it as `"external"`.
   - **`keep_alive` per `(pinOwner, requestOrigin)`:**
     - Desktop explicit **Load**: sets `pinOwner = "local"`, sends `keep_alive: -1`.
     - Remote explicit **Load** when `pinOwner` is `"none"` or `"remote"`: sets `pinOwner = "remote"`, sends `keep_alive: "25m"`. (If `pinOwner` is already `"local"` or `"external"`, keep `-1` so remote use never downgrades an active desktop/external pin.)
     - Local or remote **Translate**: sends `-1` when `pinOwner` is `"local"` or `"external"`, and `"25m"` when `pinOwner` is `"remote"` (so a quick desktop translation while phone-loaded does not accidentally pin VRAM forever).
   - **Desktop provider switch interaction:** Remote Ollama hosting remains available even when Desktop's own UI translation picker is set to a cloud provider. If `pinOwner === "local"` when Desktop switches from `ollama` to a cloud provider ([src/main/translation-coordinator.ts](../../../src/main/translation-coordinator.ts#L35-L47)) and no remote stream is active, unload as today; if a remote session owns or is actively using the model, either cancel with explicit `HOST_UNLOADED` on explicit Desktop Unload or downgrade `pinOwner` from `"local"` to `"remote"` (`keep_alive: "25m"`).
   - **Status & app exit:** Expose `pinOwner` and `expiresAt` in Desktop status UI (*"Loaded by paired phone · auto-unloads in 18m"*). On Desktop app `dispose()`, issue the existing bounded `2s` best-effort unload whenever `pinOwner` is `"local"` **or** `"remote"` (with Ollama's `25m` timer acting as a crash backstop). If Android disconnects mid-`loadRemoteModel`, allow the bounded load (`keep_alive: "25m"`) to finish cleanly rather than thrashing VRAM, unless explicit Unload or shutdown occurs.

### 4.2 Streaming NDJSON validation and provisional `unexpected_reload` handling

- **Pre-flight expiry guard:** Before issuing remote `/api/generate`, check `/api/ps`; if the model is unloaded or `expires_at - now < translationTimeoutMs + 15_000` (`60s`), refresh with an empty `keep_alive: "25m"` ping if still loaded or reject immediately with `unloaded` (closing the 25-minute expiry race).
- **Byte-framed NDJSON parser:** Split on `\n` using a streaming `TextDecoder("utf-8", { fatal: true })` with a **`64 KiB` per-line cap** (separate from a **`4 MiB` total NDJSON wire cap**, accounting for per-token JSON wrapper overhead and the final `done: true` metadata frame) and **`20,000` cumulative plain-text output characters**. Normalize `\r\n` cleanly across chunk boundaries, strip ASCII control characters, and map HTTP-200 mid-stream `{"error": ...}` objects to `out_of_memory` / `service_error`.
- **Immediate remote-cancel detection:** While awaiting Ollama loopback headers/tokens, concurrently monitor the QUIC stream's receive/stop signal (`stopped()` / incoming `cancel` frame) so peer cancellation aborts the loopback `fetch` immediately rather than waiting until the next token write.
- **Provisional streaming vs `unexpected_reload`:** Because Ollama emits `load_duration` only on the final `done: true` JSON line, streamed chunks on Android are explicitly marked **provisional** (*"Translating…"* indicator active, **Copy** disabled). If the terminal `done: true` frame reports `load_duration > 100_000_000` (`100 ms`), Desktop triggers best-effort unload, sends a terminal `unexpected_reload` error frame, and Android **immediately clears the provisional buffer** and displays Load-again guidance (recorded in `LOCAL-TRANSLATION.md` as the streaming equivalent of reload invalidation).

### 4.3 Desktop lifecycle and AC idle-sleep guard

- Desktop Leaf quits when its main window closes (`window-all-closed -> app.quit()` in [src/main/index.ts](../../../src/main/index.ts#L490)). State clearly in **Settings → Connected Devices** that **Desktop Leaf must remain open** to host sync or remote Ollama, and that the optional **"Prevent idle sleep while plugged into AC power"** toggle (`powerSaveBlocker.start("prevent-app-suspension")`) prevents Windows idle timeout sleep on AC power (display still turns off), whereas closing the laptop lid, pressing the hardware power button, or explicit OS Sleep/Modern Standby network suspension will still take the laptop offline.
- Acquire `powerSaveBlocker` **only** when at least one peer is paired, peer hosting is enabled, **and** `!powerMonitor.isOnBatteryPower()`. Release automatically on `powerMonitor` `on-battery`, last-peer unpair, toggle-off, or inside the bounded `before-quit` `Promise.allSettled` shutdown alongside `peerCompanion.dispose()`.

### 4.4 Android `remote_ollama` architecture and UX

- **Provider model separation:** Keep `CloudProvider` and `CloudTranslationCoordinator` strictly for the five cloud providers. Introduce a top-level `SelectedTranslationService` (`Cloud(CloudProvider)` | `RemoteOllama` | `None`) persisted in `AndroidTranslationStore` (separate from `accounts.is_current`) so `remote_ollama` requires no cloud credential envelope and never enters exhaustion fallback. Unpairing the last desktop peer while `RemoteOllama` is selected resets `SelectedTranslationService` to `None`.
- **Streaming bridge delivery:** Emit transient delta events from `AndroidTranslationBridge` via Capacitor `notifyListeners("remoteTranslationDelta", ..., retainUntilConsumed = false)` tagged with `(sessionId, requestId)`; the renderer ignores any event not matching its active request.
- **Explicit lifecycle & offline switch:** Preserve explicit **Load on Laptop / Unload on Laptop** and explicit **Translate** (never auto-loading from Translate). Cancel active QUIC streams and wipe transient memory on `pause()`, screen lock, dismissal, selection change, or book close. On `PEER_OFFLINE` / `PEER_TIMEOUT`, show *"Paired laptop is offline or asleep"* with a 1-tap **"Switch to [Configured Cloud Provider]"** button (requiring a fresh explicit **Translate** tap).

---

## 5. Packaging, native build, and supply-chain requirements

### Windows Electron (`forge.config.cjs` & release pipeline)

- Pin `@number0/iroh` to an exact semver version (`x.y.z`, no `^`/`~`, required by [scripts/verify-dependencies.cjs](../../../scripts/verify-dependencies.cjs#L27)) in [package.json](../../../package.json); repository `.npmrc` already uses `node-linker=hoisted`.
- Update [forge.config.cjs](../../../forge.config.cjs):
  - Set `asar: { unpack: "**/*.node" }`.
  - Update `packagerConfig.ignore` to allow the `@number0` scope directory and Windows x64 binary package: `/^[/\\]node_modules[/\\](?!(?:zod|epubjs|@number0(?:[/\\](?:iroh|iroh-win32-x64-msvc))?)(?:[/\\]|$))/`.
- Update [scripts/verify-packaged-dependencies.cjs](../../../scripts/verify-packaged-dependencies.cjs) to inventory `app.asar.unpacked`, record the SHA-256 of the unpacked `.node` binary, and assert that **only** the single expected `win32-x64` `.node` binary is shipped.
- Add a Rust crate SBOM/license inventory step (`cargo deny` / `cargo about` against the pinned `iroh-ffi` / `leaf-iroh` `Cargo.lock`) integrated into [scripts/check-licenses.cjs](../../../scripts/check-licenses.cjs) (explicitly reviewing non-SPDX-standard Rust root-store licenses such as `CDLA-Permissive-2.0` if `webpki-roots` is linked) and add an offline packaged `.node` load check to `pnpm test:packaged`.

### Android APK (`android/leaf-app/`)

- Add `android/leaf-app/scripts/build-iroh-jni.ps1` using `cargo vendor` + `--locked --offline` and Android NDK (`%LOCALAPPDATA%\LeafAndroidSpike`) with **`16 KB` ELF page-size alignment** (`-C link-arg=-Wl,-z,max-page-size=16384`, required for Android 15+ `targetSdk 36`).
- Build `arm64-v8a` and `x86_64` for debug/AVD builds, and restrict signed release APKs ([build-release-apk.ps1](../../../android/leaf-app/scripts/build-release-apk.ps1)) to `arm64-v8a` via `ndk.abiFilters` so `x86_64` does not bloat the personal phone/tablet APK.
- Place generated UniFFI Kotlin sources in a dedicated `:iroh-bindings` Gradle module with scoped compiler flags so `:app` keeps `allWarningsAsErrors = true` and `-Xlint:all -Werror` ([build.gradle](../../../android/leaf-app/android/app/build.gradle#L48-L78)).
- Commit `jniLibs/PROVENANCE.json` (recording exact upstream commit, `Cargo.lock` SHA-256, `rustc`/NDK versions, and per-ABI `.so` SHA-256) and update [build-apk.ps1](../../../android/leaf-app/scripts/build-apk.ps1):
  - Verify `.so` SHA-256 digests against `PROVENANCE.json`.
  - Verify `0x4000` (`16 KB`) ELF `LOAD` alignment via `llvm-readelf -lW` on **both** `libiroh_ffi.so` and JNA's `libjnidispatch.so` (selecting a JNA AAR version with 16 KB alignment), plus `zipalign -c -P 16 -v 4` on the built APK.
  - Tighten `build-apk.ps1`'s manifest check from a blacklist to an **exact `uses-permission` allowlist** (`android.permission.INTERNET`, `android.permission.REQUEST_INSTALL_PACKAGES`, `org.leafreader.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`) so transitive AAR manifest merging can never sneak in `ACCESS_NETWORK_STATE` or `CHANGE_WIFI_MULTICAST_STATE`.

---

## 6. Phased implementation plan (frequent `main` commits)

Work lands directly on `main` in small, self-contained, verified commits pushed after each passing step:

### Phase 0 — Binding parity, 16 KB alignment, and real-network spike (disposable proof)
- **Checks:**
  1. Confirm exact `1.x` version parity between npm `@number0/iroh` and Kotlin `iroh-ffi` (or select the thin `Cargo.lock`-pinned `native/leaf-iroh/` crate) and verify clean Windows x64 execution without extra MSVC redistributables.
  2. Verify `0x4000` (16 KB) ELF alignment for `libiroh_ffi.so` + JNA on Android 16 AVD and physical Android 15+ hardware, disabling local multicast mDNS discovery on Android.
  3. Test Windows (home Wi-Fi) $\leftrightarrow$ Android across LAN, mobile 5G, Wi-Fi$\leftrightarrow$5G handover (without `ACCESS_NETWORK_STATE`), and campus `eduroam` / UDP-blocked port-443 `wss://` relay (including campus DNS resolution of Pkarr/relay hosts), measuring handshake latency, streaming `Hy-MT2-7B-GGUF:Q4_K_M` TTFT, and stream-abort cancellation.

### Phase 1 — Shared wire protocol, pairing crypto, and governing doc alignment
- **Deliverables:**
  - Bounded `uint32be` + UTF-8 JSON codec, `leaf-pair:v1:...` ticket parser, mutual HMAC proof + 6-digit HKDF SAS derivation, and `leaf-rpc/v1` schemas.
  - Update remaining governing docs ([PRODUCT.md](../PRODUCT.md#12-mvp-boundaries), [LOCAL-TRANSLATION.md](../../architecture/decisions/LOCAL-TRANSLATION.md), [CLOUD-TRANSLATION.md](../../architecture/decisions/CLOUD-TRANSLATION.md), [OVERVIEW.md](../../architecture/OVERVIEW.md), and [QUALIFICATION.md](../../release/QUALIFICATION.md)) for the remote `keep_alive: "25m"` exception, provisional streaming reload rule, and relay privacy boundaries.
- **Checks:** Fast Vitest unit tests (`tests/peer-protocol.test.ts`) + Java/Kotlin JVM conformance vectors (`test-jvm.ps1`).

### Phase 2 — Symmetrical database migrations and keystore peer identity
- **Deliverables:**
  - Windows Migration v3 (`reading_positions` `overall_progress`/`updated_at`/`updated_by`/`sync_initialized` + legacy backfill, `reader_settings_meta` with `preferred_font_family`, `paired_peers`, `credential_sync_meta`, `safeStorage` Iroh identity + reset flow).
  - Android Migration v2 (`position_updated_at_ms`/`position_updated_by`/`position_sync_initialized` + symmetrical legacy backfill, `LeafLibraryService.applySyncedLocator`, meaningful-movement timestamp rule) + `no_backup/leaf_peer_sync.db` with `CredentialPurpose.PEER_IDENTITY`.
- **Checks:** Migration, symmetrical backfill, and DPAPI/Keystore unreadable-key recovery tests on Windows and Android JVM.

### Phase 3 — Origin-aware desktop gateway, companion host, and Windows packaging
- **Deliverables:**
  - Origin-scoped `LocalTranslationGateway` (`"local"` vs `"peer:<id>"` cancellation, `pinOwner` `keep_alive` matrix, byte-framed NDJSON `translateStream`, pre-flight `expires_at` check, immediate QUIC cancel watch).
  - `src/main/peer-companion.ts` (`leaf-pair/v1` + `leaf-rpc/v1`, bounded `before-quit` cleanup, AC-only `powerSaveBlocker` gated on paired peer + AC power) while keeping Desktop pairing UI hidden behind a feature flag until Phase 4 lands the Android client.
  - `forge.config.cjs` ASAR unpack, unpacked `.node` SHA-256 verification, Rust crate license check, and packaged offline load test.
- **Checks:** Gateway/companion unit tests + `pnpm check`, `pnpm test`, `pnpm build`, and `verify-package`.

### Phase 4 — Cross-device sync engine, Android Iroh client, and Connected Devices UI
- **Deliverables:**
  - Sync engine covering `content_hash` merge, legacy first-sync conflict resolution, fresh-import / confirmed-deletion `0%` prompt protection, `package_id` edition-review prompt, `>60s` clock-skew guard, active-session non-disruption banner, `preferredFontFamily` preservation, and opt-in `version_id`-matched credential sync.
  - `build-iroh-jni.ps1`, `:iroh-bindings` Gradle module, `PROVENANCE.json`, exact permission allowlist & 16 KB alignment checks in `build-apk.ps1`, and **Settings → Connected Devices** UI (with mutual SAS confirmation) on both Desktop and Android.
- **Checks:** Cross-platform sync tests (including *confirmed deletion $\rightarrow$ re-add identical bytes $\rightarrow$ sync stays at `0%` unless user taps Apply*) + `build-apk.ps1` offline verification.

### Phase 5 — Android `remote_ollama` streaming translation
- **Deliverables:**
  - `SelectedTranslationService` (`Cloud` vs `RemoteOllama`) in `AndroidTranslationStore` and `AndroidTranslationBridge`, live status indicator (`online_direct` / `online_relayed` / `offline` + model state), explicit **Load on Laptop / Unload on Laptop**, provisional streaming deltas (`Copy` enabled on verified `done: true`, immediate buffer wipe on `unexpected_reload`), pause/lock/dismiss stream abort, and 1-tap manual cloud switch when offline.
- **Checks:** Android JVM + Vitest bridge/UI tests for streaming deltas, `unexpected_reload` wipe, mid-stream cancellation, desktop local-reading non-interference, and cloud fallback isolation.

### Phase 6 — Sentinel privacy audit, end-to-end qualification, and direct release
- **Deliverables:**
  - Synthetic sentinel audit across Windows and Android SQLite DBs, `no_backup/`, Iroh/Electron/Logcat logs (`loggingBehavior: "none"` asserted), and clipboard cleanup confirming zero selection, translation, raw Ollama output, document URI, or plaintext credential leakage.
  - End-to-end Windows + Android 16 AVD + physical Android device verification (direct QUIC + port-443 `wss://` relay), followed by direct Windows release (`pnpm package:release`) and signed `arm64-v8a` Android release APK (`build-release-apk.ps1`).

---

## Verification status

### Automated and packaged checks passed (2026-12-18)

- **Desktop typecheck, unit & UI tests, production build, and licenses:**
  - `pnpm check` (`tsconfig.json` + `tsconfig.main.json`) — PASS.
  - `pnpm test` — PASS (**39 test files, 558 tests passed**, including `peer-protocol.test.ts`, `peer-storage.test.ts`, `peer-sync-engine.test.ts`, `peer-companion.test.ts`, `connected-devices-ui.test.ts`, `android-remote-ollama.test.ts`, `peer-privacy-sentinel.test.ts`, and `translation-gateway.test.ts`).
  - `pnpm build` — PASS.
  - `pnpm license-check` — PASS (`Allowed: 499, Blocked: 0, Review: 0`; includes `CDLA-Permissive-2.0` and `RUST_NATIVE_INVENTORY` for `iroh-ffi@1.2.0`).
- **Windows packaged app & unpacked native addon verification:**
  - `pnpm exec electron-forge package` + `pnpm run sbom` + `pnpm verify-package` — PASS (`Packaged dependency inventory: 4 manifests, 0 problems`, verifying `@number0/iroh@1.2.0` and unpacked `iroh.win32-x64-msvc.node` SHA-256).
  - `pnpm test:packaged` — PASS (all 12 release fixtures + isolated runtime qualification passed against packaged `out/Leaf-win32-x64/Leaf.exe`, confirming Iroh stays disabled in qualification/offline env).
  - Note on `pnpm verify-deps`: 3 pre-existing devDependency advisories remain (`vite@6.4.5` GHSA-p4f5-76q4-ffq7; `semver@7.8.5`/`6.3.1` GHSA-rfgr-cjwv-66j6). Zero advisories on `@number0/iroh@1.2.0`.
- **Android frontend, core-java JVM, and APK hardening verification:**
  - `pnpm --dir android/leaf-app check:web` + `build:web` — PASS.
  - `android/leaf-app/scripts/test-jvm.ps1` — PASS (all core-java test suites including `PeerProtocolConformanceTest` and `PeerStorageCoreTest`).
  - `android/leaf-app/scripts/build-apk.ps1` (offline) — PASS:
    - Exact `uses-permission` allowlist (`INTERNET`, `REQUEST_INSTALL_PACKAGES`, `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`) — zero added permissions.
    - 16 KB ELF `PT_LOAD` alignment (`0x4000`) verified on all 4 native libraries (`arm64-v8a` & `x86_64`, `libiroh_ffi.so` & `libjnidispatch.so` via `net.java.dev.jna:jna:5.19.1@aar`).
    - `zipalign -c -P 16 -v 4` — PASS.

### Live hardware checks passed (2026-12-18)

- **Physical Android 15+ phone (`2306EPN60G` / Xiaomi 13T) on cellular Mobile LTE (no Wi-Fi) ↔ isolated Windows Desktop `PeerCompanionHost` + live local Ollama (`hf.co/tencent/Hy-MT2-7B-GGUF:Q4_K_M`):**
  - In-place upgrade `0.1.6-alpha` → `0.2.0-alpha` (`adb install -r`) preserved existing books and Microsoft Translator credentials cleanly with zero crashes or Migration v2 errors; `lib/arm64-v8a/libiroh_ffi.so` loaded cleanly on 16 KB Android 15+ runtime.
  - Mutual pairing over cellular LTE via Pkarr/DNS + Iroh (`leaf-pair/v1`) verified identical 6-digit SAS (`928552`) on both devices and persisted paired peer cleanly.
  - Live status probe over cellular LTE established **direct QUIC hole-punched connectivity (`Online · Direct`)**.
  - `Sync now` completed cleanly (`Sync complete.`, skipped unmatched books without touching original EPUB files or creating phantom rows).
  - Explicit **Load on Laptop** loaded `hf.co/tencent/Hy-MT2-7B-GGUF:Q4_K_M` (5.28 GB VRAM) in **8.3s** with `pinOwner: "remote"` and exact 25-minute `expires_at` (`keep_alive: "25m"`).
  - Live selected-text German → English translation inside a real German EPUB completed in **<1.5s** over cellular LTE (`Translated by Paired Laptop (Ollama).`, enabled `Copy`, zero errors or text leaks in `adb logcat`).
  - Explicit **Unload on Laptop** inside Reader settings immediately released GPU VRAM (`/api/ps` models count `0`).
  - Translating while unloaded showed the explicit unloaded-model guidance (no silent auto-load or automatic cloud fallback), and 1-tap **Switch to Microsoft Translator** switched cleanly without silently resubmitting text.

### Remaining unrun checks

- Restricted campus Wi-Fi (`eduroam` UDP-blocked TCP/443 `wss://` relay-only path).
- Hosted older-installed-version in-app updater download/restart flow (`0.3.5` → `0.4.0` on Windows, `0.1.6-alpha` → `0.2.0-alpha` via Android in-app updater).
