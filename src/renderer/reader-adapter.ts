import ePub from "epubjs";
import Book from "epubjs/types/book";
import Rendition from "epubjs/types/rendition";
import type { NavItem } from "epubjs/types/navigation";
import Section from "epubjs/types/section";
import type { Appearance, PageLayout, ReaderLocation, ReaderMode } from "../shared/contracts";
import { withTimeout } from "./operation-timeout";
import { appearanceColors } from "./appearance";
import { captureQuoteAtOffset, resolveReplacementLocation, type ReplacementBook } from "./reader-location";

export type TocItem = { id: string; label: string; href: string; children: TocItem[] };
export type ReaderSnapshot = { title: string; toc: TocItem[]; location: ReaderLocation; label: string; progress: number; overallProgress: number; hasNavigation: boolean };
export type ReaderRect = { x: number; y: number; width: number; height: number };
export type ReaderSelection = { text: string; context?: string; cfi?: string; rects: ReaderRect[] };
export type ReaderInteraction =
  | { kind: "reader-click"; zone: "left" | "center" | "right" }
  | { kind: "swipe"; direction: "previous" | "next" }
  | { kind: "key"; key: string; shiftKey: boolean }
  | { kind: "wheel"; deltaY: number };
export type ReflowPolicy = "section-start" | "preserve-passage";
export type ReaderFontProvider = { getFontData(family: string): Promise<{ family: string; mime: "font/ttf"; data: string } | undefined> };
export type ReaderAdapterOptions = { reflowPolicy?: ReflowPolicy; hideScrollbars?: boolean; paginatedPageMargins?: boolean; touchNavigation?: boolean; fontProvider?: ReaderFontProvider };
type Listener = (snapshot: ReaderSnapshot) => void;
type FrameContents = { document: Document; window?: Window; cfiFromRange?: (range: Range) => string };
type RenditionManager = {
  container?: HTMLElement;
  stage?: { orientationChangeFunc?: EventListener };
  settings?: { axis?: string; direction?: string; fullsize?: boolean };
  scrollTo?: (x: number, y: number, silent?: boolean) => void;
  scrollBy?: (x: number, y: number, silent?: boolean) => void;
};
type ViewportAxisBounds = { start: number; end: number; vertical: boolean };
type TextSlice = { node: Text; start: number; end: number };
type TextPosition = { node: Text; offset: number };

const MAX_SELECTION_LENGTH = 5000;
const MAX_SELECTION_RECTS = 40;
const MAX_SELECTION_CFI_LENGTH = 4000;
const VIEWPORT_CLAMP_EPSILON = 2;

const timeout = <T>(promise: Promise<T>, stage = "readiness"): Promise<T> => withTimeout(promise, `Reader ${stage} timed out`);
const withoutFragment = (href: string): string => href.split("#")[0] ?? href;
const bodyOf = (document: Document): Element | null => document.body ?? document.querySelector("body");
function isTextAtPoint(document: Document, x: number, y: number): boolean {
  const caret = document.caretRangeFromPoint?.(x, y);
  const node = caret?.startContainer;
  if (node?.nodeType !== 3 || !node.textContent?.trim()) return false;
  const range = document.createRange();
  range.selectNodeContents(node);
  // Caret hit testing snaps to nearby text even in a margin. Check the actual
  // text fragments so blank space still supports reader click navigation.
  return Array.from(range.getClientRects()).some(rect =>
    rect.width > 0 && rect.height > 0 &&
    x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom);
}
export function ensurePublicationHead(document: Document): void {
  if (document.getElementsByTagName("head").length) return;
  const root = document.documentElement;
  if (root?.localName !== "html") return;
  root.insertBefore(document.createElementNS(root.namespaceURI, "head"), root.firstChild);
}
function destroyPublication(book: { destroy(): void } | undefined): void {
  if (!book) return;
  // epub.js 0.3.93 revokes archive cache keys (entry paths) instead of their
  // blob URL values, and drops CSS replacement URLs without revoking them.
  const resources = book as { archive?: { urlCache?: Record<string, string> }; resources?: { replacementUrls?: string[] } };
  const urls = new Set([...Object.values(resources.archive?.urlCache ?? {}), ...(resources.resources?.replacementUrls ?? [])]);
  for (const url of urls) if (url.startsWith("blob:")) URL.revokeObjectURL(url);
  book.destroy();
}
const anchorOf = (document: Document, fragment: string): Element | null => {
  try {
    const id = decodeURIComponent(fragment);
    return document.getElementById(id) ?? Array.from(document.querySelectorAll("[id]")).find(element => element.getAttribute("id") === id) ?? null;
  } catch { return null; }
};

