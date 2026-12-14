import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import React, { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import type { SafeError } from "../src/shared/contracts";
import { LeafApp } from "../android/leaf-app/src/LeafApp";
import { createLeafAndroidBridge } from "../android/leaf-app/src/bridge/android-bridge";
import type { ReaderAdapterLike } from "../android/leaf-app/src/AndroidReaderView";
import { AndroidAppearancePanel } from "../android/leaf-app/src/AndroidAppearancePanel";
import {
  APPEARANCE_BOUNDS,
  DEFAULT_ANDROID_APPEARANCE,
  clampEffectiveMargin,
  resolveEffectiveAppearance,
} from "../android/leaf-app/src/reader-layout";
import { createBridgeFontProvider, ensureShellFontLoaded } from "../android/leaf-app/src/font-loader";
import type {
  AndroidFontRecord,
  AndroidLaunchState,
  AndroidLibraryBook,
  AndroidOpenSessionResponse,
  LeafAndroidBridge,
  Settings,
} from "../android/leaf-app/src/bridge/android-bridge";

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

type AndroidResult<T> = { ok: true; value: T } | { ok: false; error: SafeError };
const BOOK_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "33333333-3333-4333-8333-333333333333";
const CID = "00000000-0000-4000-8000-000000000001";
const ok = <T,>(value: T): AndroidResult<T> => ({ ok: true, value });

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

function bundledFont(): AndroidFontRecord {
  return {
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
  };
}
function catalogFont(installed = false): AndroidFontRecord {
  return {
    fontId: "atkinson-hyperlegible",
    familyName: "Atkinson Hyperlegible Reader",
    label: "Atkinson Hyperlegible",
    sourceKind: "downloaded",
    bundled: false,
    installed,
    installedAt: installed ? 200 : 0,
    license: {
      name: "SIL Open Font License 1.1",
      url: "https://github.com/google/fonts/blob/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/OFL.txt",
      copyright: "Copyright 2020 Braille Institute of America, Inc.",
    },
  };
}

function makeBridge(overrides: Partial<LeafAndroidBridge> & { fonts?: AndroidFontRecord[]; settings?: Settings | null } = {}) {
  let fonts = [...(overrides.fonts ?? [bundledFont(), catalogFont(false)])];
  let settings: Settings = overrides.settings ?? { mode: "continuous", pageLayout: "single", appearance: { ...DEFAULT_ANDROID_APPEARANCE } };
  const calls = { saveSettingsCalls: [] as Settings[], downloadFontCalls: [] as Array<{ fontId: string }>, getFontDataCalls: [] as Array<{ fontId: string }>, readSessionArchiveChunkCalls: [] as Array<{ sessionId: string; offset: number; maxBytes: number }> };
  const downloadFontImpl = async (request: any) => {
      calls.downloadFontCalls.push(request);
      if (request.fontId !== "atkinson-hyperlegible") return { ok: false, error: { code: "NOT_FOUND", correlationId: CID } };
      const next = catalogFont(true);
      fonts = fonts.map((f) => f.fontId === next.fontId ? next : f);
      return ok(next);
    };
  const getFontDataImpl = async (request: any) => {
      calls.getFontDataCalls.push(request);
      const font = fonts.find((f) => f.fontId === request.fontId);
      if (!font || !font.installed) return { ok: false, error: { code: "NOT_FOUND", correlationId: CID } };
      return ok({ fontId: font.fontId, familyName: font.familyName, mime: "font/ttf" as const, dataBase64: "dGVzdA==" });
    };
  const bridge: any = {
    ...createLeafAndroidBridge({}),
    ...calls,
    async getLaunchState() { return ok<AndroidLaunchState>({ hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: 1 }); },
    async listLibrary() { return ok([makeBook()]); },
    async getBookDetails(_request?: any) { return ok(makeBook()); },
    async openSession() { return ok<AndroidOpenSessionResponse>({ sessionId: SESSION_ID, bookId: BOOK_ID, accessGeneration: 1, progress: 0.25, locator: { href: "chapter-1.xhtml" } }); },
    async closeSession(request: any) { return ok({ sessionId: request.sessionId, closed: true as const }); },
    async saveLocator(request: any) { return ok({ saved: true as const, bookId: request.bookId, accessGeneration: 1 }); },
    async removeBook(request: any) { return ok({ removed: true as const, bookId: request.bookId }); },
    async getSettings() { return ok(settings); },
    async saveSettings(request: any) { calls.saveSettingsCalls.push(request); settings = request; return ok(request); },
    async listFonts() { return ok([...fonts]); },
    downloadFont: vi.fn(downloadFontImpl),
    getFontData: vi.fn(getFontDataImpl),
    async getGuardStats() { return ok({ blockedNavigations: 0, blockedResources: 0, blockedDownloads: 0 }); },
    async pickBooks() { return ok({ cancelled: true, entryPoint: "picker" as const, items: [] }); },
    async consumePendingImports() { return ok({ cancelled: false, entryPoint: "open_with" as const, items: [] }); },
    async resolveImportConflict() { return ok({ outcome: "cancelled" as const, book: null, shouldOpenReader: false, pendingToken: null, existingBookId: null, existingTitle: null, candidateTitle: null, canAddSeparately: false, locatorReset: false, errorCode: null, message: "Cancelled." }); },
    async recoverTemporaryGrant() { return ok({ cancelled: true, item: null }); },
    async getBookCover() { return ok({ bookId: BOOK_ID, dataUrl: null }); },
    async revalidateLibrary() { return ok({ checkedCount: 0, updatedCount: 0, erasedCount: 0, books: [makeBook()] }); },
    async prepareOpenBook() {
      return ok({ outcome: "opened" as const, session: { sessionId: SESSION_ID, bookId: BOOK_ID, accessGeneration: 1, progress: 0.25, locator: { href: "chapter-1.xhtml" } }, book: makeBook(), conflictItem: null, cloudOfflineHint: false, errorCode: null, message: "Opened." });
    },
    async relinkBook() { return ok({ cancelled: true, item: null }); },
    async readSessionArchiveChunk(request: any) {
      calls.readSessionArchiveChunkCalls.push(request);
      return ok({ sessionId: request.sessionId, offset: request.offset, totalBytes: 0, eof: true, dataBase64: "" });
    },
  };
  const merged = Object.assign(bridge, calls, overrides);
  // ensure spy functions remain spies when not overridden
  if (!overrides.downloadFont) merged.downloadFont = vi.fn(downloadFontImpl);
  if (!overrides.getFontData) merged.getFontData = vi.fn(getFontDataImpl);
  return merged as any;
}

function flush(): Promise<void> {
  return act(async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve(); });
}
function byText(container: HTMLElement, selector: string, text: string): HTMLElement {
  const el = Array.from(container.querySelectorAll<HTMLElement>(selector)).find((n) => n.textContent?.trim() === text);
  if (!el) throw new Error(`Missing ${selector} "${text}"`);
  return el;
}
function maybeByText(container: HTMLElement, selector: string, text: string): HTMLElement | undefined {
  return Array.from(container.querySelectorAll<HTMLElement>(selector)).find((n) => n.textContent?.trim() === text);
}

