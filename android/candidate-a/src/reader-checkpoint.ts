import {
  ReaderAdapter,
  type ReaderSelection,
  type ReaderSnapshot,
  type TocItem,
} from "../../../src/renderer/reader-adapter";
import { validatePublicationProfile } from "../../../src/renderer/publication-validation";
import type { Appearance, ReaderLocation, ReaderMode } from "../../../src/shared/contracts";

const BRIDGE_GLOBALS = [
  "androidBridge",
  "Capacitor",
  "CapacitorCookiesAndroidInterface",
  "CapacitorHttpAndroidInterface",
] as const;

type FixtureId = "epub3" | "epub2";

type PassageMarkerSpec = {
  label: string;
  id?: string;
  selector?: string;
  expectedText: string;
};

type FixtureSpec = {
  id: FixtureId;
  label: string;
  versionLabel: string;
  url: string;
  markers: ReadonlyArray<PassageMarkerSpec>;
  preferredSelectionIds: ReadonlyArray<string>;
  chapters: Readonly<Record<string, string>>;
  css: {
    selector: string;
    borderLeft: string;
    paddingLeft: string;
  };
};

const FIXTURE_CSS = {
  selector: ".leaf-css-marker",
  borderLeft: "4px",
  paddingLeft: "12px",
} as const;

const FIXTURES: Record<FixtureId, FixtureSpec> = {
  epub3: {
    id: "epub3",
    label: "sample.epub",
    versionLabel: "EPUB 3 (Nav)",
    url: "./generated/sample.epub",
    markers: [
      {
        label: "#inner",
        id: "inner",
        expectedText: "Nested navigation resolves inside the first chapter.",
      },
      {
        label: "h1:Second",
        selector: "h1",
        expectedText: "Second",
      },
      {
        label: "#two-anchor",
        id: "two-anchor",
        expectedText: "Second chapter anchor marker for EPUB 3 Nav navigation checks.",
      },
    ],
    preferredSelectionIds: ["inner", "two-anchor"],
    chapters: { "one.xhtml": "First", "two.xhtml": "Second" },
    css: FIXTURE_CSS,
  },
  epub2: {
    id: "epub2",
    label: "sample-epub2.epub",
    versionLabel: "EPUB 2 (NCX)",
    url: "./generated/sample-epub2.epub",
    markers: [
      {
        label: "#ch1-marker",
        id: "ch1-marker",
        expectedText: "Toy EPUB 2 chapter one passage for benign reader verification.",
      },
      {
        label: "#ch2-anchor",
        id: "ch2-anchor",
        expectedText: "Toy EPUB 2 chapter two anchor marker for NCX navigation checks.",
      },
    ],
    preferredSelectionIds: ["ch1-marker", "ch2-anchor"],
    chapters: { "chapter1.xhtml": "Chapter 1", "chapter2.xhtml": "Chapter 2" },
    css: FIXTURE_CSS,
  },
};

const APPEARANCE_PRESETS: ReadonlyArray<{ label: string; appearance: Appearance }> = [
  {
    label: "Light 18px",
    appearance: {
      theme: "light",
      fontSize: 18,
      margin: 20,
      lineHeight: 1.5,
      paragraphSpacing: 0.75,
      fontFamily: "Liberation Sans Reader",
    },
  },
  {
    label: "Sepia 22px",
    appearance: {
      theme: "sepia",
      fontSize: 22,
      margin: 28,
      lineHeight: 1.7,
      paragraphSpacing: 1,
      fontFamily: "Liberation Sans Reader",
    },
  },
  {
    label: "Dark 20px",
    appearance: {
      theme: "dark",
      fontSize: 20,
      margin: 24,
      lineHeight: 1.6,
      paragraphSpacing: 0.85,
      fontFamily: "Liberation Sans Reader",
    },
  },
];

type FrameAudit = {
  frameCount: number;
  inspectedFrameCount: number;
  sandboxSummary: string;
  scriptsDisabled: boolean;
  exposedGlobals: string[];
  passageFound: boolean;
  matchedMarkers: string[];
  cssSummary: string;
  imageSummary: string;
  computedStyle: string;
};

function requireElement<T extends HTMLElement>(selector: string): T {
  const element = document.querySelector<T>(selector);
  if (!element) throw new Error(`Missing required diagnostic element: ${selector}`);
  return element;
}

function boundedPreview(value: string | undefined, maxLength = 60): string {
  if (!value) return "none";
  const singleLine = value.replace(/\s+/g, " ").trim();
  if (!singleLine) return "none";
  return singleLine.length > maxLength ? `${singleLine.slice(0, maxLength)}...` : singleLine;
}

