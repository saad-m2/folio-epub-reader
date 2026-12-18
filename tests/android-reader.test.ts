import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import React, { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import fs from "node:fs";
import path from "node:path";
import JSZip from "jszip";
import type { SafeError } from "../src/shared/contracts";
import type { ReaderSelection } from "../src/renderer/reader-adapter";

import { LeafApp } from "../android/leaf-app/src/LeafApp";
import type {
  AndroidLaunchState,
  AndroidLibraryBook,
  AndroidOpenSessionResponse,
  LeafAndroidBridge,
  Settings,
  TranslationProvidersSnapshot,
} from "../android/leaf-app/src/bridge/android-bridge";
import { createLeafAndroidBridge, loadSessionArchiveBytes } from "../android/leaf-app/src/bridge/android-bridge";
import {
  DEFAULT_ANDROID_APPEARANCE,
  computeReaderStatus,
  flattenToc,
  normalizeReaderSettings,
  resolveEffectivePageLayout,
  shouldTriggerViewportReflow,
} from "../android/leaf-app/src/reader-layout";
import type { ReaderAdapterLike } from "../android/leaf-app/src/AndroidReaderView";

type AndroidResult<T> = { ok: true; value: T } | { ok: false; error: SafeError };
type ReaderLocationLike = {
  href: string;
  cfi?: string;
  navId?: string;
  navProgress?: number;
  resourceProgress?: number;
  quote?: string;
  quotePrefix?: string;
  quoteSuffix?: string;
};
type ReaderSnapshotLike = {
  title: string;
  toc: Array<{ id: string; label: string; href: string; children: any[] }>;
  location: ReaderLocationLike;
  label: string;
  progress: number;
  overallProgress: number;
  hasNavigation: boolean;
};

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

class TestResizeObserver {
  private static instances: TestResizeObserver[] = [];
  private readonly callback: ResizeObserverCallback;
  private target: Element | null = null;

  constructor(callback: ResizeObserverCallback) {
    this.callback = callback;
    TestResizeObserver.instances.push(this);
  }

  observe(target: Element): void {
    this.target = target;
  }

  unobserve(): void {}
  disconnect(): void {
    this.target = null;
  }

  static triggerAll(): void {
    for (const inst of TestResizeObserver.instances) {
      if (inst.target) {
        inst.callback([{ target: inst.target, contentRect: inst.target.getBoundingClientRect() } as ResizeObserverEntry], inst as unknown as ResizeObserver);
      }
    }
  }

  static reset(): void {
    TestResizeObserver.instances = [];
  }
}

(globalThis as unknown as { ResizeObserver?: typeof ResizeObserver }).ResizeObserver =
  TestResizeObserver as unknown as typeof ResizeObserver;

const BOOK_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "33333333-3333-4333-8333-333333333333";
const CID = "00000000-0000-4000-8000-000000000001";

function makeBook(overrides: Partial<AndroidLibraryBook> = {}): AndroidLibraryBook {
  return {
    id: BOOK_ID,
    title: "Dune",
    author: "Frank Herbert",
    progress: 0.25,
    missing: false,
    availability: "readable",
    accessGeneration: 1,
    hasCover: false,
    lastOpenedAt: 1000,
    ...overrides,
  };
}

function ok<T>(value: T): AndroidResult<T> {
  return { ok: true, value };
}

function makeBridge(
  overrides: Partial<LeafAndroidBridge> & { books?: AndroidLibraryBook[]; initialSettings?: Settings } = {},
): LeafAndroidBridge & {
  closeSessionCalls: Array<{ sessionId: string }>;
  saveLocatorCalls: any[];
  openSessionCalls: any[];
  saveSettingsCalls: Settings[];
} {
  let books = [...(overrides.books ?? [makeBook()])];
  let currentSettings: Settings = overrides.initialSettings ?? {
    mode: "continuous",
    pageLayout: "single",
    appearance: DEFAULT_ANDROID_APPEARANCE,
  };
  const closeSessionCalls: Array<{ sessionId: string }> = [];
  const saveLocatorCalls: any[] = [];
  const openSessionCalls: any[] = [];
  const saveSettingsCalls: Settings[] = [];
  const base: any = {
    ...createLeafAndroidBridge({}),
    closeSessionCalls,
    saveLocatorCalls,
    openSessionCalls,
    saveSettingsCalls,
    async getLaunchState() {
      return ok<AndroidLaunchState>({ hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length });
    },
    async listLibrary() {
      return ok([...books]);
    },
    async getBookDetails(request: { bookId: string }) {
      const book = books.find((b) => b.id === request.bookId);
      return book ? ok(book) : { ok: false, error: { code: "NOT_FOUND", correlationId: CID } };
    },
    async openSession(request: { bookId: string }) {
      openSessionCalls.push(request);
      const book = books.find((b) => b.id === request.bookId);
      if (!book) return { ok: false, error: { code: "NOT_FOUND", correlationId: CID } };
      return ok<AndroidOpenSessionResponse>({
        sessionId: SESSION_ID,
        bookId: book.id,
        accessGeneration: book.accessGeneration,
        progress: book.progress,
        locator: { href: "chapter-1.xhtml", navId: "c1", navProgress: 0.1 },
      });
    },
    async closeSession(request: { sessionId: string }) {
      closeSessionCalls.push(request);
      return ok({ sessionId: request.sessionId, closed: true as const });
    },
    async saveLocator(request: any) {
      saveLocatorCalls.push(request);
      books = books.map((b) => (b.id === request.bookId ? { ...b, progress: request.progress } : b));
      return ok({ saved: true as const, bookId: request.bookId, accessGeneration: 1 });
    },
    async removeBook(request: { bookId: string; confirmed: true }) {
      books = books.filter((b) => b.id !== request.bookId);
      return ok({ removed: true as const, bookId: request.bookId });
    },
    async getSettings() {
      return ok(currentSettings);
    },
    async saveSettings(request: Settings) {
      currentSettings = request;
      saveSettingsCalls.push(request);
      return ok(request);
    },
    async listFonts() {
      return ok([
        {
          fontId: "liberation-sans",
          familyName: "Liberation Sans Reader",
          label: "Liberation Sans",
          sourceKind: "bundled",
          bundled: true,
          installed: true,
          installedAt: 100,
          license: {
            name: "SIL Open Font License 1.1",
            url: "https://github.com/liberationfonts/liberation-fonts/blob/main/LICENSE",
            copyright: "Digitized data copyright (c) 2010 Google Corporation; Copyright (c) 2012 Red Hat, Inc. Reserved Font Name: Liberation.",
          },
        },
      ]);
    },
    async downloadFont(request: any) {
      return ok({
        fontId: request.fontId,
        familyName: "Atkinson Hyperlegible Reader",
        label: "Atkinson Hyperlegible",
        sourceKind: "downloaded",
        bundled: false,
        installed: true,
        installedAt: 200,
        license: {
          name: "SIL Open Font License 1.1",
          url: "https://github.com/google/fonts/blob/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/OFL.txt",
          copyright: "Copyright 2020 Braille Institute of America, Inc.",
        },
      });
    },
    async getFontData(request: any) {
      return ok({
        fontId: request.fontId,
        familyName: request.fontId === "atkinson-hyperlegible" ? "Atkinson Hyperlegible Reader" : "Liberation Sans Reader",
        mime: "font/ttf" as const,
        dataBase64: "dGVzdA==",
      });
    },
    async getGuardStats() {
      return ok({ blockedNavigations: 0, blockedResources: 0, blockedDownloads: 0 });
    },
    async readSessionArchiveChunk(request: { sessionId: string; offset: number; maxBytes: number }) {
      return ok({ sessionId: request.sessionId, offset: request.offset, totalBytes: 0, eof: true, dataBase64: "" });
    },
    async pickBooks() {
      return ok({ cancelled: true, entryPoint: "picker" as const, items: [] });
    },
    async consumePendingImports() {
      return ok({ cancelled: false, entryPoint: "open_with" as const, items: [] });
    },
    async resolveImportConflict() {
      return ok({
        outcome: "cancelled" as const,
        book: null,
        shouldOpenReader: false,
        pendingToken: null,
        existingBookId: null,
        existingTitle: null,
        candidateTitle: null,
        canAddSeparately: false,
        locatorReset: false,
        errorCode: null,
        message: "Cancelled.",
      });
    },
    async recoverTemporaryGrant() {
      return ok({ cancelled: true, item: null });
    },
    async getBookCover() {
      return ok({ bookId: BOOK_ID, dataUrl: null });
    },
    async revalidateLibrary() {
      return ok({ checkedCount: 0, updatedCount: 0, erasedCount: 0, books: [...books] });
    },
    async prepareOpenBook(request: { bookId: string }) {
      const open = await base.openSession(request);
      if (!open.ok) {
        return ok({
          outcome: "unavailable" as const,
          session: null,
          book: books[0] ?? null,
          conflictItem: null,
          cloudOfflineHint: false,
          errorCode: "SOURCE_UNREADABLE" as const,
          message: "Unavailable.",
        });
      }
      return ok({
        outcome: "opened" as const,
        session: open.value,
        book: books.find((b) => b.id === request.bookId) ?? books[0] ?? null,
        conflictItem: null,
        cloudOfflineHint: false,
        errorCode: null,
        message: "Opened.",
      });
    },
    async relinkBook() {
      return ok({ cancelled: true, item: null });
    },
    ...overrides,
  };
  return base;
}

function makeSnapshot(overrides: Partial<ReaderSnapshotLike> = {}): ReaderSnapshotLike {
  return {
    title: "Dune",
    toc: [
      {
        id: "c1",
        label: "Chapter 1",
        href: "chapter-1.xhtml",
        children: [{ id: "c1-sub", label: "Opening Scene", href: "chapter-1.xhtml#inner", children: [] }],
      },
      { id: "c2", label: "Chapter 2", href: "chapter-2.xhtml", children: [] },
    ],
    location: { href: "chapter-1.xhtml", navId: "c1", navProgress: 0.1 } as ReaderLocationLike,
    label: "Chapter 1",
    progress: 0.1,
    overallProgress: 0.15,
    hasNavigation: true,
    ...overrides,
  };
}

type FakeAdapter = ReaderAdapterLike & {
  calls: Record<string, any[]>;
  emit: (patch?: Partial<ReaderSnapshotLike>) => void;
  emitInteraction: (interaction: any) => void;
  emitSelection: (selection: ReaderSelection | undefined) => void;
};

function makeFakeAdapter(initial: ReaderSnapshotLike = makeSnapshot()): {
  factory: (host: HTMLElement) => FakeAdapter;
  adapter: FakeAdapter;
} {
  let snapshot = { ...initial };
  let listener: ((s: ReaderSnapshotLike) => void) | null = null;
  let interactionListener: ((i: any) => void) | null = null;
  let selectionListener: ((selection: ReaderSelection | undefined) => void) | null = null;
  const calls: Record<string, any[]> = {
    open: [],
    close: [],
    goTo: [],
    goToProgress: [],
    setMode: [],
    setPageLayout: [],
    applyAppearance: [],
    reflow: [],
    next: [],
    previous: [],
    clearSelection: [],
  };
  const adapter: FakeAdapter = {
    calls,
    async open(input) {
      calls.open.push(input);
      snapshot = { ...snapshot };
      return snapshot;
    },
    async close() {
      calls.close.push([]);
    },
    async goTo(location) {
      calls.goTo.push(location);
      snapshot = {
        ...snapshot,
        location,
        label: location.navId === "c1-sub" ? "Opening Scene" : location.href,
        progress: 0.25,
        overallProgress: 0.35,
      };
      listener?.(snapshot);
      return snapshot;
    },
    async goToProgress(fraction) {
      calls.goToProgress.push(fraction);
      snapshot = {
        ...snapshot,
        progress: fraction,
        overallProgress: fraction,
      };
      listener?.(snapshot);
      return snapshot;
    },
    async setMode(mode, appearance, pageLayout) {
      calls.setMode.push([mode, appearance, pageLayout]);
      snapshot = { ...snapshot };
      return snapshot;
    },
    async setPageLayout(layout, appearance) {
      calls.setPageLayout.push([layout, appearance]);
      snapshot = { ...snapshot };
      return snapshot;
    },
    async applyAppearance(appearance) {
      calls.applyAppearance.push([appearance]);
      snapshot = { ...snapshot };
      return snapshot;
    },
    async reflow(appearance) {
      calls.reflow.push([appearance]);
      snapshot = { ...snapshot };
      return snapshot;
    },
    async next() {
      calls.next.push([]);
      snapshot = { ...snapshot, overallProgress: Math.min(1, snapshot.overallProgress + 0.1) };
      listener?.(snapshot);
    },
    async previous() {
      calls.previous.push([]);
      snapshot = { ...snapshot, overallProgress: Math.max(0, snapshot.overallProgress - 0.1) };
      listener?.(snapshot);
    },
    captureLocation() {
      return snapshot.location;
    },
    clearSelection() {
      calls.clearSelection.push([]);
      selectionListener?.(undefined);
    },
    subscribe(fn) {
      listener = fn;
      return () => {
        if (listener === fn) listener = null;
      };
    },
    subscribeInteraction(fn) {
      interactionListener = fn;
      return () => {
        if (interactionListener === fn) interactionListener = null;
      };
    },
    subscribeSelection(fn) {
      selectionListener = fn;
      return () => { selectionListener = null; };
    },
    emit(patch) {
      snapshot = { ...snapshot, ...patch };
      listener?.(snapshot);
    },
    emitInteraction(interaction) {
      interactionListener?.(interaction);
    },
    emitSelection(selection) { selectionListener?.(selection); },
  };
  return { factory: () => adapter, adapter };
}

async function flushMicrotasks(rounds = 5): Promise<void> {
  for (let i = 0; i < rounds; i += 1) {
    await act(async () => {
      await Promise.resolve();
    });
  }
}

async function render(ui: React.ReactElement): Promise<{ container: HTMLElement; root: Root }> {
  const container = document.createElement("div");
  document.body.appendChild(container);
  const root = createRoot(container);
  await act(async () => {
    root.render(ui);
  });
  await flushMicrotasks();
  return { container, root };
}

function text(el: Element | null | undefined): string {
  return (el?.textContent ?? "").replace(/\s+/g, " ").trim();
}

function byText(container: HTMLElement, tag: string, value: string): HTMLElement {
  const found = Array.from(container.querySelectorAll(tag)).find((el) => text(el) === value);
  if (!found) throw new Error(`Missing ${tag} with text "${value}"`);
  return found as HTMLElement;
}

describe("android reader helpers", () => {
  it("normalizes settings with defaults", () => {
    expect(normalizeReaderSettings(null)).toEqual({
      mode: "continuous",
      pageLayout: "single",
      appearance: DEFAULT_ANDROID_APPEARANCE,
    });
    expect(
      normalizeReaderSettings({
        mode: "paginated",
        pageLayout: "double",
        appearance: { ...DEFAULT_ANDROID_APPEARANCE, fontSize: 20 },
      }),
    ).toEqual({
      mode: "paginated",
      pageLayout: "double",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, fontSize: 20 },
    });
  });

  it("resolves effective page layout and viewport reflow policy", () => {
    expect(resolveEffectivePageLayout("continuous", "double", 1200)).toBe("single");
    expect(resolveEffectivePageLayout("paginated", "double", 500)).toBe("single");
    expect(resolveEffectivePageLayout("paginated", "double", 759)).toBe("single");
    expect(resolveEffectivePageLayout("paginated", "double", 760)).toBe("double");

    expect(shouldTriggerViewportReflow({ width: 390, height: 800 }, { width: 390, height: 800 })).toBe(false);
    expect(shouldTriggerViewportReflow({ width: 390, height: 800 }, { width: 390, height: 760 })).toBe(false);
    expect(shouldTriggerViewportReflow({ width: 390, height: 800 }, { width: 392, height: 800 })).toBe(true);
    expect(shouldTriggerViewportReflow({ width: 390, height: 800 }, { width: 390, height: 860 })).toBe(true);
    expect(
      shouldTriggerViewportReflow(
        { width: 390, height: 900 },
        { width: 390, height: 600 },
        { innerHeight: 900, visualHeight: 600 },
      ),
    ).toBe(false);
  });

  it("flattens nested toc and computes reader status", () => {
    const flat = flattenToc([
      { id: "1", label: "One", href: "1.xhtml", children: [{ id: "1.1", label: "Child", href: "1.xhtml#c", children: [] }] },
    ]);
    expect(flat.map((x) => [x.depth, x.item.label])).toEqual([
      [0, "One"],
      [1, "Child"],
    ]);
    expect(computeReaderStatus(null, "Fallback", 0.33)).toEqual({ label: "Fallback", percent: 33 });
    expect(computeReaderStatus(makeSnapshot({ hasNavigation: false, title: "Book", progress: 0.5 }), "Fallback", 0.1)).toEqual({
      label: "Book",
      percent: 50,
    });
  });

  it("keeps strict Android WebView CSP with script-src self and object/base/form locked down", () => {
    const html = fs.readFileSync(path.resolve(__dirname, "../android/leaf-app/web/index.html"), "utf8");
    const cspMatch = html.match(/http-equiv="Content-Security-Policy"\s+content="([^"]+)"/i);
    expect(cspMatch).not.toBeNull();
    const csp = cspMatch![1]!;
    expect(csp).toContain("default-src 'none'");
    expect(csp).toContain("script-src 'self'");
    expect(csp).not.toContain("script-src 'self' 'unsafe-inline'");
    expect(csp).toContain("object-src 'none'");
    expect(csp).toContain("base-uri 'none'");
    expect(csp).toContain("form-action 'none'");
    expect(csp).toContain("style-src 'self' blob: 'unsafe-inline'");
    expect(csp).toContain("frame-src 'self' blob:");
  });
});