function getSystemTheme(): "light" | "dark" {
  try { return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light"; } catch { return "light"; }
}

const PAGINATED_CHAPTER_BREAK = `
  @media (prefers-reduced-motion: no-preference) {
    .epubjs-chapter { break-before: page; }
  }
  .epubjs-chapter { page-break-before: always; }
  html, body { overflow-anchor: none; }
`;

function nonEmptyRects(rects: ArrayLike<DOMRect>): DOMRect[] {
  const result: DOMRect[] = [];
  for (let i = 0; i < rects.length; i++) {
    const rect = rects[i];
    if (rect && Number.isFinite(rect.left) && Number.isFinite(rect.top) && rect.width > 0 && rect.height > 0) {
      result.push(rect);
    }
  }
  return result;
}

function rectInsideAxis(rect: DOMRect, bounds: ViewportAxisBounds): boolean {
  if (bounds.vertical) {
    return rect.bottom > bounds.start + VIEWPORT_CLAMP_EPSILON && rect.top < bounds.end - VIEWPORT_CLAMP_EPSILON;
  }
  return rect.right > bounds.start + VIEWPORT_CLAMP_EPSILON && rect.left < bounds.end - VIEWPORT_CLAMP_EPSILON;
}

function rectOutsideAxis(rect: DOMRect, bounds: ViewportAxisBounds): boolean {
  if (bounds.vertical) {
    return rect.bottom <= bounds.start + VIEWPORT_CLAMP_EPSILON || rect.top >= bounds.end - VIEWPORT_CLAMP_EPSILON;
  }
  return rect.right <= bounds.start + VIEWPORT_CLAMP_EPSILON || rect.left >= bounds.end - VIEWPORT_CLAMP_EPSILON;
}

function collectRangeTextSlices(document: Document, range: Range): TextSlice[] {
  if (range.startContainer.nodeType === 3 && range.startContainer === range.endContainer) {
    if (range.startOffset < range.endOffset) {
      return [{ node: range.startContainer as Text, start: range.startOffset, end: range.endOffset }];
    }
    return [];
  }
  const root = range.commonAncestorContainer;
  if (!root) return [];
  const walker = document.createTreeWalker(root, 4);
  const slices: TextSlice[] = [];
  let node: Node | null;
  while ((node = walker.nextNode())) {
    const text = node as Text;
    if (typeof range.intersectsNode === "function" && !range.intersectsNode(text)) continue;
    const start = text === range.startContainer ? range.startOffset : 0;
    const end = text === range.endContainer ? range.endOffset : text.length;
    if (start < end) slices.push({ node: text, start, end });
  }
  return slices;
}

function clampRangeToViewportAxis(
  document: Document,
  range: Range,
  bounds: ViewportAxisBounds,
): { status: "unchanged" } | { status: "none-visible" } | { status: "clamped"; start: TextPosition; end: TextPosition } {
  const initialRects = nonEmptyRects(range.getClientRects());
  if (!initialRects.length) return { status: "unchanged" };
  const hasOutside = initialRects.some(rect => rectOutsideAxis(rect, bounds));
  if (!hasOutside) return { status: "unchanged" };
  const hasInside = initialRects.some(rect => rectInsideAxis(rect, bounds));
  if (!hasInside) return { status: "none-visible" };

  const slices = collectRangeTextSlices(document, range);
  if (!slices.length) return { status: "unchanged" };

  const probe = document.createRange();
  const sliceRects = (node: Text, start: number, end: number): DOMRect[] => {
    if (start >= end) return [];
    probe.setStart(node, start);
    probe.setEnd(node, end);
    return nonEmptyRects(probe.getClientRects());
  };
  const hasVisibleRect = (node: Text, start: number, end: number): boolean =>
    sliceRects(node, start, end).some(rect => rectInsideAxis(rect, bounds));

  let startPos: TextPosition | undefined;
  let startSliceIndex = -1;
  for (let i = 0; i < slices.length; i++) {
    const slice = slices[i]!;
    const rects = sliceRects(slice.node, slice.start, slice.end);
    if (!rects.some(rect => rectInsideAxis(rect, bounds))) continue;
    startSliceIndex = i;
    if (!rects.some(rect => rectOutsideAxis(rect, bounds))) {
      startPos = { node: slice.node, offset: slice.start };
    } else {
      let lo = slice.start;
      let hi = slice.end;
      while (lo < hi) {
        const mid = Math.floor((lo + hi + 1) / 2);
        if (hasVisibleRect(slice.node, slice.start, mid)) hi = mid - 1;
        else lo = mid;
      }
      startPos = { node: slice.node, offset: lo };
    }
    break;
  }
  if (!startPos || startSliceIndex < 0) return { status: "none-visible" };

  let endPos: TextPosition | undefined;
  for (let i = slices.length - 1; i >= startSliceIndex; i--) {
    const slice = slices[i]!;
    const effectiveStart = i === startSliceIndex ? startPos.offset : slice.start;
    if (effectiveStart >= slice.end) continue;
    const rects = sliceRects(slice.node, effectiveStart, slice.end);
    if (!rects.some(rect => rectInsideAxis(rect, bounds))) continue;
    if (!rects.some(rect => rectOutsideAxis(rect, bounds))) {
      endPos = { node: slice.node, offset: slice.end };
    } else {
      let lo = effectiveStart;
      let hi = slice.end - 1;
      while (lo < hi) {
        const mid = Math.floor((lo + hi + 1) / 2);
        if (hasVisibleRect(slice.node, mid, slice.end)) lo = mid;
        else hi = mid - 1;
      }
      endPos = { node: slice.node, offset: lo + 1 };
    }
    break;
  }
  if (!endPos) return { status: "none-visible" };
  if (startPos.node === endPos.node && startPos.offset >= endPos.offset) return { status: "none-visible" };
  if (
    startPos.node === range.startContainer &&
    startPos.offset === range.startOffset &&
    endPos.node === range.endContainer &&
    endPos.offset === range.endOffset
  ) {
    return { status: "unchanged" };
  }
  return { status: "clamped", start: startPos, end: endPos };
}

function replacementBook(book: Book): ReplacementBook {
  return {
    getRange: cfi => book.getRange(cfi),
    load: async href => {
      const section = book.spine.get(withoutFragment(href));
      if (!section) return undefined;
      await section.load(book.load.bind(book));
      const document = section.document;
      const body = document && bodyOf(document);
      if (!body) return undefined;
      return {
        body,
        textOffsetForFragment: (fragment: string): number | undefined => {
          const element = anchorOf(document, fragment);
          if (!element) return undefined;
          const before = document.createRange();
          before.setStart(body, 0);
          before.setEndBefore(element);
          return before.toString().length;
        },
        cfiAtTextOffset: (offset: number, length: number): string | undefined => {
          const walker = document.createTreeWalker(body, 4);
          let node: Node | null;
          let passed = 0;
          while ((node = walker.nextNode())) {
            const size = node.textContent?.length ?? 0;
            if (passed + size > offset) {
              const range = document.createRange();
              range.setStart(node, offset - passed);
              range.setEnd(node, Math.min(size, offset - passed + length));
              try { return section.cfiFromRange(range); } catch { return undefined; }
            }
            passed += size;
          }
          return undefined;
        }
      };
    },
    navigation: { toc: book.navigation?.toc },
    spine: { get: href => book.spine.get(withoutFragment(href)) }
  };
}

/** The only epub.js boundary. Engine objects and frame details do not leave this module. */
export class ReaderAdapter {
  private static fontCss = new Map<string, string>();
  private book: Book | undefined;
  private rendition: Rendition | undefined;
  private renditionSpineHooks: Function[] = [];
  private archiveBytes: ArrayBuffer | undefined;
  private operation = 0;
  private listeners = new Set<Listener>();
  private snapshot: ReaderSnapshot | undefined;
  private mode: ReaderMode = "continuous";
  private pageLayout: PageLayout = "single";
  private currentAppearance: Appearance | undefined;
  private currentStylesheet = "";
  private layoutQueue: Promise<unknown> = Promise.resolve();
  private requestedLayout = 0;
  private selection: ReaderSelection | undefined;
  private selectionDocument: Document | undefined;
  private selectionListeners = new Set<(selection: ReaderSelection | undefined) => void>();
  private selectionIssueListeners = new Set<() => void>();
  private interactionListeners = new Set<(interaction: ReaderInteraction) => void>();
  private externalLinkListeners = new Set<(url: string) => void>();
  private frameCleanups = new Map<Document, () => void>();
  private readonly reflowPolicy: ReflowPolicy;
  private readonly hideScrollbars: boolean;
  private readonly paginatedPageMargins: boolean;
  private readonly touchNavigation: boolean;
  private readonly fontProvider?: ReaderFontProvider;
  private recentSwipeUntil = 0;
  private selectionAtPressUntil = 0;
  private lastBrowserSelectionClearAt = 0;
  private clearingSelectionProgrammatically = false;
  private clampingSelection = false;
  private viewportGuardCleanup: (() => void) | undefined;
  private restorePaginatedScroll: (() => void) | undefined;
  private hostTouchStart: { x: number; y: number; time: number } | undefined;
  private hostSelectionAtPress = false;
  private readonly onHostMouseDown = (event: MouseEvent): void => {
    if (!this.book || event.button !== 0) return;
    if (!this.touchNavigation) {
      this.hostSelectionAtPress = this.hasActiveSelection();
    } else if (this.hasActiveSelection()) {
      this.selectionAtPressUntil = Date.now() + 750;
    }
  };
  private readonly onHostClick = (event: MouseEvent): void => {
    if (!this.book || event.button !== 0 || Date.now() < this.recentSwipeUntil) return;
    const hadSelection = this.hostSelectionAtPress;
    this.hostSelectionAtPress = false;
    if (this.consumeSelectionDismissClick(hadSelection)) return;
    this.clearSelection();
    this.emitReaderClick(event.clientX);
  };
  private readonly onHostTouchStart = (event: TouchEvent): void => {
    if (!this.touchNavigation) {
      this.hostTouchStart = undefined;
      return;
    }
    const activeSelection = this.hasActiveSelection();
    this.selectionAtPressUntil = activeSelection ? Date.now() + 750 : 0;
    if (activeSelection || this.mode !== "paginated" || event.touches.length !== 1) {
      this.hostTouchStart = undefined;
      return;
    }
    const touch = event.touches[0]!;
    this.hostTouchStart = { x: touch.clientX, y: touch.clientY, time: Date.now() };
  };
  private readonly onHostTouchEnd = (event: TouchEvent): void => {
    const start = this.hostTouchStart;
    this.hostTouchStart = undefined;
    if (!start || !this.touchNavigation || this.mode !== "paginated" || event.changedTouches.length !== 1) return;
    if (this.hasActiveSelection() || Date.now() < this.selectionAtPressUntil) return;
    const touch = event.changedTouches[0]!;
    const dx = touch.clientX - start.x;
    const dy = touch.clientY - start.y;
    const dt = Date.now() - start.time;
    if (dt <= 800 && Math.abs(dx) >= 40 && Math.abs(dx) > Math.abs(dy) * 1.4) {
      this.recentSwipeUntil = Date.now() + 350;
      this.emitInteraction({ kind: "swipe", direction: dx < 0 ? "next" : "previous" });
    }
  };
  private readonly onHostTouchCancel = (): void => {
    this.hostTouchStart = undefined;
  };

  constructor(private readonly host: HTMLElement, options?: ReaderAdapterOptions) {
    this.reflowPolicy = options?.reflowPolicy ?? "section-start";
    this.hideScrollbars = options?.hideScrollbars ?? false;
    this.paginatedPageMargins = options?.paginatedPageMargins ?? false;
    this.touchNavigation = options?.touchNavigation ?? false;
    this.fontProvider = options?.fontProvider;
  }

  static async inspect(archiveBytes: ArrayBuffer): Promise<{ title: string; author: string; packageId?: string }> {
    const book = ePub(archiveBytes, { encoding: "binary", replacements: "blobUrl" });
    try {
      await timeout(book.opened ?? book.ready);
      await timeout(book.ready);
      const metadata = book.packaging?.metadata ?? {};
      return { title: typeof metadata.title === "string" && metadata.title ? metadata.title : "Untitled book", author: typeof metadata.creator === "string" && metadata.creator ? metadata.creator : "Unknown author", ...(typeof metadata.identifier === "string" && metadata.identifier ? { packageId: metadata.identifier } : {}) };
    } finally { destroyPublication(book); }
  }

  static async resolveReplacement(archiveBytes: ArrayBuffer, location: ReaderLocation): Promise<ReaderLocation | undefined> {
    const book = ePub(archiveBytes, { encoding: "binary", replacements: "blobUrl" }) as unknown as Book;
    try {
      await timeout(book.opened ?? book.ready);
      await timeout(book.ready);
      return await resolveReplacementLocation(replacementBook(book), location);
    } finally { destroyPublication(book); }
  }

  subscribe(listener: Listener): () => void { this.listeners.add(listener); return () => this.listeners.delete(listener); }
  subscribeSelection(listener: (selection: ReaderSelection | undefined) => void): () => void { this.selectionListeners.add(listener); return () => this.selectionListeners.delete(listener); }
  subscribeSelectionTooLong(listener: () => void): () => void { this.selectionIssueListeners.add(listener); return () => this.selectionIssueListeners.delete(listener); }
  subscribeInteraction(listener: (interaction: ReaderInteraction) => void): () => void { this.interactionListeners.add(listener); return () => this.interactionListeners.delete(listener); }
  subscribeExternalLink(listener: (url: string) => void): () => void { this.externalLinkListeners.add(listener); return () => this.externalLinkListeners.delete(listener); }
  getSelection(): ReaderSelection | undefined { return this.selection; }
  clearSelection(): void {
    this.clearSelectionState(true, true);
  }

  private clearSelectionState(removeDomRanges: boolean, resetPressGuard: boolean, allFrames = this.touchNavigation): void {
    const hadSelection = Boolean(this.selection);
    const doc = this.selectionDocument;
    this.selection = undefined;
    this.selectionDocument = undefined;
    if (resetPressGuard) {
      this.selectionAtPressUntil = 0;
      this.lastBrowserSelectionClearAt = 0;
    }
    if (removeDomRanges) {
      const prevClearing = this.clearingSelectionProgrammatically;
      this.clearingSelectionProgrammatically = true;
      try {
        const docs = new Set<Document>();
        if (doc) docs.add(doc);
        // A live DOM range can precede the selectionchange notification.
        if (allFrames) {
          for (const frameDoc of this.frameCleanups.keys()) docs.add(frameDoc);
        }
        for (const targetDoc of docs) {
          try {
            const sel = targetDoc.defaultView?.getSelection?.() ?? targetDoc.getSelection?.();
            if (sel && !sel.isCollapsed) sel.removeAllRanges();
          } catch {
            // Detached frame; ignore.
          }
        }
      } finally {
        this.clearingSelectionProgrammatically = prevClearing;
      }
    }
    if (hadSelection) {
      for (const listener of this.selectionListeners) listener(undefined);
    }
  }

  private hasActiveSelection(document?: Document): boolean {
    if (this.selection) return true;
    const hasLive = (targetDoc: Document | undefined): boolean => {
      if (!targetDoc) return false;
      try {
        const sel = targetDoc.defaultView?.getSelection?.() ?? targetDoc.getSelection?.();
        return Boolean(sel && !sel.isCollapsed);
      } catch {
        return false;
      }
    };
    if (hasLive(document) || hasLive(this.selectionDocument)) return true;
    for (const frameDoc of this.frameCleanups.keys()) {
      if (hasLive(frameDoc)) return true;
    }
    return false;
  }

  private consumeSelectionDismissClick(hadSelection: boolean, document?: Document): boolean {
    const now = Date.now();
    const recentTouchSelection = this.touchNavigation && (
      now < this.selectionAtPressUntil ||
      (this.lastBrowserSelectionClearAt > 0 && now - this.lastBrowserSelectionClearAt < 450)
    );
    if (!hadSelection && !recentTouchSelection && !this.hasActiveSelection(document)) return false;
    this.clearSelectionState(true, true, true);
    return true;
  }

  async open(input: { archiveBytes: ArrayBuffer; mode: ReaderMode; pageLayout?: PageLayout; appearance: Appearance; initialLocation?: ReaderLocation }): Promise<ReaderSnapshot> {
    await this.close();
    this.host.addEventListener("click", this.onHostClick);
    this.host.addEventListener("mousedown", this.onHostMouseDown, true);
    if (this.touchNavigation) {
      this.host.addEventListener("touchstart", this.onHostTouchStart, { passive: true });
      this.host.addEventListener("touchend", this.onHostTouchEnd, { passive: true });
      this.host.addEventListener("touchcancel", this.onHostTouchCancel, { passive: true });
    }
    const operation = ++this.operation;
    this.archiveBytes = input.archiveBytes;
    let openedBook: Book | undefined;
    try {
      openedBook = ePub(input.archiveBytes, { encoding: "binary", replacements: "blobUrl" }) as unknown as Book;
      this.book = openedBook;
      await timeout(openedBook.opened ?? openedBook.ready, "archive open");
      await timeout(openedBook.ready, "metadata load");
      if (operation !== this.operation) throw new Error("Reader operation superseded");
      // Some tolerated publications omit head. Vendor metadata hooks otherwise
      // throw errors whose console stack retains the entire chapter document.
      openedBook.spine.hooks?.content.list().unshift(ensurePublicationHead);
      const renderOperation = await this.createRendition(input.mode, input.appearance, input.pageLayout ?? "single");
      if (renderOperation !== this.operation) throw new Error("Reader operation superseded");
      await this.restore(input.initialLocation);
      return this.updateSnapshot();
    } catch (error) {
      if (operation === this.operation) await this.close();
      else destroyPublication(openedBook);
      throw error;
    }
  }

  async goTo(location: ReaderLocation): Promise<ReaderSnapshot> {
    this.clearSelection();
    return this.queueLayout(async () => { await this.display(location.cfi ?? location.href); return this.updateSnapshot(); });
  }

  async goToProgress(fraction: number): Promise<ReaderSnapshot> {
    this.clearSelection();
    const clamped = Math.max(0, Math.min(1, Number.isFinite(fraction) ? fraction : 0));
    return this.queueLayout(async () => {
      const spineCount = this.book?.packaging?.spine?.length ?? 0;
      if (spineCount <= 0) return this.updateSnapshot();
      const targetIndex = clamped >= 0.995
        ? spineCount - 1
        : Math.min(spineCount - 1, Math.max(0, Math.floor(clamped * spineCount)));
      const section = this.book?.spine.get(targetIndex);
      if (section?.href) {
        await this.display(section.href);
      }
      return this.updateSnapshot();
    });
  }

  async setMode(mode: ReaderMode, appearance: Appearance, pageLayout: PageLayout = this.pageLayout): Promise<ReaderSnapshot> {
    this.clearSelection();
    return this.queueLayout(() => this.rerenderAtReadingPosition(mode, appearance, pageLayout));
  }

  private async rerenderAtReadingPosition(mode: ReaderMode, appearance: Appearance, pageLayout: PageLayout): Promise<ReaderSnapshot> {
    const marker = this.reflowPolicy === "preserve-passage" ? this.captureLocationWithQuote() : this.captureLocation();
    await this.createRendition(mode, appearance, pageLayout);
    await this.restore(await this.resolveLocation(marker));
    return this.updateSnapshot();
  }

  async setPageLayout(pageLayout: PageLayout, appearance: Appearance): Promise<ReaderSnapshot> {
    return this.setMode(this.mode, appearance, pageLayout);
  }

  async applyAppearance(appearance: Appearance): Promise<ReaderSnapshot> {
    this.clearSelection();
    return this.queueLayout(async () => {
      if (this.paginatedPageMargins && this.mode === "paginated" && appearance.margin !== this.currentAppearance?.margin) {
        return this.rerenderAtReadingPosition(this.mode, appearance, this.pageLayout);
      }
      if (this.reflowPolicy === "preserve-passage") {
        const marker = this.captureLocationWithQuote();
        this.currentAppearance = appearance;
        this.currentStylesheet = await this.style(appearance);
        for (const frame of this.host.querySelectorAll("iframe")) {
          if (frame.contentDocument) this.styleFrame(frame.contentDocument);
        }
        if (this.host.clientWidth > 0 && this.host.clientHeight > 0) {
          this.rendition?.resize?.(this.host.clientWidth, this.host.clientHeight);
        }
        await this.restore(marker);
        return this.updateSnapshot();
      }

      const fallback = this.reflowFallback();
      this.currentAppearance = appearance;
      this.currentStylesheet = await this.style(appearance);
      for (const frame of this.host.querySelectorAll("iframe")) {
        if (frame.contentDocument) this.styleFrame(frame.contentDocument);
      }
      this.rendition?.resize?.(this.host.clientWidth, this.host.clientHeight);
      await this.display(fallback.href);
      return this.updateSnapshot();
    });
  }

  async reflow(appearance: Appearance): Promise<ReaderSnapshot> { return this.applyAppearance(appearance); }
  // epub.js reports the new location through relocated after navigation. Reading
  // currentLocation here would duplicate its DOM mapping before that event.
  async next(): Promise<void> { this.clearSelection(); await this.queueLayout(async () => { this.restorePaginatedScroll?.(); await this.rendition?.next(); return this.snapshot!; }); }
  async previous(): Promise<void> { this.clearSelection(); await this.queueLayout(async () => { this.restorePaginatedScroll?.(); await this.rendition?.prev(); return this.snapshot!; }); }

  private queueLayout(task: () => Promise<ReaderSnapshot>): Promise<ReaderSnapshot> {
    const requested = ++this.requestedLayout;
    const operation = this.operation;
    const scheduled = this.layoutQueue.catch(() => undefined).then(async () => {
      if (operation !== this.operation) throw new Error("Reader operation superseded");
      if (!this.book) throw new Error("Reader is closed");
      if (requested !== this.requestedLayout && this.snapshot) return this.snapshot;
      return task();
    });
    this.layoutQueue = scheduled;
    return scheduled;
  }

  captureLocation(): ReaderLocation {
    const rendition = this.rendition;
    let current: any;
    try { current = rendition && typeof rendition.currentLocation === "function" ? rendition.currentLocation() : undefined; } catch { current = undefined; }
    return this.locationFromRendition(current);
  }

  private locationFromRendition(current: any): ReaderLocation {
    const start = Array.isArray(current) ? current[0]?.start : current?.start ?? current;
    const href = typeof start?.href === "string" ? start.href : this.hrefFor(start?.cfi) ?? this.snapshot?.location.href ?? this.book?.spine?.first()?.href ?? "";
    const resourceProgress = typeof start?.percentage === "number" ? start.percentage : this.snapshot?.location.resourceProgress ?? 0;
    const active = this.activeToc(href, typeof start?.cfi === "string" ? start.cfi : undefined, resourceProgress);
    const previous = this.snapshot?.location;
    const samePassage = previous?.href === withoutFragment(href) && previous.cfi && previous.cfi === start?.cfi;
    return { href: withoutFragment(href), ...(typeof start?.cfi === "string" ? { cfi: start.cfi } : {}), ...(samePassage && previous.quote ? { quote: previous.quote, quotePrefix: previous.quotePrefix, quoteSuffix: previous.quoteSuffix } : {}), ...(active ? { navId: active.item.id, navProgress: active.progress } : {}), resourceProgress };
  }

  async close(): Promise<void> {
    this.host.removeEventListener("click", this.onHostClick);
    this.hostSelectionAtPress = false;
    this.host.removeEventListener("mousedown", this.onHostMouseDown, true);
    this.host.removeEventListener("touchstart", this.onHostTouchStart);
    this.host.removeEventListener("touchend", this.onHostTouchEnd);
    this.host.removeEventListener("touchcancel", this.onHostTouchCancel);
    this.hostTouchStart = undefined;
    this.recentSwipeUntil = 0;
    this.selectionAtPressUntil = 0;
    this.lastBrowserSelectionClearAt = 0;
    this.clearingSelectionProgrammatically = false;
    this.clampingSelection = false;
    ++this.operation;
    ++this.requestedLayout;
    this.clearSelection();
    this.cleanupFrames();
    this.destroyRendition();
    destroyPublication(this.book);
    this.rendition = undefined;
    this.book = undefined;
    this.archiveBytes = undefined;
    this.currentAppearance = undefined;
    this.currentStylesheet = "";
    this.snapshot = undefined;
    this.layoutQueue = Promise.resolve();
    this.host.replaceChildren();
    this.host.style.removeProperty("background-color");
  }

  private cleanupFrames(): void {
    for (const cleanup of this.frameCleanups.values()) cleanup();
    this.frameCleanups.clear();
  }

  private emitInteraction(interaction: ReaderInteraction): void {
    for (const listener of this.interactionListeners) listener(interaction);
  }

  private setSelection(selection: ReaderSelection, document: Document): void {
    this.selection = selection;
    this.selectionDocument = document;
    for (const listener of this.selectionListeners) listener(selection);
  }

  private renditionManager(): RenditionManager | undefined {
    return (this.rendition as unknown as { manager?: RenditionManager } | undefined)?.manager;
  }

  private cleanupViewportScrollGuard(): void {
    this.viewportGuardCleanup?.();
    this.viewportGuardCleanup = undefined;
    this.restorePaginatedScroll = undefined;
  }

  private installViewportScrollGuard(operation: number): void {
    if (operation !== this.operation || this.viewportGuardCleanup) return;
    const manager = this.renditionManager();
    const container = manager?.container;
    if (!container) return;

    if (this.mode === "paginated") {
      container.style.overflowAnchor = "none";
      let expectedLeft = container.scrollLeft;
      let expectedTop = container.scrollTop;
      let snapPending = false;
      const origScrollTo = typeof manager.scrollTo === "function" ? manager.scrollTo : undefined;
      const origScrollBy = typeof manager.scrollBy === "function" ? manager.scrollBy : undefined;

      const syncExpected = (): void => {
        expectedLeft = container.scrollLeft;
        expectedTop = container.scrollTop;
        snapPending = false;
      };

      const restoreFramesScroll = (): void => {
        for (const frameDoc of this.frameCleanups.keys()) {
          const win = frameDoc.defaultView;
          if (win && (win.scrollX !== 0 || win.scrollY !== 0)) {
            try { win.scrollTo(0, 0); } catch { /* Detached frame; ignore. */ }
          }
        }
      };

      const restoreIfDrifted = (): void => {
        if (operation !== this.operation) return;
        restoreFramesScroll();
        if (Math.abs(container.scrollLeft - expectedLeft) <= 0.5 && Math.abs(container.scrollTop - expectedTop) <= 0.5) {
          return;
        }
        const beforeLeft = container.scrollLeft;
        const beforeTop = container.scrollTop;
        container.scrollLeft = expectedLeft;
        container.scrollTop = expectedTop;
        if (container.scrollLeft !== beforeLeft || container.scrollTop !== beforeTop) {
          snapPending = true;
        }
        // If layout shrunk and the browser clamped the target, adopt the clamped bound.
        if (Math.abs(container.scrollLeft - expectedLeft) > 0.5) expectedLeft = container.scrollLeft;
        if (Math.abs(container.scrollTop - expectedTop) > 0.5) expectedTop = container.scrollTop;
      };

      if (origScrollTo) {
        manager.scrollTo = (x: number, y: number, silent?: boolean) => {
          origScrollTo.call(manager, x, y, silent);
          syncExpected();
        };
      }
      if (origScrollBy) {
        manager.scrollBy = (x: number, y: number, silent?: boolean) => {
          restoreIfDrifted();
          origScrollBy.call(manager, x, y, silent);
          syncExpected();
        };
      }

      const onGuardScroll = (event: Event): void => {
        if (operation !== this.operation || event.target !== container) return;
        const drifted = Math.abs(container.scrollLeft - expectedLeft) > 0.5 || Math.abs(container.scrollTop - expectedTop) > 0.5;
        if (drifted) {
          event.stopImmediatePropagation();
          restoreIfDrifted();
          return;
        }
        if (snapPending) {
          snapPending = false;
          event.stopImmediatePropagation();
        }
      };

      this.host.addEventListener("scroll", onGuardScroll, true);
      this.restorePaginatedScroll = restoreIfDrifted;
      this.viewportGuardCleanup = () => {
        this.host.removeEventListener("scroll", onGuardScroll, true);
        if (origScrollTo) manager.scrollTo = origScrollTo;
        if (origScrollBy) manager.scrollBy = origScrollBy;
      };
      return;
    }

    const onContinuousGuardScroll = (event: Event): void => {
      if (operation !== this.operation || event.target !== container) return;
      if (manager?.settings?.axis === "vertical" && Math.abs(container.scrollLeft) > 0.5) {
        container.scrollLeft = 0;
      }
    };
    this.host.addEventListener("scroll", onContinuousGuardScroll, true);
    this.viewportGuardCleanup = () => {
      this.host.removeEventListener("scroll", onContinuousGuardScroll, true);
    };
  }

  private paginatedViewportAxisBounds(frame: HTMLElement): ViewportAxisBounds | undefined {
    const manager = this.renditionManager();
    const viewportEl = manager?.container ?? this.host;
    const viewportRect = viewportEl.getBoundingClientRect();
    if (!Number.isFinite(viewportRect.width) || viewportRect.width <= 0 || !Number.isFinite(viewportRect.height) || viewportRect.height <= 0) {
      return undefined;
    }
    const frameRect = frame.getBoundingClientRect();
    const vertical = manager?.settings?.axis === "vertical";
    if (vertical) {
      const scaleY = frame.clientHeight ? frameRect.height / frame.clientHeight : 1;
      if (!Number.isFinite(scaleY) || scaleY <= 0) return undefined;
      const top = Number.isFinite(viewportRect.top) ? viewportRect.top : 0;
      const bottom = Number.isFinite(viewportRect.bottom) ? viewportRect.bottom : top + viewportRect.height;
      return { start: (top - frameRect.top) / scaleY, end: (bottom - frameRect.top) / scaleY, vertical: true };
    }
    const scaleX = frame.clientWidth ? frameRect.width / frame.clientWidth : 1;
    if (!Number.isFinite(scaleX) || scaleX <= 0) return undefined;
    const left = Number.isFinite(viewportRect.left) ? viewportRect.left : 0;
    const right = Number.isFinite(viewportRect.right) ? viewportRect.right : left + viewportRect.width;
    return { start: (left - frameRect.left) / scaleX, end: (right - frameRect.left) / scaleX, vertical: false };
  }

  private clampPaginatedSelection(document: Document, frame: HTMLElement, selection: Selection): boolean {
    if (this.mode !== "paginated" || this.clampingSelection || selection.isCollapsed || selection.rangeCount === 0) {
      return true;
    }
    const bounds = this.paginatedViewportAxisBounds(frame);
    if (!bounds) return true;
    const range = selection.getRangeAt(0);
    const result = clampRangeToViewportAxis(document, range, bounds);
    if (result.status === "unchanged") return true;
    if (result.status === "none-visible") {
      this.clearSelectionState(true, false);
      return false;
    }

    let isBackward = false;
    if (selection.anchorNode && selection.focusNode) {
      if (selection.anchorNode === selection.focusNode) {
        isBackward = selection.anchorOffset > selection.focusOffset;
      } else {
        try {
          isBackward = Boolean(selection.anchorNode.compareDocumentPosition(selection.focusNode) & 2);
        } catch {
          isBackward = false;
        }
      }
    }

    this.clampingSelection = true;
    try {
      if (typeof selection.setBaseAndExtent === "function") {
        if (isBackward) {
          selection.setBaseAndExtent(result.end.node, result.end.offset, result.start.node, result.start.offset);
        } else {
          selection.setBaseAndExtent(result.start.node, result.start.offset, result.end.node, result.end.offset);
        }
      } else {
        const clamped = document.createRange();
        clamped.setStart(result.start.node, result.start.offset);
        clamped.setEnd(result.end.node, result.end.offset);
        selection.removeAllRanges();
        selection.addRange(clamped);
      }
    } finally {
      this.clampingSelection = false;
      this.restorePaginatedScroll?.();
    }
    return true;
  }

  private captureSelection(contents: FrameContents): void {
    if (this.clampingSelection) return;
    if (this.mode === "paginated") this.restorePaginatedScroll?.();
    const document = contents.document;
    const selection = contents.window?.getSelection() ?? document.getSelection();
    if (!selection || selection.isCollapsed || selection.rangeCount === 0) {
      if (this.selectionDocument === document) {
        if (this.touchNavigation && !this.clearingSelectionProgrammatically) {
          this.lastBrowserSelectionClearAt = Date.now();
        }
        this.clearSelectionState(false, false);
      }
      return;
    }
    const frame = document.defaultView?.frameElement as HTMLElement | null;
    if (!frame || !this.host.contains(frame)) { this.clearSelection(); return; }
    if (this.mode === "paginated") {
      if (!this.clampPaginatedSelection(document, frame, selection)) return;
      if (selection.isCollapsed || selection.rangeCount === 0) {
        if (this.selectionDocument === document) this.clearSelectionState(false, false);
        return;
      }
    }
    const text = selection.toString().replace(/\r\n?/g, "\n").split("\n").map(line => line.replace(/[\t\f\v ]+/g, " ").trim()).join("\n").replace(/\n{3,}/g, "\n\n").trim();
    if (!text || text.length > MAX_SELECTION_LENGTH) {
      this.clearSelection();
      if (text.length > MAX_SELECTION_LENGTH) for (const listener of this.selectionIssueListeners) listener();
      return;
    }
    const hostRect = this.host.getBoundingClientRect();
    const frameRect = frame.getBoundingClientRect();
    const scaleX = frame.clientWidth ? frameRect.width / frame.clientWidth : 1;
    const scaleY = frame.clientHeight ? frameRect.height / frame.clientHeight : 1;
    const range = selection.getRangeAt(0);
    const fragments = range.getClientRects();
    // Keep the entire desktop highlight in bounds even when inline markup exceeds the IPC limit.
    const sourceRects = !fragments.length || (!this.touchNavigation && fragments.length > MAX_SELECTION_RECTS)
      ? [range.getBoundingClientRect()]
      : Array.from(fragments).slice(0, MAX_SELECTION_RECTS);
    const rects = sourceRects.map(rect => ({
      x: frameRect.left - hostRect.left + rect.left * scaleX,
      y: frameRect.top - hostRect.top + rect.top * scaleY,
      width: rect.width * scaleX,
      height: rect.height * scaleY
    })).filter(rect => Object.values(rect).every(Number.isFinite) && rect.width > 0 && rect.height > 0);
    if (!rects.length) { this.clearSelection(); return; }
    let cfi: string | undefined;
    try { cfi = contents.cfiFromRange?.(range); } catch { /* Text and geometry remain usable. */ }
    const context = extractSelectionSentence(range, text);
    this.setSelection({ text, ...(context ? { context } : {}), ...(cfi && cfi.length <= MAX_SELECTION_CFI_LENGTH ? { cfi } : {}), rects }, document);
  }

  private emitReaderClick(clientX: number): void {
    const rect = this.host.getBoundingClientRect();
    const ratio = (clientX - rect.left) / (rect.width || 1);
    const edge = this.touchNavigation ? 0.25 : 0.2;
    this.emitInteraction({ kind: "reader-click", zone: ratio < edge ? "left" : ratio > 1 - edge ? "right" : "center" });
  }

  private attachFrame(contents: FrameContents, operation: number): void {
    const document = contents.document;
    if (!document || operation !== this.operation) return;
    this.frameCleanups.get(document)?.();
    let press: { x: number; y: number; hadSelection: boolean } | undefined;
    let touchStart: { x: number; y: number; time: number } | undefined;
    const onMouseDown = (event: MouseEvent): void => {
      if (operation !== this.operation) return;
      press = event.button === 0
        ? { x: event.clientX, y: event.clientY, hadSelection: this.hasActiveSelection(document) }
        : undefined;
      if (this.touchNavigation && press?.hadSelection) {
        this.selectionAtPressUntil = Date.now() + 750;
      }
      const target = event.target as Element | null;
      if (!this.touchNavigation && event.button === 0 && !target?.closest?.("a[href]") &&
          !isTextAtPoint(document, event.clientX, event.clientY)) {
        // Chromium can select nearby words/paragraphs on repeated margin presses.
        // Cancel selection at its start and handle the click separately.
        event.preventDefault();
      }
    };
    const onTouchStart = (event: TouchEvent): void => {
      if (operation !== this.operation || !this.touchNavigation) {
        touchStart = undefined;
        return;
      }
      const activeSelection = this.hasActiveSelection(document);
      this.selectionAtPressUntil = activeSelection ? Date.now() + 750 : 0;
      if (activeSelection || this.mode !== "paginated" || event.touches.length !== 1) {
        touchStart = undefined;
        return;
      }
      const target = event.target as Element | null;
      if (target?.closest?.("a[href]")) {
        touchStart = undefined;
        return;
      }
      const touch = event.touches[0]!;
      touchStart = { x: touch.clientX, y: touch.clientY, time: Date.now() };
    };
    const onTouchEnd = (event: TouchEvent): void => {
      const start = touchStart;
      touchStart = undefined;
      if (operation !== this.operation || !start || !this.touchNavigation || this.mode !== "paginated" || event.changedTouches.length !== 1) return;
      if (this.hasActiveSelection(document) || Date.now() < this.selectionAtPressUntil) return;
      const touch = event.changedTouches[0]!;
      const dx = touch.clientX - start.x;
      const dy = touch.clientY - start.y;
      const dt = Date.now() - start.time;
      if (dt <= 800 && Math.abs(dx) >= 40 && Math.abs(dx) > Math.abs(dy) * 1.4) {
        this.recentSwipeUntil = Date.now() + 350;
        this.emitInteraction({ kind: "swipe", direction: dx < 0 ? "next" : "previous" });
      }
    };
    const onTouchCancel = (): void => {
      touchStart = undefined;
    };
    const onSelectionChange = (): void => {
      if (operation === this.operation) this.captureSelection(contents);
    };
    const onClick = (event: MouseEvent): void => {
      if (operation !== this.operation) return;
      if (Date.now() < this.recentSwipeUntil) return;
      const target = event.target as Element | null;
      const anchor = target?.closest?.("a[href]");
      if (anchor) {
        const href = anchor.getAttribute("href")?.trim() ?? "";
        if (/^(?:[a-z][a-z\d+.-]*:|\/\/)/i.test(href)) {
          event.preventDefault();
          event.stopImmediatePropagation();
          if (event.button === 0 && /^https:\/\//i.test(href)) {
            try {
              const url = new URL(href);
              if (url.protocol === "https:") for (const listener of this.externalLinkListeners) listener(url.href);
            } catch { /* Malformed external destinations stay blocked. */ }
          }
          return;
        }
        if (event.button === 0) this.clearSelection();
        return;
      }
      const frame = document.defaultView?.frameElement as HTMLElement | null;
      if (event.button !== 0 || !frame || !this.host.contains(frame)) return;
      const selection = contents.window?.getSelection() ?? document.getSelection();
      const dragThreshold = this.touchNavigation ? 10 : 4;
      const dragged = press && Math.hypot(event.clientX - press.x, event.clientY - press.y) > dragThreshold;
      const hadSelection = !this.touchNavigation && !!press?.hadSelection;
      press = undefined;
      if (selection && !selection.isCollapsed && dragged) return;
      if (!this.touchNavigation && isTextAtPoint(document, event.clientX, event.clientY)) return;
      if (this.consumeSelectionDismissClick(hadSelection, document)) return;
      selection?.removeAllRanges();
      this.clearSelection();
      const frameRect = frame.getBoundingClientRect();
      const scaleX = frame.clientWidth ? frameRect.width / frame.clientWidth : 1;
      this.emitReaderClick(frameRect.left + event.clientX * scaleX);
    };
    const onKeyDown = (event: KeyboardEvent): void => {
      if (operation !== this.operation || event.altKey || event.ctrlKey || event.metaKey) return;
      if (event.key === "Escape") {
        event.preventDefault();
        this.emitInteraction({ kind: "key", key: event.key, shiftKey: event.shiftKey });
        return;
      }
      const target = event.target as HTMLElement | null;
      if (target?.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(target?.tagName ?? "")) return;
      if (!["ArrowLeft", "ArrowRight", "PageUp", "PageDown", " ", "Spacebar"].includes(event.key)) return;
      if (this.mode === "paginated") event.preventDefault();
      this.emitInteraction({ kind: "key", key: event.key, shiftKey: event.shiftKey });
    };
    const onWheel = (event: WheelEvent): void => {
      if (operation !== this.operation || this.mode !== "paginated" || event.ctrlKey) return;
      event.preventDefault();
      this.emitInteraction({ kind: "wheel", deltaY: event.deltaY });
    };
    document.addEventListener("selectionchange", onSelectionChange);
    document.addEventListener("mousedown", onMouseDown, true);
    document.addEventListener("click", onClick, true);
    document.addEventListener("auxclick", onClick, true);
    document.addEventListener("keydown", onKeyDown);
    document.addEventListener("wheel", onWheel, { passive: false });
    if (this.touchNavigation) {
      document.addEventListener("touchstart", onTouchStart, { passive: true });
      document.addEventListener("touchend", onTouchEnd, { passive: true });
      document.addEventListener("touchcancel", onTouchCancel, { passive: true });
    }
    const refreshSelection = (): void => {
      if (operation !== this.operation) return;
      if (this.mode === "paginated") {
        const win = contents.window;
        if (win && (win.scrollX !== 0 || win.scrollY !== 0)) {
          try { win.scrollTo(0, 0); } catch { /* Detached frame; ignore. */ }
        }
      }
      if (this.selection && this.selectionDocument === document) this.captureSelection(contents);
    };
    this.host.addEventListener("scroll", refreshSelection, true);
    contents.window?.addEventListener("scroll", refreshSelection);
    contents.window?.addEventListener("resize", refreshSelection);
    this.frameCleanups.set(document, () => {
      document.removeEventListener("selectionchange", onSelectionChange);
      document.removeEventListener("mousedown", onMouseDown, true);
      document.removeEventListener("click", onClick, true);
      document.removeEventListener("auxclick", onClick, true);
      document.removeEventListener("keydown", onKeyDown);
      document.removeEventListener("wheel", onWheel);
      document.removeEventListener("touchstart", onTouchStart);
      document.removeEventListener("touchend", onTouchEnd);
      document.removeEventListener("touchcancel", onTouchCancel);
      this.host.removeEventListener("scroll", refreshSelection, true);
      contents.window?.removeEventListener("scroll", refreshSelection);
      contents.window?.removeEventListener("resize", refreshSelection);
    });
  }

  private async createRendition(mode: ReaderMode, appearance: Appearance, pageLayout: PageLayout): Promise<number> {
    const operation = ++this.operation;
    this.clearSelection();
    this.cleanupFrames();
    this.destroyRendition();
    this.host.replaceChildren();
    this.mode = mode;
    this.pageLayout = pageLayout;
    this.currentAppearance = appearance;

    const contentHooks = this.book!.spine.hooks?.content;
    const previousHooks = new Set(contentHooks?.list() ?? []);
    this.rendition = this.book!.renderTo(this.host, {
      width: "100%",
      height: "100%",
      allowScriptedContent: false,
      manager: mode === "continuous" ? "continuous" : "default",
      flow: mode === "continuous" ? "scrolled-doc" : "paginated",
      spread: mode === "paginated" && pageLayout === "double" ? "always" : "none",
      // epub.js sets each horizontal page inset to half of the column gap.
      ...(this.paginatedPageMargins && mode === "paginated" ? { gap: appearance.margin * 2 } : {})
    });
    this.renditionSpineHooks = (contentHooks?.list() ?? []).filter(hook => !previousHooks.has(hook));

    // epub.js owns publication frames. Hook each new frame without exposing its DOM
    // or an application bridge to publication content.
    const themeStylesheet = await this.style(appearance);
    if (operation !== this.operation) throw new Error("Reader operation superseded");
    // epub.js themes.register(name, string) treats the string as a URL, not CSS.
    // Apply both appearance and chapter breaks to every frame before layout.
    this.currentStylesheet = themeStylesheet;
    this.rendition.hooks?.content?.register((contents: FrameContents) => {
      this.installViewportScrollGuard(operation);
      this.styleFrame(contents.document);
      this.attachFrame(contents, operation);
    });

    this.rendition.on("relocated", (location: unknown) => {
      if (operation !== this.operation) return;
      if (this.mode === "paginated") this.clearSelection();
      // The event already contains the measured location. Recomputing it walks
      // the publication DOM again and delays navigation in long chapters.
      this.updateSnapshot(location);
    });
    this.rendition.on("removed", (_section: unknown, view: { contents?: FrameContents }) => {
      const document = view?.contents?.document;
      if (!document) return;
      this.frameCleanups.get(document)?.();
      this.frameCleanups.delete(document);
      if (this.selectionDocument === document) this.clearSelection();
    });
    await timeout(this.rendition.display(), "initial display");
    if (operation !== this.operation) throw new Error("Reader operation superseded");
    this.installViewportScrollGuard(operation);
    return operation;
  }

  private destroyRendition(): void {
    this.cleanupViewportScrollGuard();
    // epub.js binds metadata hooks to each rendition but leaves them on the
    // book's spine after destroy, where they retain and call obsolete renderers.
    for (const hook of this.renditionSpineHooks) this.book?.spine.hooks?.content.deregister(hook);
    this.renditionSpineHooks = [];
    const stage = (this.rendition as unknown as { manager?: { stage?: { orientationChangeFunc?: EventListener } } } | undefined)?.manager?.stage;
    // The pinned engine removes "orientationChange" although it registered
    // lowercase "orientationchange", retaining a closed stage on window.
    if (stage?.orientationChangeFunc) window.removeEventListener("orientationchange", stage.orientationChangeFunc);
    this.rendition?.destroy();
    this.rendition = undefined;
  }

  private styleFrame(document: Document): void {
    let style = document.getElementById("reader-user-v1");
    if (!style) {
      style = document.createElement("style");
      style.id = "reader-user-v1";
      document.head.append(style);
    }
    // Scrolled contents.size() gives the body the full frame width. Let it
    // shrink around our horizontal margins rather than overflow to the right.
    const scrollbarCss = this.hideScrollbars
      ? " html, body { scrollbar-width: none !important; -ms-overflow-style: none !important; } html::-webkit-scrollbar, body::-webkit-scrollbar { display: none !important; width: 0 !important; height: 0 !important; }"
      : "";
    style.textContent = this.currentStylesheet + scrollbarCss + (this.mode === "paginated"
      ? PAGINATED_CHAPTER_BREAK
      : " body { width: auto !important; }");
  }

  private async style(appearance: Appearance): Promise<string> {
    const palette = appearanceColors(appearance, getSystemTheme() === "dark");
    const colors = [palette.color, palette.background];
    this.host.style.backgroundColor = colors[1]!;
    const linkColors = [palette.link, palette.visited];
    const family = /^[A-Za-z0-9 ]+$/.test(appearance.fontFamily) ? appearance.fontFamily : "Liberation Sans Reader";
    let fontFace = ReaderAdapter.fontCss.get(family);
    if (fontFace === undefined) {
      fontFace = "";
      try {
        const provider = this.fontProvider;
        if (provider) {
          const data = await provider.getFontData(family);
          if (data
            && data.family === family
            && data.mime === "font/ttf"
            && typeof data.data === "string"
            && data.data.length > 0
            && /^[A-Za-z0-9+/=]+$/.test(data.data)) {
            fontFace = `@font-face { font-family: '${family}'; src: url(data:font/ttf;base64,${data.data}) format('truetype'); font-display: swap; }`;
          }
        } else {
          const readerApi = (window as Window & {
            readerApi?: { listFonts(): Promise<unknown>; getFontData(fontId: string): Promise<unknown> };
          }).readerApi;
          if (readerApi) {
            const list = await readerApi.listFonts() as { ok: boolean; value?: Array<{ id: string; family: string; installed: boolean }> };
            const font = list.ok ? list.value?.find(item => item.installed && item.family === family) : undefined;
            if (font) {
              const data = await readerApi.getFontData(font.id) as { ok: boolean; value?: { family: string; mime: string; data: string } };
              if (data.ok && data.value?.family === family && data.value.mime === "font/ttf" && /^[A-Za-z0-9+/=]+$/.test(data.value.data)) {
                fontFace = `@font-face { font-family: '${family}'; src: url(data:font/ttf;base64,${data.value.data}) format('truetype'); font-display: swap; }`;
              }
            }
          }
        }
      } catch { /* A missing font falls back to the system font without blocking reading. */ }
      if (fontFace) ReaderAdapter.fontCss.set(family, fontFace);
    }
    const fontColorOverride = appearance.theme === "custom" && appearance.fontColor
      ? `body * { color: ${palette.color} !important; }` : "";
    return `${fontFace} html, body { color: ${colors[0]} !important; background: ${colors[1]} !important; } ${fontColorOverride} body { font-family: '${family}', sans-serif !important; font-size: ${appearance.fontSize}px !important; line-height: ${appearance.lineHeight} !important; margin-left: ${appearance.margin}px !important; margin-right: ${appearance.margin}px !important; } p { margin-block: ${appearance.paragraphSpacing}em !important; } a { color: ${linkColors[0]} !important; ${appearance.theme === "custom" ? "text-decoration: underline !important;" : ""} } a:visited { color: ${linkColors[1]} !important; }`;
  }

  private async restore(location?: ReaderLocation): Promise<void> {
    if (!location) return;
    const resolved = await this.resolveLocation(location);
    try { await this.display(resolved.cfi ?? resolved.href); } catch { await this.display(resolved.href); }
  }

  private async display(target: string): Promise<void> { await timeout(this.rendition!.display(target)); }

  private hrefFor(cfi?: string): string | undefined { try { return cfi ? this.book!.spine.get(this.book!.locations?.locationFromCfi?.(cfi) as unknown as number ?? 0)?.href : undefined; } catch { return undefined; } }

  private toc(): TocItem[] {
    const normalize = (items: NavItem[]): TocItem[] => items.filter(item => typeof item.href === "string" && item.href).map(item => ({ id: item.id, label: item.label, href: item.href, children: normalize(item.subitems ?? []) }));
    return normalize(this.book?.navigation?.toc ?? []);
  }

  private activeToc(href: string, cfi?: string, resourceProgress = 0): { item: TocItem; progress: number } | undefined {
    const baseHref = withoutFragment(href);
    const all = (items: TocItem[]): TocItem[] => items.flatMap(item => [item, ...all(item.children)]);
    const entries = all(this.toc());
    const matches = entries.filter(item => withoutFragment(item.href) === baseHref);
    if (!matches.length) {
      const currentIndex = this.book?.spine.get(baseHref)?.index;
      if (currentIndex === undefined) return undefined;
      const prior = entries.map(item => ({ item, index: this.book?.spine.get(withoutFragment(item.href))?.index }))
        .filter((entry): entry is { item: TocItem; index: number } => entry.index !== undefined && entry.index <= currentIndex);
      const active = prior.at(-1);
      if (!active) return undefined;
      const later = entries.map(item => this.book?.spine.get(withoutFragment(item.href))?.index)
        .find(index => index !== undefined && index > currentIndex);
      const end = later ?? this.book?.packaging?.spine?.length ?? currentIndex + 1;
      const progress = (currentIndex + resourceProgress - active.index) / Math.max(1, end - active.index);
      return { item: active.item, progress: Math.max(0, Math.min(1, progress)) };
    }
    let range: Range | undefined;
    try { range = cfi ? this.rendition?.getRange(cfi) : undefined; } catch { /* Use the resource fallback. */ }
    const document = range?.startContainer.ownerDocument;
    const body = document && bodyOf(document);
    if (!range || !document || !body) return { item: matches[0]!, progress: resourceProgress };
    const anchors = matches.map(item => {
      const fragment = item.href.split("#")[1];
      let element: Element | null = null;
      element = fragment ? anchorOf(document, fragment) : body;
      return { item, element };
    }).filter((entry): entry is { item: TocItem; element: Element } => !!entry.element);
    if (!anchors.length) return { item: matches[0]!, progress: resourceProgress };
    const before = (element: Element): boolean => {
      if (element === range.startContainer || element.contains(range.startContainer)) return true;
      return Boolean(element.compareDocumentPosition(range.startContainer) & 4);
    };
    let activeIndex = 0;
    anchors.forEach((entry, index) => { if (before(entry.element)) activeIndex = index; });
    const active = anchors[activeIndex]!;
    const next = anchors[activeIndex + 1];
    try {
      const traversed = document.createRange();
      traversed.setStartBefore(active.element);
      traversed.setEnd(range.startContainer, range.startOffset);
      const whole = document.createRange();
      whole.setStartBefore(active.element);
      if (next) whole.setEndBefore(next.element);
      else whole.setEnd(body, body.childNodes.length);
      const total = whole.toString().length;
      return { item: active.item, progress: total ? Math.max(0, Math.min(1, traversed.toString().length / total)) : 0 };
    } catch { return { item: active.item, progress: resourceProgress }; }
  }

  private async resolveLocation(location: ReaderLocation): Promise<ReaderLocation> {
    const resolved = await resolveReplacementLocation(replacementBook(this.book!), location);
    return resolved ?? location;
  }

  private extractQuoteForCfi(cfi?: string): { quote: string; quotePrefix: string; quoteSuffix: string } | undefined {
    if (!cfi) return undefined;
    try {
      const range = this.rendition?.getRange(cfi);
      if (!range) return undefined;
      const document = range.startContainer.ownerDocument;
      const body = document && bodyOf(document);
      const text = body?.textContent;
      if (!document || !body || !text) return undefined;
      const before = document.createRange();
      before.setStart(body, 0);
      before.setEnd(range.startContainer, range.startOffset);
      const offset = before.toString().length;
      const context = captureQuoteAtOffset(text, offset);
      if (!context) return undefined;
      return { quote: context.quote, quotePrefix: context.prefix, quoteSuffix: context.suffix };
    } catch {
      return undefined;
    }
  }

  private captureLocationWithQuote(): ReaderLocation {
    const loc = this.captureLocation();
    if (loc.cfi && !loc.quote) {
      const quote = this.extractQuoteForCfi(loc.cfi);
      if (quote) return { ...loc, ...quote };
    }
    return loc;
  }

  private async enrichQuote(location: ReaderLocation): Promise<void> {
    if (!location.cfi) return;
    const operation = this.operation;
    const quote = this.extractQuoteForCfi(location.cfi);
    if (operation !== this.operation) return;
    if (!quote || this.snapshot?.location.cfi !== location.cfi) return;
    const enriched = { ...this.snapshot.location, ...quote };
    this.snapshot = { ...this.snapshot, location: enriched };
    for (const listener of this.listeners) listener(this.snapshot);
  }

  private reflowFallback(): ReaderLocation {
    const location = this.captureLocation();
    const active = this.activeToc(location.href, location.cfi, location.resourceProgress);
    return active ? { href: active.item.href, navId: active.item.id } : { href: location.href };
  }

  private updateSnapshot(current?: unknown): ReaderSnapshot {
    const location = current === undefined ? this.captureLocation() : this.locationFromRendition(current);
    const toc = this.toc();
    const active = this.activeToc(location.href, location.cfi, location.resourceProgress);
    const spineIndex = this.book?.spine.get(location.href)?.index ?? 0;
    const spineCount = this.book?.packaging?.spine?.length ?? 0;
    const overallProgress = Math.max(0, Math.min(1, spineCount > 0 ? (spineIndex + (location.resourceProgress ?? 0)) / spineCount : location.resourceProgress ?? 0));
    const snapshot: ReaderSnapshot = {
      title: String(this.book?.packaging?.metadata?.title ?? "Untitled book"),
      toc,
      location,
      label: active?.item.label ?? String(this.book?.packaging?.metadata?.title ?? "Untitled book"),
      progress: active ? location.navProgress ?? 0 : overallProgress,
      overallProgress,
      hasNavigation: toc.length > 0
    };
    this.snapshot = snapshot;
    for (const listener of this.listeners) listener(snapshot);
    void this.enrichQuote(location);
    return snapshot;
  }
}

const BLOCK_TAGS = new Set([
  "P", "DIV", "LI", "BLOCKQUOTE", "DD", "DT", "TD", "TH",
  "H1", "H2", "H3", "H4", "H5", "H6", "FIGCAPTION", "ARTICLE", "SECTION",
]);

export function extractSelectionSentence(range: Range, selectedText: string): string | undefined {
  try {
    const cleanSelected = selectedText.replace(/\s+/g, " ").trim();
    if (!cleanSelected || cleanSelected.length > 300) return undefined;
    let node: Node | null = range.commonAncestorContainer;
    if (node.nodeType === Node.TEXT_NODE) node = node.parentElement;
    let block: Element | null = node instanceof Element ? node : null;
    while (block && !BLOCK_TAGS.has(block.tagName) && block.parentElement) {
      block = block.parentElement;
    }
    const rawBlock = (block?.textContent ?? "").replace(/\s+/g, " ").trim();
    if (!rawBlock || rawBlock.length <= cleanSelected.length) return undefined;

    // Locate the selection offset inside the block using a range from block start.
    let offset = -1;
    if (block && range.startContainer.ownerDocument) {
      try {
        const before = range.startContainer.ownerDocument.createRange();
        before.setStart(block, 0);
        before.setEnd(range.startContainer, range.startOffset);
        offset = before.toString().replace(/\s+/g, " ").trimStart().length;
      } catch {
        offset = -1;
      }
    }
    if (offset < 0 || offset >= rawBlock.length) {
      offset = rawBlock.indexOf(cleanSelected);
    }
    if (offset < 0) return undefined;

    // Expand backward and forward to sentence boundaries.
    let start = 0;
    for (let i = Math.min(offset, rawBlock.length - 1); i > 0; i -= 1) {
      const ch = rawBlock[i - 1];
      if ((ch === "." || ch === "!" || ch === "?" || ch === "…" || ch === "\n") && /\s/.test(rawBlock[i])) {
        start = i + 1;
        break;
      }
    }
    let end = rawBlock.length;
    const afterStart = Math.min(rawBlock.length, offset + cleanSelected.length);
    for (let i = afterStart; i < rawBlock.length; i += 1) {
      const ch = rawBlock[i];
      if (ch === "." || ch === "!" || ch === "?" || ch === "…") {
        let j = i + 1;
        while (j < rawBlock.length && /["'”»’)\]]/.test(rawBlock[j])) j += 1;
        if (j === rawBlock.length || /\s/.test(rawBlock[j])) {
          end = j;
          break;
        }
      }
    }
    const sentence = rawBlock.slice(start, end).trim();
    if (!sentence || sentence === cleanSelected || sentence.length > 600) {
      if (sentence.length > 600) {
        const windowStart = Math.max(0, offset - 180);
        const windowEnd = Math.min(rawBlock.length, offset + cleanSelected.length + 220);
        const excerpt = rawBlock.slice(windowStart, windowEnd).trim();
        return excerpt && excerpt !== cleanSelected ? excerpt : undefined;
      }
      return undefined;
    }
    return sentence;
  } catch {
    return undefined;
  }
}