function flattenToc(items: ReadonlyArray<TocItem>, depth = 0): Array<{ item: TocItem; depth: number }> {
  const result: Array<{ item: TocItem; depth: number }> = [];
  for (const item of items) {
    result.push({ item, depth });
    if (item.children.length > 0) {
      result.push(...flattenToc(item.children, depth + 1));
    }
  }
  return result;
}

function parseTocTarget(item: TocItem, fixture: FixtureSpec | undefined): NavigationTarget {
  const hash = item.href.indexOf("#");
  const base = hash >= 0 ? item.href.slice(0, hash) : item.href;
  const name = base.slice(base.lastIndexOf("/") + 1);
  return {
    href: name,
    fragment: hash >= 0 ? item.href.slice(hash + 1) : undefined,
    heading: fixture?.chapters[name],
  };
}

function countPublicationStylesheetRules(doc: Document): { sheetCount: number; ruleCount: number } {
  let sheetCount = 0;
  let ruleCount = 0;
  for (const sheet of Array.from(doc.styleSheets)) {
    // Stylesheet nodes come from the frame's realm, so compare by id rather
    // than using `instanceof` against this document's constructors.
    if ((sheet.ownerNode as Element | null)?.id === "reader-user-v1") {
      continue;
    }
    sheetCount++;
    try {
      ruleCount += sheet.cssRules.length;
    } catch {
      // Cross-origin or unloaded stylesheet cannot be inspected.
    }
  }
  return { sheetCount, ruleCount };
}

type PublicationStyleProof = {
  sheet: string;
  ruleCount: number;
  computedBorderLeft: string;
  computedPaddingLeft: string;
};

/**
 * Proves the rendered chapter actually carries the publication's own stylesheet,
 * not merely styles injected by the shared adapter. The lookup requires a
 * fixture-specific selector and declaration to exist in a stylesheet other than
 * the adapter's `#reader-user-v1` sheet, then confirms the same declaration won
 * the cascade on a rendered marker element.
 */
function publicationStylesheetProof(
  doc: Document,
  spec: FixtureSpec["css"],
): PublicationStyleProof | undefined {
  let matched: { sheet: string; ruleCount: number } | undefined;

  for (const sheet of Array.from(doc.styleSheets)) {
    const owner = sheet.ownerNode as Element | null;
    // Stylesheet nodes and rules come from the frame's realm; `instanceof`
    // checks against this document's constructors would always fail.
    if (owner?.id === "reader-user-v1") {
      continue;
    }
    let rules: CSSRuleList;
    try {
      rules = sheet.cssRules;
    } catch {
      continue;
    }
    const hasFixtureRule = Array.from(rules).some((rule) => {
      const styleRule = rule as CSSStyleRule;
      return (
        typeof styleRule.selectorText === "string" &&
        styleRule.selectorText === spec.selector &&
        styleRule.style?.getPropertyValue("border-left-width") === spec.borderLeft &&
        styleRule.style.getPropertyValue("padding-left") === spec.paddingLeft
      );
    });
    if (hasFixtureRule) {
      const href = owner?.getAttribute("href") ?? sheet.href;
      matched = { sheet: href ?? "(inline)", ruleCount: rules.length };
      break;
    }
  }

  if (!matched) return undefined;
  const element = doc.querySelector(spec.selector);
  const view = doc.defaultView;
  if (!element || !view) return undefined;
  const style = view.getComputedStyle(element);
  return {
    sheet: matched.sheet,
    ruleCount: matched.ruleCount,
    computedBorderLeft: style.borderLeftWidth,
    computedPaddingLeft: style.paddingLeft,
  };
}

type FrameEvidence = {
  visibleCount: number;
  activeTitle: string;
  activeOffset: number;
  activeScroll: number;
  heading: string;
  topBlockId: string;
  topBlockTag: string;
  topBlockLabel: string;
  topBlockOffset: number;
  visibleFrames: string;
  visibleElementIds: ReadonlyMap<string, { offsetX: number; offsetY: number }>;
};

function emptyFrameEvidence(): FrameEvidence {
  return {
    visibleCount: 0,
    activeTitle: "none",
    activeOffset: 0,
    activeScroll: 0,
    heading: "none",
    topBlockId: "none",
    topBlockTag: "none",
    topBlockLabel: "none",
    topBlockOffset: 0,
    visibleFrames: "none",
    visibleElementIds: new Map(),
  };
}

function blockLabel(element: Element): string {
  const tag = element.tagName.toLowerCase();
  const id = element.id ? `#${element.id}` : "";
  const text = boundedPreview(element.textContent ?? "", 28);
  return text === "none" ? `${tag}${id}` : `${tag}${id} "${text}"`;
}

