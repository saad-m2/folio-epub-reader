# Windows releases and updates

## Product name and upgrade compatibility

The app is named **Leaf**. The frontend, window title, About screen, Windows product metadata, and installer display title use Leaf. The internal npm/package name, executable and Squirrel IDs, `WindowsEpubReaderSetup.exe` filename, existing data directory, and configured `saad-m2/folio-epub-reader` release repository remain stable so existing installs retain their library and upgrade path. The GitHub repository has not been renamed. Historical documentation retains the names used when it was written.

## Install version 0.6.4

Close the running reader and run `WindowsEpubReaderSetup.exe`. This is a per-user Squirrel upgrade from earlier versions, including 0.2.3; it keeps the installer identity and the data directory `%LOCALAPPDATA%\Windows EPUB Reader\Data`. Books remain in their original locations. Reading positions, preferences, and downloaded fonts live outside the versioned application directory.

The installer is unsigned. A local build is not a published GitHub release.

## In-app updates

The release repository is [saad-m2/folio-epub-reader](https://github.com/saad-m2/folio-epub-reader). Versions 0.2.0 and later are configured for that repository.

In 0.2.1 and later, **Settings → App updates** shows the actual running version and update status; 0.2.0 has these controls under **Settings → About**. Checking is explicit: no startup check, scheduled check, or background network request runs until the user chooses **Check for updates**. A newer release downloads through Electron's built-in Windows Squirrel updater. The panel shows checking/downloading status and prevents duplicate actions. Once ready, **Restart and install** requests confirmation and releases publications and the translation model before restarting. A downloaded update can also apply on a later normal app restart.

The updater is enabled only for an installed Windows x64 build with a trusted build-time `package.json` field:

```json
"updateRepository": "YOUR_GITHUB_OWNER/YOUR_PUBLIC_REPOSITORY"
```

An empty value leaves online updates unconfigured and displays manual upgrade instructions. The renderer cannot choose a feed or installer URL. The feed is derived from this repository and the running version using `https://update.electronjs.org/OWNER/REPO/win32-x64/VERSION`. The first few seconds after Squirrel installation are reserved for setup to release its lock.

The repository must be public and have published, non-prerelease GitHub Releases. No access token is shipped in the app. A private repository needs a different update service. See [Electron's update service documentation](https://www.electronjs.org/docs/latest/tutorial/updates#using-updateelectronjsorg).

## Developer release procedure

For integration, versioning, packaging, publication, and installed-update verification, follow the [release workflow](../workflow/RELEASE-WORKFLOW.md).

## 0.6.4 changes

In the Windows reader, clicking blank space with a selection or translation open now dismisses it without opening the toolbar or turning a page. The next click works immediately in both scrolling and paginated modes.

On 2026-12-25, type checking, 574 tests, the production build, isolated Electron proof, and full Windows packaging passed, including all 12 packaged fixtures and dependency and license checks. Eight isolated Electron checks verified first-click dismissal and second-click toolbar activation inside the book and on the outer reader surface in both modes. Translation responses were simulated. Live providers, an installed two-version update, Narrator, and physical display scaling were not tested.

Follow-up checks that day compared the installed 0.6.3 and published 0.6.4 renderer bundles in isolated Electron windows with a fixture book and simulated translations. In all eight combinations of left or right margin, selection or translation, and single- or two-page layout, 0.6.3 turned the page on the first click. In 0.6.4 the first click dismissed the selection or translation and the second turned the page in the expected direction. The expanded regression suite passed all 578 tests.

## 0.6.3 changes

The Windows translation bubble is wider and keeps its controls together. It prefers the space above all highlighted lines so you can keep reading below. Near the top of the page, it moves beneath the last highlighted line. Long results still offer **Expand**. This release also updates desktop build and test dependencies.

On 2026-12-24, type checking, 571 tests, the production build, isolated Electron proof, and full Windows packaging passed, including all 12 packaged fixtures and the dependency and license checks. Isolated Electron checks at 500 and 1,100 pixels wide used simulated translations to verify placement above and below multiline selections and expansion of long results. Live providers, an installed two-version update, Narrator, and physical display scaling were not tested.

## 0.4.0 changes and qualification

Adds optional encrypted peer-to-peer sync and remote laptop Ollama translation between Windows Desktop Leaf and Android Leaf (`0.2.0-alpha`) via embedded Iroh `1.2.0`, under **Settings → Connected Devices**:

- **Encrypted P2P pairing without extra Android permissions:** Pair via offline SVG QR code or copyable pairing ticket with mutual 6-digit Short Authentication String (SAS) confirmation. Unknown peers are rejected immediately before reading RPC frames.
- **Cross-device sync (without touching original EPUB files):** Syncs reading positions (`ReaderLocation` + book-level progress + `lastOpenedAt`) across matching books (`content_hash`), global reading settings (`mode`, `pageLayout`, `appearance` + preferred font), and—only when explicitly opted in on both devices—cloud-provider credentials. Preserves fresh-import/confirmed-deletion `0%` safety, `package_id` edition-review prompts, `>60s` clock-skew guards, and non-destructive active-session sync banners (`Jump` / `Keep current`).
- **Remote laptop Ollama translation for Android:** Streams German-to-English plain-text translations from the paired laptop's loopback Ollama (`127.0.0.1:11434`) with explicit remote **Load / Unload**, bounded `25m` idle remote VRAM expiry, origin-scoped cancellation, and optional AC-power-only idle sleep prevention. Remains outside Android's automatic cloud exhaustion fallback chain and never persists or logs selection text, translation output, or plaintext credentials.
- **Dependency security fixes:** Updates `vite` to `6.4.6`, overrides `semver` to `6.3.2` / `7.8.6`, and updates `cross-spawn` to `7.1.2` so CI dependency auditing and Windows Electron Forge packaging pass cleanly.

Automated verification on 2026-12-18 passed `pnpm check`, all 558 tests across 39 files (`pnpm test`), `pnpm package:release` (production build, CycloneDX SBOM, license compliance with 499 allowed / 0 blocked / 0 review, zero-advisory dependency audit, Squirrel installer creation, unpacked `@number0/iroh@1.2.0` SHA-256 verification, all 12 isolated packaged runtime fixtures, and post-build installer verification), Android JVM conformance/storage suites (`test-jvm.ps1`), and the signed `arm64-v8a` Android release APK build (`build-release-apk.ps1` with 16 KB ELF alignment, `zipalign -c -P 16 -v 4`, and exact 3-permission allowlist). Live local Ollama GPU streaming, live Windows ↔ physical Android phone pairing/sync over Wi-Fi/5G/`eduroam`, hosted older-installed-version download/restart, Narrator, and physical Windows display-scaling checks remain unrun for this release.

## 0.3.5 changes

Leaf uses the new open-book and leaf bookmark icon in the Windows app and installer. The release also updates the build and packaging dependencies so the Windows release audit can pass. Installation continues to use the existing Squirrel identity and library data path.

## 0.3.4 changes and qualification

Book text clicks now preserve native selection without turning pages or toggling reader controls. Blank left/right clicks still turn pages in Page by page mode, including after a selection; repeated margin clicks no longer select nearby lines. Drags starting on text, native context menus, and links retain their behavior.

The owner approved the isolated Electron preview on 2026-10-29. Final 0.3.4 candidate type checking, all 326 tests across 24 files, and `pnpm package:release` passed, including production build, SBOM/license checks, a zero-advisory dependency audit, Squirrel installer creation, packaged dependency verification, all 12 isolated packaged runtime fixtures, and final installer verification.

Hosted older-installed-version download/restart, real translation-provider/Ollama checks, Narrator, and physical Windows display-scaling checks remain unrun for this release; the existing personal-use qualification scope remains in effect.

## 0.3.3 changes and qualification

Adds a **Background / Font** selector to the existing color wheel in Settings and Reader settings. The combined preview shows both colors. Custom font colors apply to book-styled text and underlined links; both custom colors persist across books and restarts. Presets retain their own palette and remember custom colors. **Use automatic font color** restores automatic contrast.

The owner approved the isolated Electron preview on 2026-10-28. Final 0.3.3 candidate type checking, all 324 tests across 24 files, and `pnpm package:release` passed, including production build, SBOM/license checks, zero-advisory dependency audit, Squirrel installer creation, packaged dependency verification, all 12 isolated packaged runtime fixtures, and final installer verification. The isolated development trusted-publication proof and all 12 development runtime fixtures also passed. Real Electron UI checks covered the shared wheel, pointer/keyboard input, narrow Settings/reader layouts, saved-color restart persistence, automatic reset, reading-mode switching, and Escape/focus restoration.

Hosted older-installed-version download/restart, real translation-provider/Ollama checks, Narrator, and physical Windows display-scaling checks remain unrun for this release; the existing personal-use qualification scope remains in effect.

## 0.3.2 changes and qualification

Improves app readability with larger explanatory text, larger library titles/authors/progress/details, and padded Settings tab hover areas. Removes the sidebar promotional footer. Scroll-mode reading hides the publication scrollbar while retaining scrolling and corrects the book body's width so horizontal margins are equal.

The owner approved the isolated Electron preview on 2026-10-26. Final 0.3.2 candidate type checking, all 322 tests across 24 files, and `pnpm package:release` passed, including production build, SBOM/license checks, zero-advisory dependency audit, Squirrel installer creation, packaged dependency verification, all 12 isolated packaged runtime fixtures, and final installer verification. The development trusted-publication proof and all 12 development runtime fixtures also passed. Real Electron inspection covered Settings keyboard navigation/focus and narrow layouts, library typography/long titles at normal and narrow widths, and scroll-mode alignment and wheel scrolling at 1200px and 600px widths.

Hosted older-installed-version download/restart, real translation-provider/Ollama checks, Narrator, and physical Windows display-scaling checks remain unrun for this release; the existing personal-use qualification scope remains in effect.

## 0.3.1 changes and qualification

Adds ZPK, Lara Translate, and Traduck account configuration and translation. Cloud fallback order is Microsoft → ZPK → Lara → Traduck → DeepL, starting with the saved current provider. For unclear ZPK/Lara translation failures, Leaf sends the fixed phrase “Guten Tag.” once; another unclear failure is treated as exhausted allowance. Explicit authentication, network, timeout, and throttling errors retain their specific handling.

The owner approved the isolated Electron preview on 2026-10-26. Final 0.3.1 candidate verification passed type checking, all 322 tests across 24 files, and the full Windows release pipeline: production build, SBOM/license checks, zero-advisory dependency audit, Squirrel installer creation, packaged dependency verification, all 12 isolated packaged runtime fixtures, and final installer verification. The earlier development trusted-publication proof also passed. Credential protection, restart persistence, keyboard/focus access, and narrow layout were checked in the isolated app. Live provider requests, real Ollama/GPU-memory release, hosted older-installed-version download/restart, Narrator, and physical display-scaling checks remain unrun.

## 0.3.0 changes and qualification

Cloud translation adds user-owned Microsoft Translator and DeepL accounts alongside local Ollama. Translation service selection, status, and local model controls share Reader settings with appearance controls. Switching from Ollama to cloud releases the local translation model; returning to local requires an explicit Load. Confirmed cloud allowance exhaustion can switch to another configured cloud provider and stay there. Amazon Translate is not supported; retired app-owned credentials are removed by migration.

On 2026-10-25, version 0.3.0 passed type checking, all 276 tests across 23 files, and the full Windows release pipeline: license checks, zero-advisory dependency audit, Squirrel installer creation, packaged dependency verification, all 12 isolated packaged runtime fixtures, and final installer verification. The staged source and packaged app were checked to exclude account data and runtime databases.

See [account setup](../product/CLOUD-TRANSLATION-SETUP.md) and [qualification scope](QUALIFICATION.md#e07-cloud-translation). Credentials remain in Windows-protected local app storage and are not part of the installer or repository. Real-provider allowance/quality checks, physical GPU-memory release, hosted older-version download/restart, Narrator, and physical display-scaling checks remain unrun for this candidate.

## 0.2.3 verification

On 2026-10-24, type checking, all 163 unit/regression tests, and `pnpm package:release` passed on Windows x64. The release build produced the 0.2.3 installer and Squirrel update package, passed license and packaged-dependency checks, and passed all 12 packaged runtime fixtures with an isolated profile. The completed dependency audit reported zero advisories after updating Zod to 4.6.6 and pinning patched Undici and fast-uri versions. A regression test verifies that oversized selection rectangle arrays are rejected before their contents are validated.

The background color wheel now preserves its spectrum when the shared button hover style applies. In the packaged app with an isolated profile, hover, dragging, pointer and keyboard selection, visible keyboard focus, applying a color, and settings persistence passed. Reintroducing the previous hover rule reproduced the missing spectrum. The real older-installed-version hosted download/restart flow, Narrator, and physical-DPI qualification remain unrun for this release.

## 0.2.2 verification

On 2026-10-23, type checking and all 162 unit/regression tests passed on Windows x64. The release build produced the 0.2.2 installer and Squirrel update package, passed license and packaged-dependency checks, and passed all 12 packaged runtime fixtures with an isolated profile. The final installer/dependency verification passed on retry after the audit service initially returned an invalid response; the completed audit reported zero advisories. Electron was patched to 42.11.18 and the build-only `ip-address` dependency to 10.7.4 to resolve the advisories found during release preparation.

The owner approved the single-page/two-page behavior after testing the worktree app. The real older-installed-version hosted download/restart flow, Narrator, and physical-DPI qualification remain unrun for this release.

## 0.2.1 verification

On 2026-10-22, `pnpm check`, all 159 unit/regression tests, and `pnpm package:release` passed on Windows x64. The release pipeline built the installer, checked dependencies/licenses and packaged contents, and passed all 12 packaged runtime fixtures with an isolated test profile. The App updates tab was also inspected through simulated download/ready states in a browser with a mocked desktop API. The real older-installed-version hosted download/restart flow and Narrator/physical-DPI checks remain unrun for this candidate.

No dependencies or renderer network permissions were added for this feature. Update checks/downloads occur in the main process through Electron/Squirrel.