describe("android reader (A10)", () => {
  let container: HTMLElement;
  let root: Root;

  beforeEach(() => {
    document.body.innerHTML = "";
    TestResizeObserver.reset();
    Object.defineProperty(window, "innerWidth", { value: 390, writable: true, configurable: true });
    Object.defineProperty(window, "innerHeight", { value: 844, writable: true, configurable: true });
    vi.useFakeTimers();
  });

  afterEach(async () => {
    vi.useRealTimers();
    Object.defineProperty(document, "visibilityState", { value: "visible", configurable: true });
    if (root) {
      await act(async () => {
        root.unmount();
      });
    }
    container?.remove();
    document.body.innerHTML = "";
  });

  it("loadSessionArchiveBytes reassembles epub3-nested-nav.epub and a built EPUB 2 NCX archive from chunks", async () => {
    vi.useRealTimers();
    const epub3Bytes = fs.readFileSync(path.resolve(__dirname, "fixtures", "epub3-nested-nav.epub"));
    const epub2Zip = new JSZip();
    epub2Zip.file("mimetype", "application/epub+zip", { compression: "STORE" });
    epub2Zip.file(
      "META-INF/container.xml",
      '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>',
    );
    epub2Zip.file(
      "OEBPS/package.opf",
      '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" version="2.0" unique-identifier="id"><metadata><dc:title>EPUB 2 Test</dc:title><dc:identifier id="id">epub2-test</dc:identifier><dc:creator>Author</dc:creator></metadata><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine toc="ncx"><itemref idref="c1"/></spine></package>',
    );
    epub2Zip.file(
      "OEBPS/toc.ncx",
      '<?xml version="1.0"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap><navPoint id="n1" playOrder="1"><navLabel><text>Chapter 1</text></navLabel><content src="c1.xhtml"/></navPoint></navMap></ncx>',
    );
    epub2Zip.file(
      "OEBPS/c1.xhtml",
      '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>C1</title></head><body><p>Hello EPUB 2</p></body></html>',
    );
    const epub2Bytes = await epub2Zip.generateAsync({ type: "nodebuffer" });

    for (const bytes of [epub3Bytes, epub2Bytes]) {
      const bridge = makeBridge({
        async readSessionArchiveChunk(request: { sessionId: string; offset: number; maxBytes: number }) {
          const slice = bytes.subarray(request.offset, request.offset + request.maxBytes);
          return ok({
            sessionId: request.sessionId,
            offset: request.offset,
            totalBytes: bytes.length,
            eof: request.offset + slice.length >= bytes.length,
            dataBase64: slice.toString("base64"),
          });
        },
      });
      const result = await loadSessionArchiveBytes(bridge, SESSION_ID, { chunkSize: 1024 });
      expect(result.ok).toBe(true);
      if (result.ok) {
        expect(Buffer.from(result.value).equals(bytes)).toBe(true);
      }
    }
  });

  it("translates only on demand, discards changed selections and requires explicit Retry after backgrounding", async () => {
    const { factory, adapter } = makeFakeAdapter();
    const providers: TranslationProvidersSnapshot = {
      current: "microsoft",
      providers: (["microsoft", "zpk", "lara", "traduck", "deepl"] as const).map((provider) => ({
        provider,
        configured: provider === "microsoft" || provider === "deepl",
        availability: "unknown",
        credentialError: false,
      })),
    };
    const translate = vi.fn<LeafAndroidBridge["translateSelection"]>();
    let finish!: (response: Awaited<ReturnType<typeof translate>>) => void;
    translate.mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
    const cancel = vi.fn<LeafAndroidBridge["cancelTranslation"]>().mockResolvedValue(ok({}));
    const copy = vi.fn<LeafAndroidBridge["copyTranslation"]>().mockResolvedValue(ok({}));
    const bridge = makeBridge({
      listTranslationProviders: async () => ok(providers),
      translateSelection: translate,
      cancelTranslation: cancel,
      copyTranslation: copy,
    });
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));
    await act(async () => { container.querySelector<HTMLButtonElement>(".book-card-open")!.click(); });
    await act(async () => { adapter.emitSelection({ text: "Guten Tag.", cfi: "passage-1", rects: [] }); });
    expect(translate).not.toHaveBeenCalled();

    await act(async () => { byText(container, "button", "Translate").click(); });
    const first = translate.mock.calls[0][0];
    expect(first).toMatchObject({ sessionId: SESSION_ID, text: "Guten Tag." });
    await act(async () => { adapter.emitSelection({ text: "Wie geht es dir?", cfi: "passage-2", rects: [] }); });
    expect(cancel).toHaveBeenCalledWith({ sessionId: SESSION_ID, requestId: first.requestId });
    await act(async () => {
      finish(ok({ requestId: first.requestId, provider: "microsoft", text: "Stale result", fallback: false, snapshot: providers }));
    });
    expect(container.textContent).not.toContain("Stale result");
    expect(translate).toHaveBeenCalledTimes(1);

    await act(async () => { byText(container, "button", "Translate").click(); });
    await act(async () => {
      Object.defineProperty(document, "visibilityState", { value: "hidden", configurable: true });
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(cancel).toHaveBeenCalledTimes(2);
    await act(async () => {
      Object.defineProperty(document, "visibilityState", { value: "visible", configurable: true });
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(translate).toHaveBeenCalledTimes(2);
    await act(async () => { byText(container, "button", "Retry").click(); });
    const retry = translate.mock.calls[2][0];
    expect(retry.text).toBe("Wie geht es dir?");
    const result = "<b>How are you?</b>";
    await act(async () => {
      finish(ok({ requestId: retry.requestId, provider: "deepl", text: result, fallback: true, snapshot: { ...providers, current: "deepl" } }));
    });
    expect(container.querySelector(".android-translation-text")?.textContent).toBe(result);
    expect(container.querySelector(".android-translation-text b")).toBeNull();
    await act(async () => { byText(container, "button", "Expand").click(); });
    expect(container.querySelector(".android-translation-result")?.getAttribute("data-expanded")).toBe("true");
    await act(async () => { byText(container, "button", "Copy").click(); });
    expect(copy).toHaveBeenCalledWith({ sessionId: SESSION_ID, requestId: retry.requestId });
  });

  it("offers Copy beside Translate, dismisses translation on outside tap without turning pages, and clears selection on dismiss", async () => {
    const { factory, adapter } = makeFakeAdapter();
    const providers: TranslationProvidersSnapshot = {
      current: "microsoft",
      providers: (["microsoft", "zpk", "lara", "traduck", "deepl"] as const).map((provider) => ({
        provider,
        configured: provider === "microsoft",
        availability: "available",
        credentialError: false,
      })),
    };
    const translate = vi.fn<LeafAndroidBridge["translateSelection"]>().mockImplementation(async (req) =>
      ok({ requestId: req.requestId, provider: "microsoft", text: "Good morning.", fallback: false, snapshot: providers }),
    );
    const copySelection = vi.fn<LeafAndroidBridge["copySelection"]>().mockResolvedValue(ok({}));
    const bridge = makeBridge({
      initialSettings: { mode: "paginated", pageLayout: "single", appearance: DEFAULT_ANDROID_APPEARANCE },
      listTranslationProviders: async () => ok(providers),
      translateSelection: translate,
      copySelection,
    });
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));
    await act(async () => { container.querySelector<HTMLButtonElement>(".book-card-open")!.click(); });

    // Selecting text offers Translate, icon-only Copy, and Anki; tapping Copy copies text and clears selection.
    await act(async () => { adapter.emitSelection({ text: "Guten Morgen.", cfi: "p-1", rects: [] }); });
    const bar = container.querySelector(".reader-selection-bar");
    expect(bar).not.toBeNull();
    expect(byText(container, "button", "Translate")).toBeTruthy();
    expect(byText(container, "button", "Anki")).toBeTruthy();
    const copyBtn = container.querySelector<HTMLButtonElement>('button[data-testid="reader-selection-copy"]')!;
    expect(copyBtn).not.toBeNull();
    expect(copyBtn.getAttribute("aria-label")).toBe("Copy");
    expect(text(copyBtn)).toBe("");
    await act(async () => { copyBtn.click(); });
    expect(copySelection).toHaveBeenCalledWith({ sessionId: SESSION_ID, text: "Guten Morgen." });
    expect(adapter.calls.clearSelection.length).toBe(1);
    expect(container.querySelector(".reader-selection-bar")).toBeNull();
    expect(container.querySelector(".reader-selection-toast")?.textContent).toContain("Copied to clipboard.");

    // Tapping outside the open translation sheet dismisses it and clears selection without turning pages.
    await act(async () => { adapter.emitSelection({ text: "Guten Morgen.", cfi: "p-1", rects: [] }); });
    await act(async () => { byText(container, "button", "Translate").click(); });
    expect(container.querySelector(".android-translation-result")).not.toBeNull();
    const backdrop = container.querySelector<HTMLElement>('[data-testid="reader-translation-backdrop"]')!;
    expect(backdrop).not.toBeNull();
    await act(async () => { backdrop.click(); });
    expect(container.querySelector(".android-translation-result")).toBeNull();
    expect(container.querySelector(".reader-selection-bar")).toBeNull();
    expect(adapter.calls.clearSelection.length).toBe(2);
    expect(adapter.calls.next.length).toBe(0);
    expect(adapter.calls.previous.length).toBe(0);

    // Clicking Dismiss also clears selection; reader interactions while translation is open never turn pages.
    await act(async () => { adapter.emitSelection({ text: "Guten Morgen.", cfi: "p-1", rects: [] }); });
    await act(async () => { byText(container, "button", "Translate").click(); });
    await act(async () => { adapter.emitInteraction({ kind: "swipe", direction: "next" }); });
    expect(adapter.calls.next.length).toBe(0);
    expect(container.querySelector(".android-translation-result")).not.toBeNull();
    await act(async () => { adapter.emitInteraction({ kind: "reader-click", zone: "right" }); });
    expect(adapter.calls.next.length).toBe(0);
    expect(container.querySelector(".android-translation-result")).toBeNull();
    expect(container.querySelector(".reader-selection-bar")).toBeNull();
    expect(adapter.calls.clearSelection.length).toBe(3);

    // Explicit Dismiss button also clears selection cleanly.
    await act(async () => { adapter.emitSelection({ text: "Guten Morgen.", cfi: "p-1", rects: [] }); });
    await act(async () => { byText(container, "button", "Translate").click(); });
    await act(async () => { byText(container, "button", "Dismiss").click(); });
    expect(container.querySelector(".android-translation-result")).toBeNull();
    expect(container.querySelector(".reader-selection-bar")).toBeNull();
    expect(adapter.calls.clearSelection.length).toBe(4);
  });

  it("hides global chrome, toggles quiet controls, navigates nested TOC with focus restore, and persists mode/spread/theme", async () => {
    const sampleBytes = fs.readFileSync(path.resolve(__dirname, "fixtures", "epub3-nested-nav.epub"));
    const { factory, adapter } = makeFakeAdapter();
    const bridge = makeBridge({
      async readSessionArchiveChunk(request) {
        const slice = sampleBytes.subarray(request.offset, request.offset + request.maxBytes);
        return ok({
          sessionId: request.sessionId,
          offset: request.offset,
          totalBytes: sampleBytes.length,
          eof: request.offset + slice.length >= sampleBytes.length,
          dataBase64: slice.toString("base64"),
        });
      },
    });
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));

    await act(async () => {
      (container.querySelector(".book-card-open") as HTMLButtonElement).click();
    });
    await flushMicrotasks();

    expect(adapter.calls.open.length).toBe(1);
    expect(Buffer.from(adapter.calls.open[0].archiveBytes).equals(sampleBytes)).toBe(true);
    expect(adapter.calls.open[0].mode).toBe("continuous");
    expect(adapter.calls.open[0].pageLayout).toBe("single");

    // Global nav chrome is hidden while actively reading, and quiet chrome starts collapsed.
    expect(container.querySelector('[data-reader-active="true"]')).not.toBeNull();
    expect(container.querySelector(".bottom-nav")).toBeNull();
    expect(container.querySelector(".topbar-nav")).toBeNull();
    expect(container.querySelector(".fab-add")).toBeNull();
    expect(container.querySelector(".reader-floating-topbar")?.getAttribute("data-chrome-visible")).toBe("false");
    expect(text(container.querySelector('[data-testid="reader-status-label"]'))).toBe("Chapter 1");

    // Blank center tap reveals Lithium-style icon-only top bar and bottom progress scrubber (never Previous/Next buttons).
    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "center" });
    });
    expect(container.querySelector(".reader-floating-topbar")?.getAttribute("data-chrome-visible")).toBe("true");
    expect(container.querySelector(".reader-floating-bottombar")?.getAttribute("data-chrome-visible")).toBe("true");
    expect(container.querySelector('button[aria-label="Previous page"]')).toBeNull();
    expect(container.querySelector('button[aria-label="Next page"]')).toBeNull();

    // Top bar uses icon-only buttons without text labels for Contents and Reader settings.
    const contentsBtn = container.querySelector('button[data-testid="reader-toc-trigger"]') as HTMLButtonElement;
    const settingsBtn = container.querySelector('button[data-testid="reader-settings-trigger"]') as HTMLButtonElement;
    expect(contentsBtn).not.toBeNull();
    expect(settingsBtn).not.toBeNull();
    expect(contentsBtn.getAttribute("aria-label")).toBe("Contents");
    expect(settingsBtn.getAttribute("aria-label")).toBe("Reader settings");
    expect(text(contentsBtn)).toBe("");
    expect(text(settingsBtn)).toBe("");

    // Bottom bar provides an interactive progress scrubber.
    const scrubber = container.querySelector('input.reader-scrubber[type="range"]') as HTMLInputElement;
    expect(scrubber).not.toBeNull();
    const nativeInputValue = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value");
    await act(async () => {
      nativeInputValue?.set?.call(scrubber, "65");
      scrubber.dispatchEvent(new Event("change", { bubbles: true }));
    });
    await flushMicrotasks();
    expect(adapter.calls.goToProgress).toContain(0.65);

    // Open nested TOC sheet (no visible title heading), check active state + depth, navigate to #inner fragment, auto-hide chrome.
    contentsBtn.focus();
    await act(async () => {
      contentsBtn.click();
    });
    const tocSheet = container.querySelector('#reader-toc-sheet[role="dialog"][aria-modal="true"]') as HTMLElement;
    expect(tocSheet).not.toBeNull();
    expect(tocSheet.getAttribute("aria-label")).toBe("Table of contents");
    expect(tocSheet.querySelector(".reader-sheet-title")).toBeNull();
    expect(byText(container, "button", "Chapter 1").getAttribute("aria-current")).toBe("location");
    const subItemBtn = byText(container, "button", "Opening Scene");
    expect(subItemBtn.getAttribute("data-depth")).toBe("1");

    await act(async () => {
      subItemBtn.click();
    });
    await act(async () => {
      vi.advanceTimersByTime(10);
    });
    await flushMicrotasks();
    expect(adapter.calls.goTo[0]).toEqual({ href: "chapter-1.xhtml#inner", navId: "c1-sub" });
    expect(container.querySelector("#reader-toc-sheet")).toBeNull();
    expect(container.querySelector(".reader-floating-topbar")?.getAttribute("data-chrome-visible")).toBe("false");

    // Re-open chrome, open Reader settings via icon button, enable Page-by-page + Two pages + Sepia, verify narrow fallback note.
    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "center" });
    });
    settingsBtn.focus();
    await act(async () => {
      settingsBtn.click();
    });
    expect(container.querySelector('#reader-settings-sheet[role="dialog"][aria-modal="true"]')).not.toBeNull();

    await act(async () => {
      byText(container, "button", "Page-by-page").click();
    });
    await flushMicrotasks();
    expect(bridge.saveSettingsCalls.at(-1)?.mode).toBe("paginated");
    expect(adapter.calls.setMode.at(-1)?.[0]).toBe("paginated");

    await act(async () => {
      byText(container, "button", "Two pages").click();
    });
    await flushMicrotasks();
    // Preferred layout persisted globally as double, while narrow phone keeps effective single + note.
    expect(bridge.saveSettingsCalls.at(-1)?.pageLayout).toBe("double");
    expect(container.querySelector('[data-reader-active="true"]')?.getAttribute("data-effective-layout")).toBe("single");
    expect(container.textContent).toContain("Two pages turns on automatically on wider screens or in landscape.");

    await act(async () => {
      byText(container, "button", "Sepia").click();
    });
    await flushMicrotasks();
    expect(bridge.saveSettingsCalls.at(-1)?.appearance?.theme).toBe("sepia");
    expect(adapter.calls.applyAppearance.at(-1)?.[0]?.theme).toBe("sepia");

    // Close settings via Close icon button -> restores focus; NO Previous/Next buttons in paginated mode!
    await act(async () => {
      (container.querySelector('#reader-settings-sheet button[aria-label="Close"]') as HTMLButtonElement).click();
    });
    await act(async () => {
      vi.advanceTimersByTime(10);
    });
    expect(container.querySelector("#reader-settings-sheet")).toBeNull();
    expect(document.activeElement).toBe(settingsBtn);

    expect(container.querySelector('button[aria-label="Previous page"]')).toBeNull();
    expect(container.querySelector('button[aria-label="Next page"]')).toBeNull();

    // Paginated edge taps and horizontal swipes turn pages cleanly without visible buttons.
    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "right" });
    });
    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "left" });
    });
    await act(async () => {
      adapter.emitInteraction({ kind: "swipe", direction: "next" });
    });
    await act(async () => {
      adapter.emitInteraction({ kind: "swipe", direction: "previous" });
    });
    expect(adapter.calls.next.length).toBe(2);
    expect(adapter.calls.previous.length).toBe(2);

    // Resize from narrow phone (390px) to tablet width (900px): two-page spread activates automatically!
    Object.defineProperty(window, "innerWidth", { value: 900, writable: true, configurable: true });
    await act(async () => {
      TestResizeObserver.triggerAll();
      vi.advanceTimersByTime(180);
    });
    await flushMicrotasks();
    expect(container.querySelector('[data-reader-active="true"]')?.getAttribute("data-effective-layout")).toBe("double");
    expect(adapter.calls.setPageLayout.at(-1)?.[0]).toBe("double");
  });

  it("renders calm empty TOC message when publication has no navigation", async () => {
    const { factory, adapter } = makeFakeAdapter(
      makeSnapshot({ toc: [], hasNavigation: false, title: "Plain EPUB", progress: 0.4, overallProgress: 0.4 }),
    );
    const bridge = makeBridge();
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));

    await act(async () => {
      (container.querySelector(".book-card-open") as HTMLButtonElement).click();
    });
    await flushMicrotasks();
    expect(text(container.querySelector('[data-testid="reader-status-label"]'))).toBe("Plain EPUB");

    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "center" });
    });
    await act(async () => {
      (container.querySelector('button[data-testid="reader-toc-trigger"]') as HTMLButtonElement).click();
    });
    expect(container.textContent).toContain("doesn't include a table of contents");
  });

  it("debounces locator saves, flushes on visibilitychange and exit, and restores prior Home tab via Back", async () => {
    const { factory, adapter } = makeFakeAdapter();
    const bridge = makeBridge();
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));

    // Switch to Home first so prior browse tab is Home.
    await act(async () => {
      (container.querySelector('button[data-nav="home"]') as HTMLButtonElement).click();
    });
    await flushMicrotasks();
    await act(async () => {
      (container.querySelector(".continue-actions button.btn-primary") as HTMLButtonElement).click();
    });
    await flushMicrotasks();

    // Emit relocation -> waits for 500ms debounce before saving overallProgress.
    await act(async () => {
      adapter.emit({
        location: { href: "chapter-2.xhtml", navId: "c2", navProgress: 0.5 },
        label: "Chapter 2",
        progress: 0.5,
        overallProgress: 0.62,
      });
    });
    expect(bridge.saveLocatorCalls.length).toBe(0);
    await act(async () => {
      vi.advanceTimersByTime(499);
    });
    expect(bridge.saveLocatorCalls.length).toBe(0);
    await act(async () => {
      vi.advanceTimersByTime(1);
    });
    await flushMicrotasks();
    expect(bridge.saveLocatorCalls.length).toBe(1);
    expect(bridge.saveLocatorCalls[0]).toMatchObject({
      sessionId: SESSION_ID,
      bookId: BOOK_ID,
      progress: 0.62,
      location: { href: "chapter-2.xhtml", navId: "c2", navProgress: 0.5 },
    });
    expect("selectionText" in bridge.saveLocatorCalls[0].location).toBe(false);
    expect("translationText" in bridge.saveLocatorCalls[0].location).toBe(false);

    // Immediate flush on backgrounding (visibilitychange hidden).
    await act(async () => {
      adapter.emit({
        location: { href: "chapter-3.xhtml", cfi: "epubcfi(/6/8)" },
        label: "Chapter 3",
        progress: 0.8,
        overallProgress: 0.78,
      });
      Object.defineProperty(document, "visibilityState", { value: "hidden", configurable: true });
      document.dispatchEvent(new Event("visibilitychange"));
    });
    await flushMicrotasks();
    expect(bridge.saveLocatorCalls.at(-1).progress).toBe(0.78);

    // Open sheet, verify Android Back unwinds sheet first, then exits Reader to Home and flushes locator.
    await act(async () => {
      adapter.emitInteraction({ kind: "reader-click", zone: "center" });
    });
    await act(async () => {
      (container.querySelector('button[data-testid="reader-settings-trigger"]') as HTMLButtonElement).click();
    });
    expect(container.querySelector('#reader-settings-sheet[role="dialog"]')).not.toBeNull();

    const back = (window as unknown as { __leafHandleBack: () => boolean }).__leafHandleBack;
    await act(async () => {
      expect(back()).toBe(true);
    });
    await act(async () => {
      vi.advanceTimersByTime(10);
    });
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    expect(container.querySelector('[data-reader-active="true"]')).not.toBeNull();

    const savesBeforeExit = bridge.saveLocatorCalls.length;
    await act(async () => {
      expect(back()).toBe(true);
    });
    await flushMicrotasks();
    expect(bridge.saveLocatorCalls.length).toBe(savesBeforeExit + 1);
    expect(container.querySelector('[data-reader-active="true"]')).toBeNull();
    expect(text(container.querySelector(".page-title"))).toBe("Home");
    expect(container.querySelector(".topbar-nav")).not.toBeNull();
  });

  it("opens Anki pre-filled from selected text or blank from the top bar and submits words", async () => {
    const { factory, adapter } = makeFakeAdapter();
    const getAnkiStatus = vi.fn().mockResolvedValue(ok({
      paired: true,
      online: true,
      remoteAnkiCapable: true,
      hostDisabled: false,
      activeDeckId: "german",
      profiles: [{
        id: "german",
        deckName: "German",
        modelName: "Basic",
        fields: ["Front", "Back"],
        keyField: "Front",
        placement: "subdeck",
        subdeckSuffix: "00_Added",
        targetDeckName: "German::00_Added",
        defaultTags: ["auto-anki"],
        sampleCount: 2,
        createdAt: "2026-12-18T00:00:00.000Z",
        updatedAt: "2026-12-18T00:00:00.000Z",
      }],
      jobs: [],
      pending: [],
    }));
    const submitAnkiWord = vi.fn().mockResolvedValue(ok({
      ok: true,
      queuedLocally: false,
    }));
    const bridge = makeBridge({
      getAnkiStatus,
      submitAnkiWord,
    });
    ({ container, root } = await render(React.createElement(LeafApp, { bridge, readerAdapterFactory: factory })));
    await act(async () => { container.querySelector<HTMLButtonElement>(".book-card-open")!.click(); });

    // 1. Selecting text and tapping Anki opens the sheet pre-filled with word and sentence context.
    await act(async () => {
      adapter.emitSelection({
        text: "Vorschläge",
        context: "Haben Sie weitere Vorschläge?",
        cfi: "p-1",
        rects: [],
      });
    });
    await act(async () => {
      container.querySelector<HTMLButtonElement>('button[data-testid="reader-selection-anki"]')!.click();
    });
    await flushMicrotasks();

    const sheet = container.querySelector('#reader-anki-sheet[role="dialog"]');
    expect(sheet).not.toBeNull();
    const wordInput = sheet!.querySelector<HTMLInputElement>('input[type="text"]')!;
    const contextInput = sheet!.querySelector<HTMLTextAreaElement>("textarea")!;
    expect(wordInput.value).toBe("Vorschläge");
    expect(contextInput.value).toBe("Haben Sie weitere Vorschläge?");

    const submitBtn = sheet!.querySelector<HTMLButtonElement>('button[type="submit"]')!;
    await act(async () => { submitBtn.click(); });
    await flushMicrotasks();
    expect(submitAnkiWord).toHaveBeenCalledWith(expect.objectContaining({
      word: "Vorschläge",
      context: "Haben Sie weitere Vorschläge?",
      deckId: "german",
    }));

    // Close sheet and open manually from top-bar Anki icon trigger.
    await act(async () => {
      sheet!.querySelector<HTMLButtonElement>('button[aria-label="Close"]')!.click();
    });
    expect(container.querySelector('#reader-anki-sheet')).toBeNull();

    const ankiTrigger = container.querySelector<HTMLButtonElement>('button[data-testid="reader-anki-trigger"]')!;
    expect(ankiTrigger).not.toBeNull();
    expect(ankiTrigger.getAttribute("aria-label")).toBe("Anki");
    await act(async () => { ankiTrigger.click(); });
    await flushMicrotasks();

    const manualSheet = container.querySelector('#reader-anki-sheet[role="dialog"]')!;
    expect(manualSheet).not.toBeNull();
    expect(manualSheet.querySelector<HTMLInputElement>('input[type="text"]')!.value).toBe("");
  });
});