type ViewportRect = {
  left: number;
  top: number;
  right: number;
  bottom: number;
  width: number;
  height: number;
};

/**
 * Measures the host element's inner content box (excluding border and padding)
 * so frame offsets and viewport intersections align with the actual reader
 * surface rather than the host's outer border box.
 */
function contentViewportRect(host: HTMLElement): ViewportRect {
  const rect = host.getBoundingClientRect();
  const style = window.getComputedStyle(host);
  const leftInset = (parseFloat(style.borderLeftWidth) || host.clientLeft || 0) + (parseFloat(style.paddingLeft) || 0);
  const topInset = (parseFloat(style.borderTopWidth) || host.clientTop || 0) + (parseFloat(style.paddingTop) || 0);
  const rightInset = (parseFloat(style.borderRightWidth) || 0) + (parseFloat(style.paddingRight) || 0);
  const bottomInset = (parseFloat(style.borderBottomWidth) || 0) + (parseFloat(style.paddingBottom) || 0);
  const left = rect.left + leftInset;
  const top = rect.top + topInset;
  const right = Math.max(left, rect.right - rightInset);
  const bottom = Math.max(top, rect.bottom - bottomInset);
  return { left, top, right, bottom, width: right - left, height: bottom - top };
}

/**
 * Measures what is actually visible in the rendered reader, independently of
 * the requested TOC target. The active frame is chosen along the reading axis
 * (vertical for continuous, horizontal for paginated) from frames that
 * intersect the reader host content viewport, so a buffered offscreen frame
 * can never be mistaken for the visible one.
 */
function collectFrameEvidence(host: HTMLElement, mode: ReaderMode): FrameEvidence {
  const hostRect = contentViewportRect(host);
  const frames: Array<{
    title: string;
    offsetX: number;
    offsetY: number;
    scroll: number;
    document: Document;
  }> = [];

  for (const frame of Array.from(host.querySelectorAll("iframe"))) {
    const document = frame.contentDocument;
    if (!document) continue;
    const rect = frame.getBoundingClientRect();
    const intersects =
      rect.right > hostRect.left + 1 &&
      rect.left < hostRect.right - 1 &&
      rect.bottom > hostRect.top + 1 &&
      rect.top < hostRect.bottom - 1;
    if (!intersects) continue;
    frames.push({
      title: document.title || "(untitled)",
      offsetX: rect.left - hostRect.left,
      offsetY: rect.top - hostRect.top,
      scroll: Math.round(document.scrollingElement?.scrollTop ?? document.documentElement.scrollTop),
      document,
    });
  }

  if (frames.length === 0) return emptyFrameEvidence();

  const paginated = mode === "paginated";
  frames.sort((a, b) => (paginated ? a.offsetX - b.offsetX : a.offsetY - b.offsetY));
  const active =
    [...frames].reverse().find((frame) => (paginated ? frame.offsetX : frame.offsetY) <= 1) ?? frames[0]!;
  const activeOffset = paginated ? active.offsetX : active.offsetY;
  const heading = boundedPreview(active.document.querySelector("h1")?.textContent ?? "", 28);

  let topBlockId = "none";
  let topBlockTag = "none";
  let topBlockLabel = "none";
  let topBlockOffset = 0;
  const visibleElementIds = new Map<string, { offsetX: number; offsetY: number }>();
  const blocks = Array.from(
    active.document.body?.querySelectorAll("h1,h2,h3,h4,h5,h6,p,li,blockquote,img") ?? [],
  );
  for (const block of blocks) {
    const rect = block.getBoundingClientRect();
    const x = rect.left + active.offsetX;
    const y = rect.top + active.offsetY;
    const right = rect.right + active.offsetX;
    const bottom = rect.bottom + active.offsetY;
    const blockVisible =
      right > 1 &&
      x < hostRect.width - 1 &&
      bottom > 1 &&
      y < hostRect.height - 1;
    if (!blockVisible) continue;
    if (block.id) {
      visibleElementIds.set(block.id, { offsetX: Math.round(x), offsetY: Math.round(y) });
    }
    if (topBlockTag === "none") {
      topBlockId = block.id || "none";
      topBlockTag = block.tagName.toLowerCase();
      topBlockLabel = blockLabel(block);
      topBlockOffset = Math.round(paginated ? x : y);
    }
  }

  const visibleFrames = frames
    .map((frame) => `"${frame.title}"@${Math.round(paginated ? frame.offsetX : frame.offsetY)}px`)
    .join(", ");

  return {
    visibleCount: frames.length,
    activeTitle: active.title,
    activeOffset: Math.round(activeOffset),
    activeScroll: active.scroll,
    heading,
    topBlockId,
    topBlockTag,
    topBlockLabel,
    topBlockOffset,
    visibleFrames,
    visibleElementIds,
  };
}