function makeAdapter() {
  const calls = { open: [] as any[], applyAppearance: [] as any[], setMode: [] as any[], setPageLayout: [] as any[], reflow: [] as any[] };
  const snapshot: any = { title: "Dune", toc: [{ id: "c1", label: "Chapter 1", href: "chapter-1.xhtml", children: [] }], location: { href: "chapter-1.xhtml", navId: "c1" }, label: "Chapter 1", progress: 0.1, overallProgress: 0.1, hasNavigation: true };
  const factory = (_host: HTMLElement): ReaderAdapterLike => ({
    async open(input) { calls.open.push(input); return snapshot; },
    async close() {},
    async goTo() { return snapshot; },
    async setMode(mode, appearance, pageLayout) { calls.setMode.push([mode, appearance, pageLayout]); return snapshot; },
    async setPageLayout(pageLayout, appearance) { calls.setPageLayout.push([pageLayout, appearance]); return snapshot; },
    async applyAppearance(appearance) { calls.applyAppearance.push([appearance]); return snapshot; },
    async reflow(appearance) { calls.reflow.push([appearance]); return snapshot; },
    async next() {},
    async previous() {},
    captureLocation() { return snapshot.location; },
    subscribe(listener) { listener(snapshot); return () => {}; },
    subscribeInteraction() { return () => {}; },
  });
  return { calls, factory };
}

