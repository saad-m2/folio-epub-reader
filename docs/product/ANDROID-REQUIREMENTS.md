# Android product requirements

Status: planned product, not implemented or qualified. Records owner decisions through 2026-10-30 and explicitly open choices. This document owns Android behavior and scope. Frameworks, code reuse, native services, prototype evidence and delivery estimates live in the separate [architecture proposal](../architecture/ANDROID-PROPOSAL.md).

## Scope and platforms

- Build for personal use on both phones and tablets, from Android 12 through the latest stable version at qualification. Exact test devices and versions remain to be recorded; intended support is not a qualification claim.
- Offer the current desktop reading capabilities and supported book formats, with the Android differences defined here. Use the [desktop product definition](PRODUCT.md) as the baseline for behavior not explicitly adapted below. Windows behavior is not changed by these Android decisions.
- Support ordinary, non-DRM reflowable EPUB 2/3 books. The desktop unsupported-publication rules still apply, including fixed-layout, script-dependent and DRM-protected books and unsupported media-overlay/read-aloud features. Additional formats are not part of this release.
- Ordinary reading is offline and independent of translation setup or a Leaf account. Cloud translation requires internet access and the user's provider credentials. Reading an original held by a cloud document provider requires that original to be available locally for offline use.
- All five desktop cloud translation services are required for the first release. A reading-only alpha is an internal milestone and does not complete the agreed release scope.
- Provide a personally installable Android APK. Google Play and public distribution are outside the current scope. Personal update behavior remains open below.
- Keep existing Leaf principles for original-file ownership, explicit optional translation, and no-fee/open-source dependencies from the desktop product definition.

## Library and file ownership

Include all three ways to add books:

1. **Add books inside Leaf:** select one or several EPUBs through the system file picker, then return to the library.
2. **Open with Leaf:** choose Leaf when opening an EPUB from a file manager; add it to the library and open it.
3. **Share to Leaf:** receive an EPUB shared by another app. The exact navigation after sharing remains a design detail.

Books can remain in different user-selected locations exposed by Android; no single Leaf book folder is required. Leaf references originals and never copies them into an app-managed collection or modifies, moves or deletes them. If another app supplies only temporary access, ask the user to select the saved original before creating a lasting library reference.

Retain the desktop library capabilities: book covers, titles/authors and progress, most-recently-opened ordering, duplicate/replacement handling, and friendly validation failures. Replacement validates the new book and preserves progress when it can be restored reliably, otherwise resets it with an explanation. Manual removal requires confirmation and clears the Leaf entry and progress without touching the original.

When deletion of an original is established, **automatically remove its Android library entry and erase all progress for that book**. Re-adding it must not recover the erased progress. This overrides the desktop behavior of retaining a missing-file entry.

Temporary provider unavailability, revoked permission, a moved file or disconnected storage is not proof of deletion. Retain the entry and explain the access problem when deletion cannot be established.

## Reading and appearance