type NavigationTarget = { href: string; heading?: string; fragment?: string };

function describeTargetCheck(
  evidence: FrameEvidence,
  captured: ReaderLocation | undefined,
  target: NavigationTarget | undefined,
  mode: ReaderMode,
): string {
  if (!target) return "none (open the book, then use a TOC entry)";
  const capturedBase = (captured?.href ?? "").split("#")[0]!;
  const capturedName = capturedBase.slice(capturedBase.lastIndexOf("/") + 1);
  const hrefOk = capturedName === target.href;
  const headingOk = !target.heading || evidence.heading === target.heading;

  if (target.fragment) {
    const markerPos = evidence.visibleElementIds.get(target.fragment);
    const markerVisible = markerPos !== undefined;
    const markerAligned =
      mode === "paginated"
        ? markerVisible
        : markerVisible && (evidence.topBlockId === target.fragment || (markerPos.offsetY >= -4 && markerPos.offsetY <= 48));
    const markerDetail = markerPos
      ? `#${target.fragment}@(${markerPos.offsetX},${markerPos.offsetY})px`
      : `not visible (top=${evidence.topBlockLabel})`;
    return [
      `TOC ${target.href}#${target.fragment}`,
      `chapter=${capturedName || "none"} ${hrefOk ? "OK" : "WRONG"}`,
      `activeHeading="${evidence.heading}" ${headingOk ? "OK" : "WRONG"}`,
      `marker=${markerDetail} ${markerAligned ? "OK" : "WRONG"}`,
      hrefOk && headingOk && markerAligned ? "PASS" : "FAIL",
    ].join(" | ");
  }

  const topIsHeading = evidence.topBlockTag === "h1";
  return [
    `TOC ${target.href}`,
    `chapter=${capturedName || "none"} ${hrefOk ? "OK" : "WRONG"}`,
    `activeHeading="${evidence.heading}" ${headingOk ? "OK" : "WRONG"}`,
    `top=${evidence.topBlockLabel} ${topIsHeading ? "OK" : "WRONG (not chapter heading)"}`,
    hrefOk && headingOk && topIsHeading ? "PASS" : "FAIL",
  ].join(" | ");
}

function auditReaderFrames(
  host: HTMLElement,
  fixture: FixtureSpec | undefined,
  observeImage: (image: HTMLImageElement) => void,
): FrameAudit {
  const frames = Array.from(host.querySelectorAll("iframe"));
  if (frames.length === 0) {
    return {
      frameCount: 0,
      inspectedFrameCount: 0,
      sandboxSummary: "none",
      scriptsDisabled: false,
      exposedGlobals: [],
      passageFound: false,
      matchedMarkers: [],
      cssSummary: "none",
      imageSummary: "none",
      computedStyle: "none",
    };
  }

  const sandboxes: string[] = [];
  let inspectedFrameCount = 0;
  let scriptsDisabled = true;
  const exposedGlobals = new Set<string>();
  const matchedMarkers = new Set<string>();
  let cssSummary = "not in active chapter";
  let cssPassed = false;
  let imageSummary = "not in active chapter";
  let imagePassed = false;
  let computedStyle = "unavailable";

  for (const frame of frames) {
    const sandbox = frame.getAttribute("sandbox") ?? "(missing)";
    sandboxes.push(sandbox);
    if (!frame.sandbox.contains("allow-same-origin") || frame.sandbox.contains("allow-scripts")) {
      scriptsDisabled = false;
    }

    const frameWindow = frame.contentWindow;
    const frameDocument = frame.contentDocument;
    if (frameWindow && frameDocument) {
      inspectedFrameCount++;
      for (const name of BRIDGE_GLOBALS) {
        if (name in frameWindow) exposedGlobals.add(name);
      }
    }

    if (frameDocument && frameWindow) {
      if (fixture) {
        for (const marker of fixture.markers) {
          const el = marker.id
            ? frameDocument.getElementById(marker.id)
            : marker.selector
              ? frameDocument.querySelector(marker.selector)
              : null;
          const text = el?.textContent?.trim();
          if (text && text.includes(marker.expectedText)) {
            matchedMarkers.add(marker.label);
          }
        }
      }

      if (!cssPassed && fixture) {
        const proof = publicationStylesheetProof(frameDocument, fixture.css);
        if (proof) {
          // WebView snaps borders to device pixels. Keep the fixture rule and padding checks exact.
          const pixelTolerance = 1 / (frameDocument.defaultView?.devicePixelRatio || 1);
          if (
            Math.abs(parseFloat(proof.computedBorderLeft) - parseFloat(fixture.css.borderLeft)) <= pixelTolerance &&
            proof.computedPaddingLeft === fixture.css.paddingLeft
          ) {
            cssPassed = true;
            cssSummary = `PASS (publication rule ${fixture.css.selector}, rules=${proof.ruleCount}, borderLeft=${proof.computedBorderLeft}, paddingLeft=${proof.computedPaddingLeft})`;
          } else {
            cssSummary = `CHECK (publication rule ${fixture.css.selector}, rules=${proof.ruleCount}, borderLeft=${proof.computedBorderLeft}, paddingLeft=${proof.computedPaddingLeft})`;
          }
        } else {
          const { sheetCount, ruleCount } = countPublicationStylesheetRules(frameDocument);
          cssSummary = `CHECK (fixture stylesheet rule ${fixture.css.selector} not found; sheets=${sheetCount}, rules=${ruleCount})`;
        }
      }

      if (!imagePassed) {
        const image = frameDocument.querySelector("img");
        if (image) {
          observeImage(image);
          const src = image.getAttribute("src") ?? "";
          const scheme = src.includes(":") ? src.slice(0, src.indexOf(":") + 1) : "relative";
          const loaded = image.complete && image.naturalWidth > 0 && image.naturalHeight > 0;
          if (loaded) {
            imagePassed = true;
            imageSummary = `PASS (scheme=${scheme}, ${image.naturalWidth}x${image.naturalHeight})`;
          } else {
            imageSummary = `loading (scheme=${scheme}, complete=${image.complete ? "yes" : "no"})`;
          }
        }
      }

      if (frameDocument.body && computedStyle === "unavailable") {
        const style = frameWindow.getComputedStyle(frameDocument.body);
        computedStyle = `bg=${style.backgroundColor}, color=${style.color}, fontSize=${style.fontSize}`;
      }
    }
  }

  return {
    frameCount: frames.length,
    inspectedFrameCount,
    sandboxSummary: sandboxes.join("; "),
    scriptsDisabled,
    exposedGlobals: Array.from(exposedGlobals),
    passageFound: matchedMarkers.size > 0,
    matchedMarkers: Array.from(matchedMarkers),
    cssSummary,
    imageSummary,
    computedStyle,
  };
}

