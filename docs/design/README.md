# Design and UI

The approved direction is Design A, Quiet bookshelf, implemented in the live React renderer under the Leaf name. [Prototype and design rationale](frontend-a/README.md) and the [standalone HTML](frontend-a/index.html) retain the approved visual reference with branding updated to Leaf. Prototype imports, pagination, fonts, and translation are simulated; use the application source for implemented behavior.

## Android

The approved [Android design reference](android/index.html) uses the Play Books and ReadEra concept. Keep Leaf's charcoal and sage surfaces, a Home screen centered on Continue Reading, a Library with reading-state filters, and Settings. Use a bottom navigation bar on phones and a side rail on tablets. The reader retains Leaf's quiet page and puts Contents and Appearance within reach. Use the [Android requirements](../product/ANDROID-REQUIREMENTS.md) for product behavior. The HTML uses sample books and simulated actions.

## Launcher icon

Leaf uses the approved open-book artwork with a leaf bookmark. Windows packages the [multi-resolution icon](../../assets/leaf.ico) for the app and installer. Android uses the same artwork in its [adaptive launcher layer](../../android/leaf-app/android/app/src/main/res/drawable-nodpi/leaf_launcher.png), framed to fit round launcher masks.

## Current visual rules

- Library and Settings use fixed charcoal surfaces, muted sage actions, thin borders, restrained corners, and book-led hierarchy.
- Explanatory copy uses 14px body text or 13px supporting text, including at narrow widths. Settings tabs have padded, rounded hover areas and retain a sage selection underline and visible keyboard focus.
- Library book titles use 15px text with up to two lines; authors and book details use readable supporting text. The sidebar ends with Settings, without a promotional footer.
- Reader themes are System, Light, Dark, and Sepia, independent of the fixed-dark app shell.
- Custom reading colors use one wheel with a **Background / Font** segmented selector and a combined preview. Keep the selected target visible and keyboard accessible; font colors can be reset to automatic contrast.
- Scroll-mode reading hides the publication scrollbar without disabling scrolling, and fits the book body between equal horizontal reading margins.
- Cover grid, selected-book details, and continue-reading information use actual library state. Narrow layouts use a compact details dialog.
- Reader controls, TOC, appearance, and translation surfaces share the visual system. Keep focus visible, contain focus in modal overlays, and restore it on dismissal.
- The general **Reader settings** panel groups appearance with translation-service selection/status and local Load/Unload. Keep cloud credential setup in main Settings and avoid separate top-right translation controls.
- Model loading and selected-text translation remain separate actions. UI polish must preserve source-file ownership, reader continuity, native confirmations, and offline reading.

## Implementation map

| Change | Start in |
| --- | --- |
| Routes, library operations and data flow | [app.tsx](../../src/renderer/app.tsx) |
| Library cards, details, compact interactions | [library-view.tsx](../../src/renderer/library-view.tsx) |
| Reader controls, overlays and translation surfaces | [reader.tsx](../../src/renderer/reader.tsx) |
| Preferences, fonts, model guidance and About | [settings.tsx](../../src/renderer/settings.tsx), [settings-updates.tsx](../../src/renderer/settings-updates.tsx) |
| Shared buttons, dialogs, icons and fallback covers | [ui.tsx](../../src/renderer/ui.tsx) |
| Tokens and live styles | [style.css](../../src/renderer/style.css), [app.css](../../src/renderer/app.css), [reader.css](../../src/renderer/reader.css) |
| Styles applied within book content | [reader-adapter.ts](../../src/renderer/reader-adapter.ts) |

The [frontend integration record](../historical/reviews/FRONTEND-IMPLEMENTATION.md) reports the checks made during integration. Its fixed test count and runtime journeys are historical evidence. A new change needs relevant verification; physical Windows display scaling and Narrator are separate from responsive window inspection. See [development checks](../workflow/AGENT-GUIDELINES.md#choose-checks-for-the-change) and [release qualification](../release/QUALIFICATION.md).