Use the [approved Android design](../design/README.md#android) with Leaf’s charcoal and sage palette. Provide Home with Continue Reading, a separate Library with reading-state filters, and navigation adapted for phones and tablets. Keep the reader visually close to desktop Leaf, with controls adapted for touch.

- Retain continuous scrolling as the initial default and page-by-page reading. Mode and appearance preferences remain global, matching desktop scope.
- Retain the single-page/two-page pagination preference with a single-page fallback on narrow screens.
- Support sideways swipes and edge taps for page turning, with easy independent enable/disable controls.
- Preserve table-of-contents navigation, chapter/progress information, text selection and the desktop appearance capabilities: fonts, font size, margins, line/paragraph spacing, reader themes and custom background/font colors. A default font works offline; downloaded fonts remain usable offline. Application-surface styling belongs to the new Android design.
- Preserve native long-press selection and handle dragging. Page-turn gestures must not interfere with selection or scrolling. Support accessible touch targets, TalkBack, large system text and Android Back behavior; detailed navigation design remains open.
- Preserve the desktop external-link behavior: book content does not silently fetch remote resources; an explicitly activated external HTTPS link requires destination confirmation and opens in the system browser. Unsupported external destinations are not opened.

### Position and returning to the app

Normal launch opens the library. Returning to an ongoing reading session after switching apps or locking the screen resumes the same book and reading position. Recover the saved position after interruption/process death; qualification must report any measured loss of recent progress honestly.

Preserve the current passage through rotation, resizing and appearance changes, as well as mode/layout changes and reopening. Reflow may move the passage within the viewport or change page numbers; it must not deliberately jump to the section start. Temporary keyboard/inset changes must also avoid losing the passage. Follow Android's orientation behavior; do not provide an in-app orientation lock. This Android passage-preservation requirement overrides the desktop appearance/window section-start rule.

Decision evidence: Kindle and Kobo mobile help document orientation controls but do not specify precise passage restoration after reflow. KOReader's implementation preserves its text position through appearance and orientation/size changes. This was documentation/source inspection, not hands-on qualification of those apps. [Kindle mobile settings](https://digprjsurvey.amazon.co.uk/csad/help/node/TABlJ4ot69emTO8jJG), [Kobo mobile settings](https://help.kobo.com/hc/en-us/articles/360017865293-Adjust-page-margins-line-spacing-and-more-on-the-Kobo-Books-app-iOS-Android), [KOReader restoration](https://github.com/koreader/koreader/blob/master/frontend/apps/reader/modules/readerrolling.lua#L939-L1062).

### Optional reading conveniences

Include all of the following as optional controls; initial defaults remain design work:

- **Keep screen awake** while reading.
- **Full-screen reading**, hiding system bars until needed.
- **Volume-button page turning** while reading.
- **Reading brightness**, with an explicit **Use system brightness** toggle. The user can choose system brightness or a Leaf reading override; the override must not change brightness outside Leaf.

## Cloud translation

The first release includes these services and user-owned credential inputs:

| Service | Credentials |
| --- | --- |
| Microsoft Translator | API key and optional region |
| ZPK | Application ID and API key |
| Lara Translate | Access key ID and access key secret |
| Traduck | API key |
| DeepL | API key |

Preserve German-to-English selected-text translation and the desktop provider behavior in [product section 10](PRODUCT.md#10-ai-translation), with the Android result presentation below:

- Configure/remove accounts and run explicit availability checks in Settings. Choose the current service in Settings or reader settings. Reading works without configured accounts.
- Translate only after the explicit **Translate** action. Selection, provider choice, book opening and app startup never send book text. Android has no local model Load/Unload controls in the first release.
- Start with the saved current provider. After eligible exhaustion, use the fixed order **Microsoft -> ZPK -> Lara -> Traduck -> DeepL**, skipping unavailable or already attempted providers, and persist the new current provider. Do not automatically return to a recovered provider.
- Preserve the approved ZPK/Lara fixed-sentence diagnostic and inferred-exhaustion exception. Explicit authentication, throttling, network, timeout, invalid-request/output and cancellation failures stop the chain. Do not silently retry selected text or fall back to local inference.
- Preserve provider-specific manual checks, quota explanations, exhaustion persistence and recovery. Do not perform background availability checks or assume all allowances reset monthly. See the [cloud setup guide](CLOUD-TRANSLATION-SETUP.md) for provider setup and checks.
- Retain the desktop selection limit and friendly loading/error/retry behavior. Show bounded plain-text results in an **expandable bottom sheet with Copy**, keeping the selected source passage accessible.
- Never persist or log selection text, translation text or raw responses. Translation history is outside the scope.
- Cancel invalidated requests and discard late results after selection, account, provider, book or session changes. The final policy for a brief app switch/screen lock remains open; backgrounding alone has not been assigned a request-cancellation or transient-result-retention rule.

## Deferred work

**Local translation:** deferred, with room for smaller on-device models later. The initial Android app exposes only the implemented cloud services. Desktop Ollama remains supported. Future local work needs separate product/quality qualification and explicit model download/load and Translate actions.

**Bluetooth transfer:** deferred until after the first Android release. The requested scope is settings, book progress and optional cloud-provider credentials over Bluetooth, without Wi-Fi sync or EPUB transfer. Device pairs (Windows/Android and/or Android/Android), manual versus automatic operation, conflict handling and credential-transfer consent still need agreement.

The other [desktop MVP exclusions](PRODUCT.md#12-mvp-boundaries), such as bookmarks, highlights, notes, search, read-aloud and additional formats, are not brought into the initial Android release by desktop feature parity. Android's three approved book entry points are defined above independently of Windows file-association/import exclusions.

## Open product and design details

- **Brief translation interruptions:** confirm whether selection and completed results remain in memory after an app switch/screen lock, and whether an unfinished request is cancelled with explicit Retry or allowed to complete. The discussion favored retaining transient context but did not resolve the final request policy. Do not infer permission for background translation or persist translation history.
- **Android frontend details:** refine mobile control placement, post-Share navigation and initial defaults for the optional reading conveniences as those stories are implemented.
- **Personal updates:** decide manual APK updates versus an explicit in-app check/download flow before release.
- **Future Bluetooth work:** device combinations, initiation, conflict handling and credential transfer remain deferred decisions, not blockers for the initial reader.

The architecture proposal owns technical feasibility questions and evidence. Splitting these documents does not approve unresolved product choices or qualify an Android build.