function formatLocationSummary(location: ReaderLocation | undefined): string {
  if (!location) return "none";
  return [
    `href=${location.href || "(empty)"}`,
    `cfi=${location.cfi ?? "pending"}`,
    `navId=${location.navId ?? "none"}`,
    `navProgress=${typeof location.navProgress === "number" ? location.navProgress.toFixed(2) : "n/a"}`,
    `resourceProgress=${typeof location.resourceProgress === "number" ? location.resourceProgress.toFixed(2) : "n/a"}`,
    `quote=${location.quote ? `present (${location.quote.length} chars, "${boundedPreview(location.quote, 40)}")` : "pending"}`,
  ].join(" | ");
}

function initReaderCheckpoint(): void {
  const openEpub3Button = requireElement<HTMLButtonElement>("#open-epub");
  const openEpub2Button = requireElement<HTMLButtonElement>("#open-epub2");
  const modeButton = requireElement<HTMLButtonElement>("#toggle-mode");
  const appearanceButton = requireElement<HTMLButtonElement>("#toggle-appearance");
  const selectButton = requireElement<HTMLButtonElement>("#select-sample");
  const closeButton = requireElement<HTMLButtonElement>("#close-epub");
  const tocControls = requireElement<HTMLDivElement>("#toc-controls");
  const statusEl = requireElement<HTMLPreElement>("#reader-status");
  const readerHost = requireElement<HTMLDivElement>("#reader-host");

  const adapter = new ReaderAdapter(readerHost);
  let state: "Ready" | "Opening" | "Opened" | "Closed" | "Error" = "Ready";
  let lastError = "";
  let activeFixture: FixtureSpec | undefined;
  let epubByteLength = 0;
  let validationStatus = "not run";
  let mode: ReaderMode = "continuous";
  let transitionSeq = 0;
  let lastTransition = "none";
  let presetIndex = 0;
  let snapshot: ReaderSnapshot | undefined;
  let capturedLocation: ReaderLocation | undefined;
  let selection: ReaderSelection | undefined;
  let sampleSelectionChecked = false;
  let busy = false;
  let renderedTocKey = "";
  let lastTarget: NavigationTarget | undefined;
  const observedImages = new WeakSet<HTMLImageElement>();

  const captureFreshLocation = (): ReaderLocation | undefined => {
    try {
      return adapter.captureLocation();
    } catch {
      return undefined;
    }
  };

  const renderTocButtons = (): void => {
    const isOpen = state === "Opened";
    const entries = isOpen && snapshot ? flattenToc(snapshot.toc) : [];
    const nextKey = entries.map(({ item, depth }) => `${depth}:${item.id}:${item.href}:${item.label}`).join("|");

    if (nextKey !== renderedTocKey) {
      renderedTocKey = nextKey;
      tocControls.replaceChildren();
      for (const { item } of entries) {
        const button = document.createElement("button");
        button.type = "button";
        button.dataset.tocHref = item.href;
        button.dataset.tocId = item.id;
        button.textContent = `TOC: ${item.label.trim()}`;
        button.addEventListener("click", () => {
          void navigateToTocItem(item);
        });
        tocControls.append(button);
      }
    }

    for (const button of Array.from(tocControls.querySelectorAll("button"))) {
      button.disabled = busy || !isOpen;
    }
  };

  const updateControls = (): void => {
    const isOpen = state === "Opened";
    openEpub3Button.disabled = busy || (isOpen && activeFixture?.id === "epub3");
    openEpub2Button.disabled = busy || (isOpen && activeFixture?.id === "epub2");
    modeButton.disabled = busy || !isOpen;
    appearanceButton.disabled = busy || !isOpen;
    selectButton.disabled = busy || !isOpen;
    closeButton.disabled = busy || !isOpen;

    const nextMode: ReaderMode = mode === "continuous" ? "paginated" : "continuous";
    modeButton.textContent = `Switch mode (${nextMode})`;

    const nextPreset = APPEARANCE_PRESETS[(presetIndex + 1) % APPEARANCE_PRESETS.length]!;
    appearanceButton.textContent = `Apply appearance (${nextPreset.label})`;

    renderTocButtons();
  };

  const renderStatus = (): void => {
    const audit = auditReaderFrames(readerHost, activeFixture, (image) => {
      if (image.complete || observedImages.has(image)) return;
      observedImages.add(image);
      void image.decode().then(renderStatus, renderStatus);
    });
    const evidence = collectFrameEvidence(readerHost, mode);
    const preset = APPEARANCE_PRESETS[presetIndex]!;
    const flatToc = snapshot ? flattenToc(snapshot.toc) : [];
    const currentSelection = adapter.getSelection() ?? selection;
    const selectionLine = currentSelection
      ? `chars=${currentSelection.text.length} | rects=${currentSelection.rects.length} | cfi=${currentSelection.cfi ? "present" : "absent"} | preview="${boundedPreview(currentSelection.text, 50)}"`
      : "none (long-press passage in reader or tap Select sample passage)";

    const fixtureLine = activeFixture
      ? `${activeFixture.label} (${activeFixture.versionLabel}, ${epubByteLength > 0 ? `${epubByteLength} bytes` : "not loaded"})`
      : "none (not loaded)";

    const capturedLine = capturedLocation
      ? `href=${capturedLocation.href || "(empty)"} | cfi=${capturedLocation.cfi ?? "pending"} | navId=${capturedLocation.navId ?? "none"}`
      : "none";

    const lines = [
      `Reader state: ${state}`,
      ...(lastError ? [`Diagnostic error: ${lastError}`] : []),
      `Fixture: ${fixtureLine}`,
      `Publication validation (validatePublicationProfile): ${validationStatus}`,
      `Mode: ${mode} | transition=#${transitionSeq} (${lastTransition})`,
      `Book: ${snapshot ? `${snapshot.title} | toc=${flatToc.length} (top=${snapshot.toc.length}) | label=${snapshot.label}` : "not opened"}`,
      `EPUB frames: count=${audit.frameCount} | inspected=${audit.inspectedFrameCount} | sandbox=${audit.sandboxSummary} | scriptsDisabled=${audit.frameCount === 0 ? "n/a" : audit.scriptsDisabled ? "OK" : "CHECK"}`,
      `EPUB frame bridge globals: ${audit.exposedGlobals.length > 0
        ? `EXPOSED: ${audit.exposedGlobals.join(", ")} (FAIL)`
        : audit.frameCount === 0 ? "n/a"
        : audit.inspectedFrameCount !== audit.frameCount ? "inspection incomplete" : "none (PASS)"}`,
      `Sample passage in frame: ${audit.passageFound ? "OK" : "not found"} | markers=${audit.matchedMarkers.length > 0 ? audit.matchedMarkers.join(", ") : "none"}`,
      `Local CSS check: ${audit.cssSummary} | local image: ${audit.imageSummary}`,
      `Active frame: visible=${evidence.visibleCount} | active="${evidence.activeTitle}" offset=${evidence.activeOffset}px | frameScroll=${evidence.activeScroll}px | topBlock=${evidence.topBlockLabel}@${evidence.topBlockOffset}px | capturedHref=${capturedLocation?.href || "none"}`,
      `Visible frames: ${evidence.visibleFrames}`,
      `TOC target check: ${describeTargetCheck(evidence, capturedLocation, lastTarget, mode)}`,
      `Appearance: ${preset.label} | hostBg=${readerHost.style.backgroundColor || "default"} | frame ${audit.computedStyle}`,
      `Semantic location: ${formatLocationSummary(snapshot?.location)}`,
      `Captured location (captureLocation): ${capturedLine}`,
      `Selection (ReaderAdapter API): ${selectionLine}`,
      `Sample selection probe: ${sampleSelectionChecked ? "PASS" : "not verified"}`,
    ];
    statusEl.textContent = lines.join("\n");
    updateControls();
  };

  async function openFixture(fixture: FixtureSpec): Promise<void> {
    busy = true;
    state = "Opening";
    lastError = "";
    activeFixture = fixture;
    epubByteLength = 0;
    validationStatus = "running";
    snapshot = undefined;
    capturedLocation = undefined;
    selection = undefined;
    sampleSelectionChecked = false;
    mode = "continuous";
    presetIndex = 0;
    lastTarget = undefined;
    renderStatus();

    try {
      const response = await fetch(fixture.url, { cache: "no-store" });
      if (!response.ok) {
        throw new Error(`Failed to fetch bundled fixture ${fixture.label} (${response.status})`);
      }
      const archiveBytes = await response.arrayBuffer();
      if (archiveBytes.byteLength === 0) {
        throw new Error(`Bundled fixture ${fixture.label} is empty`);
      }
      epubByteLength = archiveBytes.byteLength;

      try {
        await validatePublicationProfile(archiveBytes);
        validationStatus = "PASS";
      } catch (validationError) {
        validationStatus = `FAIL (${validationError instanceof Error ? validationError.message : String(validationError)})`;
        throw validationError;
      }

      const openedSnapshot = await adapter.open({
        archiveBytes,
        mode,
        pageLayout: "single",
        appearance: APPEARANCE_PRESETS[presetIndex]!.appearance,
      });
      snapshot = openedSnapshot;
      capturedLocation = captureFreshLocation();
      transitionSeq++;
      lastTransition = `open:${fixture.id} (${mode})`;
      state = "Opened";
    } catch (error) {
      state = "Error";
      lastError = error instanceof Error ? error.message : String(error);
    } finally {
      busy = false;
      renderStatus();
    }
  }

  async function navigateToTocItem(item: TocItem): Promise<void> {
    if (state !== "Opened" || busy) return;
    busy = true;
    lastError = "";
    sampleSelectionChecked = false;
    renderStatus();

    try {
      lastTarget = parseTocTarget(item, activeFixture);
      const nextSnapshot = await adapter.goTo({ href: item.href, navId: item.id });
      snapshot = nextSnapshot;
      capturedLocation = captureFreshLocation();
      transitionSeq++;
      lastTransition = `toc:${item.href}`;
    } catch (error) {
      lastError = `TOC navigation failed (${item.href}): ${error instanceof Error ? error.message : String(error)}`;
    } finally {
      busy = false;
      renderStatus();
    }
  }

  adapter.subscribe((nextSnapshot) => {
    snapshot = nextSnapshot;
    if (state === "Opened") {
      capturedLocation = captureFreshLocation();
    }
    renderStatus();
  });

  adapter.subscribeSelection((nextSelection) => {
    selection = nextSelection;
    renderStatus();
  });

  openEpub3Button.addEventListener("click", () => {
    void openFixture(FIXTURES.epub3);
  });

  openEpub2Button.addEventListener("click", () => {
    void openFixture(FIXTURES.epub2);
  });

  modeButton.addEventListener("click", async () => {
    if (state !== "Opened" || busy) return;
    busy = true;
    lastError = "";
    sampleSelectionChecked = false;
    lastTarget = undefined;
    renderStatus();

    try {
      const nextMode: ReaderMode = mode === "continuous" ? "paginated" : "continuous";
      const nextSnapshot = await adapter.setMode(
        nextMode,
        APPEARANCE_PRESETS[presetIndex]!.appearance,
        "single",
      );
      mode = nextMode;
      snapshot = nextSnapshot;
      capturedLocation = captureFreshLocation();
      transitionSeq++;
      lastTransition = `mode:${nextMode}`;
    } catch (error) {
      lastError = `mode switch failed: ${error instanceof Error ? error.message : String(error)}`;
    } finally {
      busy = false;
      renderStatus();
    }
  });

  appearanceButton.addEventListener("click", async () => {
    if (state !== "Opened" || busy) return;
    busy = true;
    lastError = "";
    sampleSelectionChecked = false;
    lastTarget = undefined;
    renderStatus();

    try {
      const nextIndex = (presetIndex + 1) % APPEARANCE_PRESETS.length;
      const nextPreset = APPEARANCE_PRESETS[nextIndex]!;
      const nextSnapshot = await adapter.applyAppearance(nextPreset.appearance);
      presetIndex = nextIndex;
      snapshot = nextSnapshot;
      capturedLocation = captureFreshLocation();
      transitionSeq++;
      lastTransition = `appearance:${nextPreset.label}`;
    } catch (error) {
      lastError = `appearance failed: ${error instanceof Error ? error.message : String(error)}`;
    } finally {
      busy = false;
      renderStatus();
    }
  });

  selectButton.addEventListener("click", () => {
    if (state !== "Opened" || busy) return;
    lastError = "";

    try {
      const hostRect = contentViewportRect(readerHost);
      const allFrames = Array.from(readerHost.querySelectorAll("iframe"));
      const visibleFrames = allFrames.filter((frame) => {
        const rect = frame.getBoundingClientRect();
        return (
          rect.right > hostRect.left + 1 &&
          rect.left < hostRect.right - 1 &&
          rect.bottom > hostRect.top + 1 &&
          rect.top < hostRect.bottom - 1
        );
      });
      const frames = visibleFrames.length > 0 ? [...visibleFrames, ...allFrames.filter((f) => !visibleFrames.includes(f))] : allFrames;
      const preferredIds = activeFixture?.preferredSelectionIds ?? ["inner"];
      const activeHref = capturedLocation?.href ?? snapshot?.location.href ?? "";
      const orderedIds = activeFixture?.id === "epub2" && activeHref.includes("chapter2")
        ? ["ch2-anchor", "ch1-marker"]
        : activeFixture?.id === "epub3" && activeHref.includes("two.xhtml")
          ? ["two-anchor", "inner"]
          : [...preferredIds];

      let targetFrame: HTMLIFrameElement | undefined;
      let targetElement: Element | null = null;

      for (const id of orderedIds) {
        for (const frame of frames) {
          const candidate = frame.contentDocument?.getElementById(id);
          if (candidate?.textContent?.trim()) {
            targetFrame = frame;
            targetElement = candidate;
            break;
          }
        }
        if (targetElement) break;
      }

      if (!targetElement) {
        for (const frame of frames) {
          const fallback = Array.from(frame.contentDocument?.querySelectorAll("p") ?? []).find(
            (p) => Boolean(p.textContent?.trim()),
          );
          if (fallback) {
            targetFrame = frame;
            targetElement = fallback;
            break;
          }
        }
      }

      if (!targetFrame || !targetElement || !targetFrame.contentDocument || !targetFrame.contentWindow) {
        lastError = "No selectable sample passage element was found in the rendered EPUB frame";
        return;
      }

      const doc = targetFrame.contentDocument;
      const win = targetFrame.contentWindow;
      const range = doc.createRange();
      range.selectNodeContents(targetElement);
      const frameSelection = win.getSelection();
      if (!frameSelection) {
        lastError = "Rendered EPUB frame selection API is unavailable";
        return;
      }
      frameSelection.removeAllRanges();
      frameSelection.addRange(range);
      // Trigger selectionchange synchronously if WebView coalesces programmatic range updates.
      doc.dispatchEvent(new Event("selectionchange"));
      const captured = adapter.getSelection();
      const expectedText = targetElement.textContent?.replace(/\s+/g, " ").trim();
      sampleSelectionChecked = Boolean(
        captured &&
        expectedText &&
        captured.text === expectedText &&
        captured.rects.length > 0 &&
        captured.cfi,
      );
    } catch (error) {
      lastError = `selection failed: ${error instanceof Error ? error.message : String(error)}`;
    } finally {
      renderStatus();
    }
  });

  closeButton.addEventListener("click", async () => {
    if (busy) return;
    busy = true;
    lastError = "";
    renderStatus();

    try {
      await adapter.close();
      state = "Closed";
      activeFixture = undefined;
      epubByteLength = 0;
      validationStatus = "not run";
      snapshot = undefined;
      capturedLocation = undefined;
      selection = undefined;
      sampleSelectionChecked = false;
      lastTarget = undefined;
      transitionSeq++;
      lastTransition = "close";
    } catch (error) {
      state = "Error";
      lastError = error instanceof Error ? error.message : String(error);
    } finally {
      busy = false;
      renderStatus();
    }
  });

  renderStatus();
}

initReaderCheckpoint();