async function render(ui: React.ReactElement) {
  const container = document.createElement("div");
  document.body.appendChild(container);
  const root = createRoot(container);
  await act(async () => { root.render(ui); });
  await flush();
  return { container, root };
}

describe("android appearance/fonts (A11)", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    container = document.createElement("div");
    document.body.appendChild(container);
    root = createRoot(container);
    vi.useFakeTimers();
    Object.defineProperty(window, "innerWidth", { value: 1024, writable: true, configurable: true });
  });
  afterEach(async () => {
    await act(async () => { root.unmount(); });
    container.remove();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("uses Liberation Sans Reader as default and exposes appearance bounds without network", async () => {
    expect(DEFAULT_ANDROID_APPEARANCE.fontFamily).toBe("Liberation Sans Reader");
    expect(APPEARANCE_BOUNDS).toEqual({
      fontSize: { min: 12, max: 36, step: 1 },
      margin: { min: 16, max: 120, step: 8 },
      lineHeight: { min: 1.1, max: 2.5, step: 0.1 },
      paragraphSpacing: { min: 0, max: 4, step: 0.1 },
    });
    const bridge = makeBridge({ settings: { mode: "continuous", pageLayout: "single", appearance: { ...DEFAULT_ANDROID_APPEARANCE } } });
    const fetchSpy = vi.spyOn(globalThis, "fetch" as any).mockImplementation(() => { throw new Error("network should not be called"); });
    await act(async () => { root.render(React.createElement(LeafApp, { bridge })); });
    await flush();
    await act(async () => { byText(container, "button", "Settings").click(); });
    await flush();
    expect(container.textContent).toContain("Liberation Sans Reader");
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("supports all 5 themes in Settings and Reader and remembers custom colors", async () => {
    const adapter = makeAdapter();
    const bridge = makeBridge();
    await act(async () => { root.render(React.createElement(LeafApp, { bridge, readerAdapterFactory: adapter.factory })); });
    await flush();

    // Settings surface
    await act(async () => { byText(container, "button", "Settings").click(); });
    await flush();
    for (const label of ["System", "Light", "Sepia", "Dark", "Custom"]) {
      expect(maybeByText(container, "button", label)).toBeTruthy();
    }
    await act(async () => { byText(container, "button", "Custom").click(); }); await flush();
    const hexInput = container.querySelector('.color-picker-values input[type="text"]') as HTMLInputElement;
    const nativeInputValue = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
    await act(async () => {
      nativeInputValue?.set?.call(hexInput, '#123456');
      hexInput.dispatchEvent(new Event('input', { bubbles: true }));
    });
    await flush();
    const bgApply = Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Apply background color') as HTMLButtonElement;
    await act(async () => { bgApply.click(); }); await flush();
    const afterApply = bridge.saveSettingsCalls.at(-1);
    expect(afterApply?.appearance?.theme).toBe('custom');
    expect(afterApply?.appearance?.backgroundColor?.toLowerCase()).toBe('#123456');
    await act(async () => { byText(container, "button", "Sepia").click(); }); await flush();
    await act(async () => { byText(container, "button", "Custom").click(); }); await flush();
    const lastCustom = bridge.saveSettingsCalls.at(-1);
    expect(lastCustom?.appearance?.theme).toBe("custom");
    expect(lastCustom?.appearance?.backgroundColor?.toLowerCase()).toBe('#123456');

    // Reader surface
    await act(async () => { byText(container, "button", "Home").click(); }); await flush();
    await act(async () => { (container.querySelector(".book-card-open") as HTMLButtonElement).click(); }); await flush();
    await act(async () => { (container.querySelector('button[data-testid="reader-settings-trigger"]') as HTMLButtonElement).click(); }); await flush();
    for (const label of ["System", "Light", "Sepia", "Dark", "Custom"]) {
      const sheet = container.querySelector("#reader-settings-sheet");
      expect(Array.from(sheet!.querySelectorAll("button")).some((b) => b.textContent?.trim() === label)).toBe(true);
    }
  });

  it("single color wheel supports background/font targets, draft reset on switch, and reset-to-automatic", async () => {
    const onChange = vi.fn();
    const ui = React.createElement(AndroidAppearancePanel, {
      idPrefix: "t",
      surface: "settings",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, theme: "sepia" },
      fonts: [bundledFont()],
      downloadingFontId: null,
      fontError: null,
      onChangeAppearance: onChange,
      onDownloadFont: async () => {},
    });
    const rendered = await render(ui);
    // only one wheel
    expect(rendered.container.querySelectorAll(".color-wheel").length).toBe(1);
    // applying font color on preset captures background and sets custom
    await act(async () => { byText(rendered.container, "button", "Font").click(); }); await flush();
    expect(rendered.container.querySelectorAll(".color-wheel").length).toBe(1);
    await act(async () => { byText(rendered.container, "button", "Apply font color").click(); }); await flush();
    const fontApply = onChange.mock.calls.at(-1)?.[0];
    expect(fontApply.theme).toBe("custom");
    expect(fontApply.backgroundColor).toBe("#eee7d8");
    expect(fontApply.fontColor).toBeTruthy();

    // switching target resets draft (key changes) and background apply preserves explicit font color
    onChange.mockClear();
    const rendered2 = await render(React.createElement(AndroidAppearancePanel, {
      idPrefix: "t2",
      surface: "settings",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, theme: "custom", backgroundColor: "#112233", fontColor: "#abcdef" },
      fonts: [bundledFont()],
      downloadingFontId: null,
      fontError: null,
      onChangeAppearance: onChange,
      onDownloadFont: async () => {},
    }));
    // reset button visible
    const reset = byText(rendered2.container, "button", "Reset font color to automatic");
    // switch to background and apply preserves fontColor
    await act(async () => { byText(rendered2.container, "button", "Background").click(); }); await flush();
    const hex2 = rendered2.container.querySelector('.color-picker-values input[type="text"]') as HTMLInputElement;
    const nativeInputValue = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
    await act(async () => {
      nativeInputValue?.set?.call(hex2, '#445566');
      hex2.dispatchEvent(new Event('input', { bubbles: true }));
    });
    await flush();
    const applyBg = Array.from(rendered2.container.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Apply background color') as HTMLButtonElement;
    await act(async () => { applyBg.click(); }); await flush();
    expect(onChange.mock.calls.at(-1)?.[0].fontColor).toBe("#abcdef");
    expect(onChange.mock.calls.at(-1)?.[0].backgroundColor?.toLowerCase()).toBe('#445566');
    // reset strips fontColor
    await act(async () => { reset.click(); }); await flush();
    const afterReset = onChange.mock.calls.at(-1)?.[0];
    expect(afterReset.fontColor).toBeUndefined();
    // reset keeps theme/customization but strips explicit font color
    expect(afterReset.backgroundColor).toBe("#112233");

    // When on Sepia preset with a remembered backgroundColor, applying font color captures Sepia (#eee7d8).
    const onSepiaChange = vi.fn();
    const rendered3 = await render(React.createElement(AndroidAppearancePanel, {
      idPrefix: "t3",
      surface: "settings",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, theme: "sepia", backgroundColor: "#112233" },
      fonts: [bundledFont()],
      downloadingFontId: null,
      fontError: null,
      onChangeAppearance: onSepiaChange,
      onDownloadFont: async () => {},
    }));
    await act(async () => { byText(rendered3.container, "button", "Font").click(); }); await flush();
    const preview3 = rendered3.container.querySelector(".custom-color-preview") as HTMLElement;
    expect(preview3.style.background).toBe("rgb(238, 231, 216)");
    await act(async () => { byText(rendered3.container, "button", "Apply font color").click(); }); await flush();
    const capturedFromSepia = onSepiaChange.mock.calls.at(-1)?.[0];
    expect(capturedFromSepia.theme).toBe("custom");
    expect(capturedFromSepia.backgroundColor).toBe("#eee7d8");
    expect(capturedFromSepia.fontColor).toBeTruthy();
  });

  it("typography steppers respect bounds", async () => {
    const onChange = vi.fn();
    const { container: c } = await render(React.createElement(AndroidAppearancePanel, {
      idPrefix: "s",
      surface: "settings",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, fontSize: 12, margin: 16, lineHeight: 1.1, paragraphSpacing: 0 },
      fonts: [bundledFont()],
      downloadingFontId: null,
      fontError: null,
      onChangeAppearance: onChange,
      onDownloadFont: async () => {},
    }));
    const decSize = c.querySelector('button[aria-label="Decrease text size"]') as HTMLButtonElement;
    const decMargin = c.querySelector('button[aria-label="Decrease page margins"]') as HTMLButtonElement;
    const decLine = c.querySelector('button[aria-label="Decrease line spacing"]') as HTMLButtonElement;
    const decPara = c.querySelector('button[aria-label="Decrease paragraph spacing"]') as HTMLButtonElement;
    expect(decSize.disabled).toBe(true);
    expect(decMargin.disabled).toBe(true);
    expect(decLine.disabled).toBe(true);
    expect(decPara.disabled).toBe(true);

    const onChange2 = vi.fn();
    const { container: c2 } = await render(React.createElement(AndroidAppearancePanel, {
      idPrefix: "s2",
      surface: "settings",
      appearance: { ...DEFAULT_ANDROID_APPEARANCE, fontSize: 36, margin: 120, lineHeight: 2.5, paragraphSpacing: 4 },
      fonts: [bundledFont()],
      downloadingFontId: null,
      fontError: null,
      onChangeAppearance: onChange2,
      onDownloadFont: async () => {},
    }));
    expect((c2.querySelector('button[aria-label="Increase text size"]') as HTMLButtonElement).disabled).toBe(true);
    expect((c2.querySelector('button[aria-label="Increase page margins"]') as HTMLButtonElement).disabled).toBe(true);
    expect((c2.querySelector('button[aria-label="Increase line spacing"]') as HTMLButtonElement).disabled).toBe(true);
    expect((c2.querySelector('button[aria-label="Increase paragraph spacing"]') as HTMLButtonElement).disabled).toBe(true);
  });

  it("clamps narrow-phone margins with explanatory note and reapplies on widen", async () => {
    const narrow = clampEffectiveMargin(120, 360, "single");
    expect(narrow.clamped).toBe(true);
    expect(narrow.margin).toBe(60); // (360-240)/2 = 60
    const narrow2 = clampEffectiveMargin(120, 411, "single");
    expect(narrow2.clamped).toBe(true);
    expect(narrow2.margin).toBe(85); // floor((411-240)/2)=85
    const wide = clampEffectiveMargin(120, 1100, "double");
    expect(wide.clamped).toBe(false);
    expect(wide.margin).toBe(120);
    const resolved = resolveEffectiveAppearance({ ...DEFAULT_ANDROID_APPEARANCE, margin: 120 }, 360, "single", ["Liberation Sans Reader"]);
    expect(resolved.marginClamped).toBe(true);
    expect(resolved.appearance.margin).toBe(60);
    expect(resolved.requestedMargin).toBe(120);

    // Reader integration: resize triggers applyAppearance when clamped margin changes.
    Object.defineProperty(window, "innerWidth", { value: 360, writable: true, configurable: true });
    const adapter = makeAdapter();
    const bridge = makeBridge({ settings: { mode: "continuous", pageLayout: "single", appearance: { ...DEFAULT_ANDROID_APPEARANCE, margin: 120 } } });
    await act(async () => { root.render(React.createElement(LeafApp, { bridge, readerAdapterFactory: adapter.factory })); });
    await flush();
    await act(async () => { (container.querySelector(".book-card-open") as HTMLButtonElement).click(); }); await flush();
    expect(adapter.calls.open.length).toBeGreaterThan(0);
    expect(adapter.calls.open[0].appearance.margin).toBe(60);
    await act(async () => { (container.querySelector('button[data-testid="reader-settings-trigger"]') as HTMLButtonElement).click(); }); await flush();
    expect(container.textContent).toContain("Saved 120px; narrowed automatically on this screen so text stays comfortable to read.");

    Object.defineProperty(window, "innerWidth", { value: 1100, writable: true, configurable: true });
    // mock stage width used by component
    const stage = container.querySelector(".reader-stage") as HTMLElement;
    Object.defineProperty(stage, "clientWidth", { value: 1100, configurable: true });
    Object.defineProperty(stage, "clientHeight", { value: 800, configurable: true });
    await act(async () => {
      window.dispatchEvent(new Event("resize"));
      vi.advanceTimersByTime(200);
    });
    await flush();
    const lastApply = adapter.calls.applyAppearance.at(-1)?.[0] ?? adapter.calls.reflow.at(-1)?.[0];
    expect(lastApply.margin).toBe(120);
  });

  it("shows font catalog/licensing, downloads on explicit action, and handles offline failure safely", async () => {
    const downloadFont = vi.fn(async (request: any) => ({ ok: false as const, error: { code: "SERVICE_UNAVAILABLE", correlationId: CID } }));
    const bridge = makeBridge({ downloadFont } as any);
    await act(async () => { root.render(React.createElement(LeafApp, { bridge })); });
    await flush();
    await act(async () => { byText(container, "button", "Settings").click(); }); await flush();
    expect(container.textContent).toContain("Liberation Sans");
    expect(container.textContent).toContain("Atkinson Hyperlegible");
    expect(container.textContent).toContain("SIL Open Font License 1.1");
    expect(container.textContent).toContain("Included");
    const downloadBtn = byText(container, "button", "Download");
    await act(async () => { downloadBtn.click(); }); await flush();
    expect(downloadFont).toHaveBeenCalledWith({ fontId: "atkinson-hyperlegible" });
    expect(container.textContent).toContain("Couldn't download this font right now");
    // existing theme/controls still present
    expect(maybeByText(container, "button", "Sepia")).toBeTruthy();

    // success path: Download installs offline without auto-switching active font; explicit "Use font" activates it
    const bridge2 = makeBridge();
    const { container: c2, root: r2 } = await render(React.createElement(LeafApp, { bridge: bridge2 }));
    await act(async () => { byText(c2, "button", "Settings").click(); }); await flush();
    await act(async () => { byText(c2, "button", "Download").click(); }); await flush();
    expect(bridge2.downloadFont).toHaveBeenCalledWith({ fontId: "atkinson-hyperlegible" });
    expect(bridge2.saveSettingsCalls.length).toBe(0);
    expect(c2.textContent).toContain("Available offline");
    const useBtn = byText(c2, "button", "Use font");
    await act(async () => { useBtn.click(); }); await flush();
    expect(bridge2.saveSettingsCalls.at(-1)?.appearance.fontFamily).toBe("Atkinson Hyperlegible Reader");
    await act(async () => { r2.unmount(); }); c2.remove();
  });

  it("createBridgeFontProvider and ensureShellFontLoaded behave safely", async () => {
    const fonts = [bundledFont(), catalogFont(true)];
    const bridge = makeBridge({ fonts });
    const provider = createBridgeFontProvider(bridge, () => fonts);
    const data = await provider.getFontData("Atkinson Hyperlegible Reader");
    expect(data).toEqual({ family: "Atkinson Hyperlegible Reader", mime: "font/ttf", data: "dGVzdA==" });
    const missing = await provider.getFontData("Nope");
    expect(missing).toBeUndefined();

    // ensureShellFontLoaded: no FontFace in jsdom by default -> returns false safely
    const loaded = await ensureShellFontLoaded(bridge, { fontId: "atkinson-hyperlegible", familyName: "Atkinson Hyperlegible Reader", installed: true });
    expect(typeof loaded).toBe("boolean");

    // with fake FontFace
    const add = vi.fn();
    (globalThis as any).FontFace = class {
      family: string;
      source: string;
      constructor(family: string, source: string) { this.family = family; this.source = source; }
      async load() { return this; }
    };
    Object.defineProperty(document, "fonts", { value: { add }, configurable: true });
    const bridge2 = makeBridge({ fonts });
    const okLoad = await ensureShellFontLoaded(bridge2 as any, { fontId: "atkinson-hyperlegible", familyName: "Atkinson Hyperlegible Reader", installed: true });
    expect(okLoad).toBe(true);
    expect(add).toHaveBeenCalledTimes(1);
    const okLoad2 = await ensureShellFontLoaded(bridge2 as any, { fontId: "atkinson-hyperlegible", familyName: "Atkinson Hyperlegible Reader", installed: true });
    expect(okLoad2).toBe(true);
    expect(bridge2.getFontData).toHaveBeenCalledTimes(1); // cached
  });
});
