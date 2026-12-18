import React, { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import fs from "node:fs";
import path from "node:path";
import { LeafApp } from "../android/leaf-app/src/LeafApp";
import { createLeafAndroidBridge } from "../android/leaf-app/src/bridge/android-bridge";
import type { ReaderAdapterLike } from "../android/leaf-app/src/AndroidReaderView";
import type {
  AndroidImportBatchResponse,
  AndroidImportItem,
  AndroidLaunchState,
  AndroidLibraryBook,
  AndroidOpenSessionResponse,
  AndroidRecoverTemporaryGrantResponse,
  LeafAndroidBridge,
  Settings,
} from "../android/leaf-app/src/bridge/android-bridge";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

function makeBook(overrides: Partial<AndroidLibraryBook> = {}): AndroidLibraryBook {
  return {
    id: "11111111-1111-4111-8111-111111111111",
    title: "Dune",
    author: "Frank Herbert",
    progress: 0,
    missing: false,
    availability: "readable",
    accessGeneration: 1,
    hasCover: false,
    lastOpenedAt: 1000,
    ...overrides,
  };
}

function makeStubAdapterFactory(): (host: HTMLElement) => ReaderAdapterLike {
  return () => {
    const snapshot: any = {
      title: "Stub Book",
      toc: [],
      location: { href: "chapter-1.xhtml" },
      label: "Stub Book",
      progress: 0,
      overallProgress: 0,
      hasNavigation: false,
    };
    const listeners = new Set<(s: any) => void>();
    const interactions = new Set<(i: any) => void>();
    return {
      async open() { return snapshot; },
      async close() {},
      async goTo() { return snapshot; },
      async setMode() { return snapshot; },
      async setPageLayout() { return snapshot; },
      async applyAppearance() { return snapshot; },
      async reflow() { return snapshot; },
      async next() {},
      async previous() {},
      captureLocation() { return snapshot.location; },
      subscribe(listener: (s: any) => void) { listeners.add(listener); listener(snapshot); return () => listeners.delete(listener); },
      subscribeInteraction(listener: (i: any) => void) { interactions.add(listener); return () => interactions.delete(listener); },
    };
  };
}

function makeBridge(overrides: Partial<LeafAndroidBridge> & {
  books?: AndroidLibraryBook[];
  readSessionArchiveChunk?: (request: { sessionId: string; offset: number; maxBytes: number }) => Promise<{ ok: true; value: { sessionId: string; offset: number; totalBytes: number; eof: boolean; dataBase64: string } } | { ok: false; error: { code: string } }>;
} = {}): LeafAndroidBridge & {
  openSessionCalls: Array<{ bookId: string }>;
  removeBookCalls: Array<{ bookId: string; confirmed: true }>;
  closeSessionCalls: Array<{ sessionId: string }>;
} {
  let books = [...(overrides.books ?? [])];
  const openSessionCalls: Array<{ bookId: string }> = [];
  const removeBookCalls: Array<{ bookId: string; confirmed: true }> = [];
  const closeSessionCalls: Array<{ sessionId: string }> = [];

  const base: LeafAndroidBridge & {
    openSessionCalls: Array<{ bookId: string }>;
    removeBookCalls: Array<{ bookId: string; confirmed: true }>;
    closeSessionCalls: Array<{ sessionId: string }>;
  } = {
    openSessionCalls,
    removeBookCalls,
    closeSessionCalls,
    ...createLeafAndroidBridge({}),
    async getLaunchState() {
      const value: AndroidLaunchState = { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length };
      return { ok: true, value };
    },
    async listLibrary() {
      return { ok: true, value: [...books] };
    },
    async getBookDetails(request) {
      const book = books.find((item) => item.id === request.bookId);
      if (!book) return { ok: false, error: { code: "NOT_FOUND", correlationId: "00000000-0000-4000-8000-000000000001" } };
      return { ok: true, value: book };
    },
    async openSession(request) {
      openSessionCalls.push(request);
      const book = books.find((item) => item.id === request.bookId);
      if (!book) return { ok: false, error: { code: "NOT_FOUND", correlationId: "00000000-0000-4000-8000-000000000002" } };
      if (book.availability !== "readable") {
        return { ok: false, error: { code: "SOURCE_UNREADABLE", correlationId: "00000000-0000-4000-8000-000000000003" } };
      }
      const value: AndroidOpenSessionResponse = {
        sessionId: "33333333-3333-4333-8333-333333333333",
        bookId: book.id,
        accessGeneration: book.accessGeneration,
        progress: book.progress,
        locator: null,
      };
      return { ok: true, value };
    },
    async closeSession(request) {
      closeSessionCalls.push(request);
      return { ok: true, value: { sessionId: request.sessionId, closed: true as const } };
    },
    async saveLocator(request) {
      return { ok: true, value: { saved: true as const, bookId: request.bookId, accessGeneration: 1 } };
    },
    async removeBook(request) {
      removeBookCalls.push(request);
      books = books.filter((item) => item.id !== request.bookId);
      return { ok: true, value: { removed: true as const, bookId: request.bookId } };
    },
    async getSettings() {
      const value: Settings = {
        mode: "continuous",
        pageLayout: "single",
        appearance: { theme: "dark", fontSize: 18, margin: 24, lineHeight: 1.5, paragraphSpacing: 1, fontFamily: "Liberation Sans Reader" },
      };
      return { ok: true, value };
    },
    async saveSettings(request) {
      return { ok: true, value: request };
    },
    async listFonts() {
      return { ok: true, value: [{ fontId: 'liberation-sans', familyName: 'Liberation Sans Reader', label: 'Liberation Sans', sourceKind: 'bundled', bundled: true, installed: true, installedAt: 100, license: { name: 'SIL Open Font License 1.1', url: 'https://github.com/liberationfonts/liberation-fonts/blob/main/LICENSE', copyright: 'Digitized data copyright (c) 2010 Google Corporation; Copyright (c) 2012 Red Hat, Inc. Reserved Font Name: Liberation.' } }] };
    },
    async downloadFont(request) {
      return { ok: true, value: { fontId: request.fontId, familyName: 'Atkinson Hyperlegible Reader', label: 'Atkinson Hyperlegible', sourceKind: 'downloaded', bundled: false, installed: true, installedAt: 200, license: { name: 'SIL Open Font License 1.1', url: 'https://github.com/google/fonts/blob/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/OFL.txt', copyright: 'Copyright 2020 Braille Institute of America, Inc.' } } };
    },
    async getFontData(request) {
      return { ok: true, value: { fontId: request.fontId, familyName: request.fontId === 'atkinson-hyperlegible' ? 'Atkinson Hyperlegible Reader' : 'Liberation Sans Reader', mime: 'font/ttf', dataBase64: 'dGVzdA==' } };
    },
    async getGuardStats() {
      return { ok: true, value: { blockedNavigations: 0, blockedResources: 0, blockedDownloads: 0 } };
    },
    async readSessionArchiveChunk(request) {
      if (overrides.readSessionArchiveChunk) return overrides.readSessionArchiveChunk(request);
      return { ok: true, value: { sessionId: request.sessionId, offset: request.offset, totalBytes: 0, eof: true, dataBase64: "" } };
    },
    async pickBooks() {
      return { ok: true, value: { cancelled: true, entryPoint: "picker" as const, items: [] } };
    },
    async consumePendingImports() {
      return { ok: true, value: { cancelled: false, entryPoint: "open_with" as const, items: [] } };
    },
    async resolveImportConflict() {
      return {
        ok: true,
        value: {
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
        },
      };
    },
    async recoverTemporaryGrant() {
      return { ok: true, value: { cancelled: true, item: null } };
    },
    async getBookCover(request) {
      return { ok: true, value: { bookId: request.bookId, dataUrl: null } };
    },
    async revalidateLibrary() {
      return { ok: true, value: { checkedCount: 0, updatedCount: 0, erasedCount: 0, books: [...books] } };
    },
    async prepareOpenBook(request) {
      const open = await base.openSession(request);
      if (!open.ok) {
        return {
          ok: true,
          value: {
            outcome: "error" as const,
            session: null,
            book: books.find((item) => item.id === request.bookId) ?? null,
            conflictItem: null,
            cloudOfflineHint: false,
            errorCode: open.error.code,
            message: `Couldn't open "${books.find((item) => item.id === request.bookId)?.title ?? "book"}" (${open.error.code}).`,
          },
        };
      }
      const book = books.find((item) => item.id === request.bookId) ?? null;
      return {
        ok: true,
        value: {
          outcome: "opened" as const,
          session: open.value,
          book,
          conflictItem: null,
          cloudOfflineHint: false,
          errorCode: null,
          message: "Opened.",
        },
      };
    },
    async relinkBook() {
      return { ok: true, value: { cancelled: true, item: null } };
    },
    async getAppUpdateStatus() {
      return { ok: true, value: { version: "0.1.3-alpha", state: "idle" as const } };
    },
    async checkAppUpdates() {
      return { ok: true, value: { version: "0.1.3-alpha", state: "current" as const } };
    },
    async installAppUpdate() {
      return { ok: true, value: { version: "0.1.3-alpha", state: "installing" as const } };
    },
  };

  return Object.assign(base, overrides);
}

async function flush() {
  await act(async () => {
    await Promise.resolve();
  });
}

async function renderApp(bridge: LeafAndroidBridge) {
  const container = document.createElement("div");
  document.body.appendChild(container);
  const root = createRoot(container);
  await act(async () => {
    root.render(React.createElement(LeafApp, { bridge, readerAdapterFactory: makeStubAdapterFactory() }));
  });
  // allow async bootstrap to settle
  await flush();
  await flush();
  await flush();
  await flush();
  return { container, root };
}

function text(node: Element | null | undefined): string {
  return (node?.textContent ?? "").replace(/\s+/g, " ").trim();
}

function getButtonByText(container: HTMLElement, label: string): HTMLButtonElement {
  const buttons = Array.from(container.querySelectorAll("button"));
  const found = buttons.find((btn) => text(btn) === label || btn.getAttribute("aria-label") === label);
  if (!found) throw new Error(`Button not found: ${label}`);
  return found as HTMLButtonElement;
}

function queryButtonByText(container: HTMLElement, label: string): HTMLButtonElement | null {
  const buttons = Array.from(container.querySelectorAll("button"));
  const found = buttons.find((btn) => text(btn) === label || btn.getAttribute("aria-label") === label);
  return (found as HTMLButtonElement) ?? null;
}

describe("Android shell (A07)", () => {
  let container: HTMLElement;
  let root: Root;

  beforeEach(() => {
    document.body.innerHTML = "";
  });

  afterEach(async () => {
    if (root) {
      await act(async () => {
        root.unmount();
      });
    }
    if (container?.parentNode) container.parentNode.removeChild(container);
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  it("cold launch opens unified Home with only Home and Settings navigation and no separate Library or Reader tabs", async () => {
    const bridge = makeBridge({ books: [] });
    ({ container, root } = await renderApp(bridge));

    const homeNav = container.querySelector('button[data-nav="home"]');
    expect(homeNav?.getAttribute("aria-current")).toBe("page");
    expect(text(container.querySelector(".page-title"))).toBe("Home");

    // Only Home and Settings exist in navigation (no separate Library or Reader pages)
    expect(container.querySelector('button[data-nav="library"]')).toBeNull();
    expect(container.querySelector('button[data-nav="reader"]')).toBeNull();
    expect(container.querySelector('button[data-nav="settings"]')).not.toBeNull();
    expect(container.querySelectorAll('.bottom-nav button[data-nav]').length).toBe(2);
    expect(container.querySelectorAll('.topbar-nav button[data-nav]').length).toBe(2);
    expect(container.querySelector('.side-rail')).toBeNull();

    // No sample/fixture books
    expect(container.querySelectorAll(".book-card").length).toBe(0);
    expect(container.textContent).not.toContain("Dune");
    expect(container.textContent).not.toContain("Sample");
  });

  it("empty shelf: Home hides Continue reading and Library filters and shows empty-shelf guidance + Add book", async () => {
    const bridge = makeBridge({ books: [] });
    ({ container, root } = await renderApp(bridge));

    expect(text(container.querySelector(".page-title"))).toBe("Home");
    expect(container.querySelector(".continue-card")).toBeNull();
    expect(container.textContent).toContain("A quiet place for your books");
    const addButtons = Array.from(container.querySelectorAll("button")).filter((btn) => text(btn).includes("Add book") || btn.getAttribute("aria-label") === "Add book");
    expect(addButtons.length).toBeGreaterThan(0);
  });

  it("1 in-progress book shows compact Continue reading banner and Library filters/grid together on Home", async () => {
    const book = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Dune", author: "Frank Herbert", progress: 0.42, lastOpenedAt: 2000 });
    const bridge = makeBridge({ books: [book] });
    ({ container, root } = await renderApp(bridge));

    // Unified Home shows both Continue reading and Library section together
    expect(text(container.querySelector(".page-title"))).toBe("Home");
    const hero = container.querySelector(".continue-card");
    expect(hero).not.toBeNull();
    expect(text(hero)).toContain("Dune");
    expect(text(hero)).toContain("42%");
    expect(queryButtonByText(container, "Continue")).not.toBeNull();
    expect(queryButtonByText(container, "View in library")).toBeNull();
    expect(container.textContent).toContain("Library");

    // Library filter chips live on Home right below Continue reading
    const chips = Array.from(container.querySelectorAll(".chip"));
    const chipText = (label: string) => text(chips.find((c) => text(c).startsWith(label)));
    expect(chipText("All")).toMatch(/All\s*1/);
    expect(chipText("Reading")).toMatch(/Reading\s*1/);
    expect(chipText("To read")).toMatch(/To read\s*0/);
    expect(chipText("Finished")).toMatch(/Finished\s*0/);
  });

  it("1 not-in-progress book hides Continue reading banner and still shows Library section on Home", async () => {
    const book = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Dune", progress: 0, lastOpenedAt: 2000 });
    const bridge = makeBridge({ books: [book] });
    ({ container, root } = await renderApp(bridge));

    expect(container.querySelector(".continue-card")).toBeNull();
    expect(container.textContent).toContain("Library");
    expect(container.textContent).toContain("Dune");

    // Finished case
    if (root) await act(async () => { root.unmount(); });
    container.remove();
    const finishedBook = makeBook({ id: "22222222-2222-4222-8222-222222222222", title: "Finished Book", progress: 1, lastOpenedAt: 3000 });
    const bridge2 = makeBridge({ books: [finishedBook] });
    ({ container, root } = await renderApp(bridge2));
    expect(container.querySelector(".continue-card")).toBeNull();
    expect(container.textContent).toContain("Library");
    expect(container.textContent).toContain("Finished Book");
  });

  it("multi-book filters, ordering, counts, and empty-filter state work", async () => {
    const books: AndroidLibraryBook[] = [
      makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Alpha Reading", author: "A", progress: 0.004, lastOpenedAt: 100 }),
      makeBook({ id: "22222222-2222-4222-8222-222222222222", title: "Beta To Read", author: "B", progress: 0, lastOpenedAt: 300 }),
      makeBook({ id: "33333333-3333-4333-8333-333333333333", title: "Gamma Finished", author: "C", progress: 1, lastOpenedAt: 200 }),
      makeBook({ id: "44444444-4444-4444-8444-444444444444", title: "Delta Reading High", author: "D", progress: 0.996, lastOpenedAt: 400 }),
      makeBook({ id: "55555555-5555-4555-8555-555555555555", title: "Epsilon To Read Old", author: "E", progress: 0, lastOpenedAt: 50 }),
    ];
    const bridge = makeBridge({ books });
    ({ container, root } = await renderApp(bridge));

    // Counts
    const chips = Array.from(container.querySelectorAll(".chip"));
    const chip = (label: string) => chips.find((c) => text(c).startsWith(label)) as HTMLButtonElement;
    expect(text(chip("All"))).toMatch(/All\s*5/);
    expect(text(chip("Reading"))).toMatch(/Reading\s*2/);
    expect(text(chip("To read"))).toMatch(/To read\s*2/);
    expect(text(chip("Finished"))).toMatch(/Finished\s*1/);

    // Default all ordering by most-recently-opened
    const titles = () => Array.from(container.querySelectorAll(".book-card .book-title")).map((n) => text(n));
    expect(titles()).toEqual(["Delta Reading High", "Beta To Read", "Gamma Finished", "Alpha Reading", "Epsilon To Read Old"]);

    // Reading filter shows edge progress values with correct percentages
    await act(async () => { chip("Reading").click(); });
    expect(titles()).toEqual(["Delta Reading High", "Alpha Reading"]);
    // edge display: 0.004 -> 1%, 0.996 -> 99%
    expect(container.textContent).toContain("1%");
    expect(container.textContent).toContain("99%");
    expect(container.textContent).not.toContain("0%");
    expect(container.textContent).not.toContain("100%");

    // Finished filter
    await act(async () => { chip("Finished").click(); });
    expect(titles()).toEqual(["Gamma Finished"]);

    // To read filter
    await act(async () => { chip("To read").click(); });
    expect(titles()).toEqual(["Beta To Read", "Epsilon To Read Old"]);

    // Empty filter state distinct from empty shelf
    // Make a dataset with no finished books? easier create a new render: use to_read-only set then filter finished.
    if (root) await act(async () => { root.unmount(); });
    container.remove();
    const onlyToRead = [makeBook({ id: "66666666-6666-4666-8666-666666666666", title: "Only To Read", progress: 0, lastOpenedAt: 10 })];
    const bridge2 = makeBridge({ books: onlyToRead });
    ({ container, root } = await renderApp(bridge2));
    const chips2 = Array.from(container.querySelectorAll(".chip"));
    const chip2 = (label: string) => chips2.find((c) => text(c).startsWith(label)) as HTMLButtonElement;
    await act(async () => { chip2("Finished").click(); });
    expect(container.textContent).toContain("No books in Finished");
    expect(container.textContent).not.toContain("No books in Leaf yet");
    const showAll = queryButtonByText(container, "Show all books");
    expect(showAll).not.toBeNull();
    await act(async () => { showAll!.click(); });
    expect(container.textContent).toContain("Only To Read");
    expect(text(chip2("All")).includes("All")).toBe(true);
  });

  it("card tap opens book, separate 48dp actions button opens details, availability messaging shown, and remove flow works", async () => {
    const books: AndroidLibraryBook[] = [
      makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Readable Book", author: "Author A", progress: 0.2, lastOpenedAt: 200, availability: "readable" }),
      makeBook({ id: "22222222-2222-4222-8222-222222222222", title: "Lost Book", author: "Author B", progress: 0.5, lastOpenedAt: 300, availability: "permission_lost" }),
      makeBook({ id: "33333333-3333-4333-8333-333333333333", title: "Relink Book", author: "Author C", progress: 0.1, lastOpenedAt: 100, availability: "restored_needs_relink" }),
    ];
    const bridge = makeBridge({ books });
    ({ container, root } = await renderApp(bridge));

    // Separate actions button is a sibling, not nested inside the open button
    const lostCard = Array.from(container.querySelectorAll(".book-card")).find((card) => text(card).includes("Lost Book")) as HTMLElement;
    expect(lostCard).toBeTruthy();
    const openBtn = lostCard.querySelector(".book-card-open") as HTMLButtonElement;
    const moreBtn = lostCard.querySelector(".book-more-btn") as HTMLButtonElement;
    expect(openBtn).toBeTruthy();
    expect(moreBtn).toBeTruthy();
    expect(openBtn.contains(moreBtn)).toBe(false); // sibling, not nested
    expect(moreBtn.getAttribute("aria-label")).toBe("More actions for Lost Book");

    // Open details sheet for permission_lost
    await act(async () => { moreBtn.click(); });
    expect(container.querySelector('[role="dialog"]')).not.toBeNull();
    expect(container.textContent).toContain("Book details & actions");
    expect(container.textContent).toContain("Permission needed");
    expect(container.textContent).toContain("original EPUB stays untouched");
    const openInReader = getButtonByText(container, "Open in Reader") as HTMLButtonElement;
    expect(openInReader.disabled).toBe(true);

    // Close details
    await act(async () => { getButtonByText(container, "Close dialog").click(); });
    expect(container.querySelector('[role="dialog"]')).toBeNull();

    // Relink availability messaging
    const relinkCard = Array.from(container.querySelectorAll(".book-card")).find((card) => text(card).includes("Relink Book")) as HTMLElement;
    const relinkMore = relinkCard.querySelector(".book-more-btn") as HTMLButtonElement;
    await act(async () => { relinkMore.click(); });
    expect(container.textContent).toContain("Needs relink");
    expect(container.textContent).toContain("linked again");
    await act(async () => { getButtonByText(container, "Close dialog").click(); });

    // Remove flow on readable book
    const readableCard = Array.from(container.querySelectorAll(".book-card")).find((card) => text(card).includes("Readable Book")) as HTMLElement;
    const readableMore = readableCard.querySelector(".book-more-btn") as HTMLButtonElement;
    await act(async () => { readableMore.click(); });
    expect(container.textContent).toContain("Book details & actions");
    await act(async () => { getButtonByText(container, "Remove from Leaf").click(); });
    // confirmation dialog replaces details dialog (strictly one aria-modal dialog at a time)
    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Remove from Leaf?");
    expect(container.textContent).toContain("original EPUB file stays untouched");
    await act(async () => {
      getButtonByText(container, "Remove from Leaf").click();
    });
    await act(async () => { await Promise.resolve(); });
    expect(bridge.removeBookCalls).toEqual([{ bookId: "11111111-1111-4111-8111-111111111111", confirmed: true }]);
    expect(container.textContent).not.toContain("Readable Book");
    // Focus moves onto a connected element inside the app (never dropped to document.body)
    expect(document.activeElement).not.toBe(document.body);
    expect(container.contains(document.activeElement)).toBe(true);

    // Card tap opens book (openSession)
    const lostCard2 = Array.from(container.querySelectorAll(".book-card")).find((card) => text(card).includes("Lost Book")) as HTMLElement;
    const openLost = lostCard2.querySelector(".book-card-open") as HTMLButtonElement;
    // lost is permission_lost, openSession will fail; but call should happen
    await act(async () => { openLost.click(); });
    await act(async () => { await Promise.resolve(); });
    expect(bridge.openSessionCalls.some((c) => c.bookId === "22222222-2222-4222-8222-222222222222")).toBe(true);
    // failure stays on Home and surfaces inline error (no dead Reader page)
    expect(container.textContent).toContain("Couldn't open");
    expect(text(container.querySelector(".page-title"))).toBe("Home");
  });
  it("focus management and Android Back: Escape closes details and restores focus; __leafHandleBack unwinds overlays/reader/navigation", async () => {
    const books: AndroidLibraryBook[] = [
      makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Home Book", author: "A", progress: 0.3, lastOpenedAt: 500 }),
    ];
    const bridge = makeBridge({ books });
    ({ container, root } = await renderApp(bridge));

    expect(text(container.querySelector(".page-title"))).toBe("Home");

    // Open details from home card
    const moreBtn = container.querySelector(".book-more-btn") as HTMLButtonElement;
    moreBtn.focus();
    await act(async () => { moreBtn.click(); });
    expect(container.querySelector('[role="dialog"]')).not.toBeNull();

    // Escape closes details and restores focus to trigger
    await act(async () => {
      const dialog = container.querySelector('[role="dialog"]') as HTMLElement;
      dialog.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
    });
    await act(async () => { await Promise.resolve(); });
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    expect(document.activeElement).toBe(moreBtn);

    // Open details again, then open confirm dialog
    await act(async () => { moreBtn.click(); });
    expect(container.textContent).toContain("Book details & actions");
    await act(async () => { getButtonByText(container, "Remove from Leaf").click(); });
    expect(container.textContent).toContain("Remove from Leaf?");

    // __leafHandleBack unwinds confirmation dialog
    const back1 = (window as unknown as { __leafHandleBack?: () => boolean }).__leafHandleBack;
    expect(typeof back1).toBe("function");
    let handled = false;
    await act(async () => { handled = back1!(); });
    expect(handled).toBe(true);
    expect(container.textContent).not.toContain("Remove from Leaf?");
    expect(container.textContent).toContain("Book details & actions");

    // __leafHandleBack unwinds details sheet
    let handled2 = false;
    await act(async () => { handled2 = (window as unknown as { __leafHandleBack: () => boolean }).__leafHandleBack(); });
    expect(handled2).toBe(true);
    expect(container.querySelector('[role="dialog"]')).toBeNull();

    // Open book to Reader from Home
    const openBtn = container.querySelector(".book-card-open") as HTMLButtonElement;
    await act(async () => { openBtn.click(); });
    await act(async () => { await Promise.resolve(); });
    expect(container.querySelector('[data-reader-active="true"]')).not.toBeNull();
    expect(container.querySelector('.topbar-nav')).toBeNull();

    // Back from Reader returns directly to Home
    let handled3 = false;
    await act(async () => { handled3 = (window as unknown as { __leafHandleBack: () => boolean }).__leafHandleBack(); });
    expect(handled3).toBe(true);
    expect(text(container.querySelector(".page-title"))).toBe("Home");

    // At root Home, returns false
    let handled4 = true;
    await act(async () => { handled4 = (window as unknown as { __leafHandleBack: () => boolean }).__leafHandleBack(); });
    expect(handled4).toBe(false);

    // Settings -> back to Home
    await act(async () => { (container.querySelector('button[data-nav="settings"]') as HTMLButtonElement).click(); });
    expect(text(container.querySelector(".page-title"))).toBe("Settings");
    let handled5 = false;
    await act(async () => { handled5 = (window as unknown as { __leafHandleBack: () => boolean }).__leafHandleBack(); });
    expect(handled5).toBe(true);
    expect(text(container.querySelector(".page-title"))).toBe("Home");
  });

  it("ModalShell traps Tab/Shift+Tab focus and Add a book restores focus to its trigger on close", async () => {
    const bridge = makeBridge({ books: [] });
    ({ container, root } = await renderApp(bridge));

    const emptyAddBtn = Array.from(container.querySelectorAll(".empty-shelf-card button")).find((b) => text(b).includes("Add book")) as HTMLButtonElement;
    expect(emptyAddBtn).toBeTruthy();
    emptyAddBtn.focus();
    await act(async () => { emptyAddBtn.click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    // A08: Add book now invokes the picker directly (no placeholder dialog). Focus remains on the trigger.
    expect(bridge.openSessionCalls.length).toBe(0);
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    expect(document.activeElement).toBe(emptyAddBtn);

    // Focus trap coverage: open a details dialog from a book card.
    if (root) await act(async () => { root.unmount(); });
    container.remove();
    const books = [makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Focus Book", author: "Author A", progress: 0.1, lastOpenedAt: 100 })];
    const bridge2 = makeBridge({ books });
    ({ container, root } = await renderApp(bridge2));
    const moreBtn = container.querySelector(".book-more-btn") as HTMLButtonElement;
    expect(moreBtn).toBeTruthy();
    moreBtn.focus();
    await act(async () => { moreBtn.click(); });
    const dialog = container.querySelector('[role="dialog"]') as HTMLElement;
    expect(dialog).not.toBeNull();
    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);

    const focusable = Array.from(dialog.querySelectorAll<HTMLElement>("button:not([disabled])"));
    expect(focusable.length).toBeGreaterThanOrEqual(2);
    const first = focusable[0]!;
    const last = focusable[focusable.length - 1]!;

    // Tab on last wraps to first
    last.focus();
    await act(async () => {
      dialog.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", bubbles: true, cancelable: true }));
    });
    expect(document.activeElement).toBe(first);

    // Shift+Tab on first wraps to last
    first.focus();
    await act(async () => {
      dialog.dispatchEvent(new KeyboardEvent("keydown", { key: "Tab", shiftKey: true, bubbles: true, cancelable: true }));
    });
    expect(document.activeElement).toBe(last);

    // Escape closes dialog and restores focus to triggering button
    await act(async () => {
      dialog.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true, cancelable: true }));
    });
    await act(async () => { await Promise.resolve(); });
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    expect(document.activeElement).toBe(moreBtn);
  });

  it("responsive CSS contract: tokens, tablet rail/nav/fab rules, 5-col wide grid, title clamp, 48px menu target", () => {
    const cssPath = path.resolve(process.cwd(), "android/leaf-app/web/styles.css");
    const css = fs.readFileSync(cssPath, "utf8");

    // Tokens
    for (const token of [
      "--bg: #181b1a",
      "--side: #141716",
      "--panel: #1f2321",
      "--panel-2: #242927",
      "--hover: #292f2b",
      "--line: #303632",
      "--line-soft: #3a413c",
      "--text: #edf0e9",
      "--muted: #a0aaa1",
      "--muted-2: #89948a",
      "--sage: #bfd3ab",
      "--sage-soft: #2a3329",
      "--ink: #1c291b",
      "--danger: #e7a798",
    ]) {
      expect(css).toContain(token);
    }

    // >=760px tablet rules: full-width single column with topbar segmented nav (no wasted left sidebar)
    expect(css).toMatch(/@media\s*\(min-width:\s*760px\)\s*\{[\s\S]*?\.topbar-nav\s*\{[\s\S]*?display:\s*inline-flex;[\s\S]*?\}[\s\S]*?\.bottom-nav\s*\{[\s\S]*?display:\s*none;[\s\S]*?\}[\s\S]*?\.fab-add\s*\{[\s\S]*?display:\s*none;[\s\S]*?\}/);
    expect(css).not.toContain(".side-rail");
    expect(css).toMatch(/@media\s*\(min-width:\s*760px\)\s*\{[\s\S]*?\.app-shell\s*\{[\s\S]*?grid-template-columns:\s*1fr;/);

    // >=1120px wide 5-column grid and 2-column phone bottom nav
    expect(css).toMatch(/@media\s*\(min-width:\s*1120px\)\s*\{[\s\S]*?\.book-grid\s*\{[\s\S]*?grid-template-columns:\s*repeat\(5,\s*minmax\(0,\s*1fr\)\);[\s\S]*?\}/);
    expect(css).toMatch(/\.bottom-nav\s*\{[\s\S]*?grid-template-columns:\s*repeat\(2,\s*1fr\);[\s\S]*?\}/);

    // 15px 2-line title
    expect(css).toMatch(/\.book-title\s*\{[\s\S]*?font-size:\s*15px;[\s\S]*?-webkit-line-clamp:\s*2;[\s\S]*?\}/);

    // 48px menu target
    expect(css).toMatch(/\.book-more-btn\s*\{[\s\S]*?min-width:\s*48px;[\s\S]*?min-height:\s*48px;[\s\S]*?\}/);

    // Safe-area top inset and symmetric topbar vertical spacing
    expect(css).toContain("--safe-top: max(env(safe-area-inset-top, 0px), var(--safe-area-inset-top, 0px))");
    expect(css).toMatch(/\.topbar\s*\{[\s\S]*?padding-top:\s*calc\(18px \+ var\(--safe-top\)\);[\s\S]*?padding-bottom:\s*18px;[\s\S]*?\}/);
  });
});


describe("Android shell (A08)", () => {
  let container: HTMLElement;
  let root: Root;

  beforeEach(() => {
    document.body.innerHTML = "";
  });

  afterEach(async () => {
    if (root) {
      await act(async () => {
        root.unmount();
      });
    }
    if (container?.parentNode) container.parentNode.removeChild(container);
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  it("Add book invokes pickBooks, handles mixed batch with summary/errors, refreshes library, and shows extracted cover image", async () => {
    const books: AndroidLibraryBook[] = [];
    const added1 = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Imported One", author: "Author A", hasCover: true, lastOpenedAt: 100 });
    const added2 = makeBook({ id: "22222222-2222-4222-8222-222222222222", title: "Imported Two", author: "Author B", hasCover: false, lastOpenedAt: 200 });
    const dup = makeBook({ id: "33333333-3333-4333-8333-333333333333", title: "Already There", author: "Author C", hasCover: false, lastOpenedAt: 50 });
    const pickBooks = vi.fn(async () => {
      books.push(added1, added2, dup);
      const value: AndroidImportBatchResponse = {
        cancelled: false,
        entryPoint: "picker",
        items: [
          { outcome: "imported", book: added1, shouldOpenReader: false, pendingToken: null, existingBookId: null, existingTitle: null, candidateTitle: "Imported One", canAddSeparately: false, locatorReset: false, errorCode: null, message: "Imported." },
          { outcome: "imported", book: added2, shouldOpenReader: false, pendingToken: null, existingBookId: null, existingTitle: null, candidateTitle: "Imported Two", canAddSeparately: false, locatorReset: false, errorCode: null, message: "Imported." },
          { outcome: "duplicate_preserved", book: dup, shouldOpenReader: false, pendingToken: null, existingBookId: dup.id, existingTitle: dup.title, candidateTitle: dup.title, canAddSeparately: false, locatorReset: false, errorCode: null, message: "Already in library." },
          { outcome: "error", book: null, shouldOpenReader: false, pendingToken: null, existingBookId: null, existingTitle: null, candidateTitle: "Broken Book", canAddSeparately: false, locatorReset: false, errorCode: "UNSUPPORTED_EPUB", message: "Unsupported." },
          { outcome: "error", book: null, shouldOpenReader: false, pendingToken: null, existingBookId: null, existingTitle: null, candidateTitle: "Big Book", canAddSeparately: false, locatorReset: false, errorCode: "QUOTA_EXCEEDED", message: "Too big." },
        ],
      };
      return { ok: true as const, value };
    });
    const getBookCover = vi.fn(async (request: { bookId: string }) => ({
      ok: true as const,
      value: { bookId: request.bookId, dataUrl: request.bookId === added1.id ? "data:image/png;base64,AAAA" : null },
    }));
    const bridge = makeBridge({
      books,
      pickBooks,
      getBookCover,
      listLibrary: async () => ({ ok: true, value: [...books] }),
      getLaunchState: async () => ({ ok: true, value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length } }),
    });

    ({ container, root } = await renderApp(bridge));

    const addBtn = getButtonByText(container, "Add book");
    await act(async () => { addBtn.click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(pickBooks).toHaveBeenCalledTimes(1);
    expect(container.textContent).toContain("Added 2 books");
    expect(container.textContent).toContain("1 already in your library");
    expect(container.textContent).toContain("2 could not be added");
    expect(container.textContent).toContain("isn't a supported EPUB");
    expect(container.textContent).toContain("local storage is full");
    expect(container.textContent).not.toContain("content://");
    expect(container.textContent).not.toContain("/storage/");

    // library refreshed and cover image rendered
    expect(container.textContent).toContain("Imported One");
    const imgs = Array.from(container.querySelectorAll("img.book-cover-img")) as HTMLImageElement[];
    expect(imgs.some((img) => img.getAttribute("src") === "data:image/png;base64,AAAA")).toBe(true);

    // dismiss banner
    const dismiss = getButtonByText(container, "Dismiss");
    await act(async () => { dismiss.click(); });
    expect(container.querySelector(".import-banner")).toBeNull();
  });

  it("package-ID conflict shows Replace/Add separately/Cancel, replace resets locator, and add separately works", async () => {
    const existing = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Existing Book", author: "Author A", progress: 0.6, lastOpenedAt: 100 });
    const books: AndroidLibraryBook[] = [existing];
    const resolveCalls: Array<{ pendingToken: string; action: string }> = [];
    const replacement = { ...existing, accessGeneration: 2, progress: 0, hasCover: false, lastOpenedAt: 200 };

    const pickBooks = vi.fn(async () => ({
      ok: true as const,
      value: {
        cancelled: false,
        entryPoint: "picker" as const,
        items: [
          {
            outcome: "needs_package_conflict_choice" as const,
            book: null,
            shouldOpenReader: false,
            pendingToken: "44444444-4444-4444-8444-444444444444",
            existingBookId: existing.id,
            existingTitle: existing.title,
            candidateTitle: "Incoming Book",
            canAddSeparately: true,
            locatorReset: false,
            errorCode: null,
            message: "Conflict.",
          },
        ],
      },
    }));

    const resolveImportConflict = vi.fn(async (request: { pendingToken: string; action: "replace" | "add_separately" | "cancel" }) => {
      resolveCalls.push(request);
      if (request.action === "replace") {
        books.splice(0, books.length, replacement);
        return {
          ok: true as const,
          value: {
            outcome: "imported" as const,
            book: replacement,
            shouldOpenReader: false,
            pendingToken: null,
            existingBookId: existing.id,
            existingTitle: existing.title,
            candidateTitle: "Incoming Book",
            canAddSeparately: false,
            locatorReset: true,
            errorCode: null,
            message: "Replaced.",
          },
        };
      }
      if (request.action === "add_separately") {
        const added = makeBook({ id: "55555555-5555-4555-8555-555555555555", title: "Incoming Book", author: "Author A", progress: 0, lastOpenedAt: 300 });
        books.push(added);
        return {
          ok: true as const,
          value: {
            outcome: "imported" as const,
            book: added,
            shouldOpenReader: false,
            pendingToken: null,
            existingBookId: existing.id,
            existingTitle: existing.title,
            candidateTitle: "Incoming Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Added separately.",
          },
        };
      }
      return {
        ok: true as const,
        value: {
          outcome: "cancelled" as const,
          book: null,
          shouldOpenReader: false,
          pendingToken: null,
          existingBookId: existing.id,
          existingTitle: existing.title,
          candidateTitle: "Incoming Book",
          canAddSeparately: false,
          locatorReset: false,
          errorCode: null,
          message: "Cancelled.",
        },
      };
    });

    const bridge = makeBridge({
      books,
      pickBooks,
      resolveImportConflict,
      listLibrary: async () => ({ ok: true, value: [...books] }),
      getLaunchState: async () => ({ ok: true, value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length } }),
    });
    ({ container, root } = await renderApp(bridge));

    // trigger import
    await act(async () => { getButtonByText(container, "Add book").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    // one dialog, three choices
    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Different file, same book");
    expect(queryButtonByText(container, "Replace")).not.toBeNull();
    expect(queryButtonByText(container, "Add separately")).not.toBeNull();
    expect(queryButtonByText(container, "Cancel")).not.toBeNull();

    // Replace
    await act(async () => { getButtonByText(container, "Replace").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(resolveCalls[0]).toEqual({ pendingToken: "44444444-4444-4444-8444-444444444444", action: "replace" });
    expect(container.textContent).toContain("Reading position was reset to the beginning");
    expect(container.querySelector('[role="dialog"]')).toBeNull();

    // Now test add separately flow
    if (root) await act(async () => { root.unmount(); });
    container.remove();
    const books2: AndroidLibraryBook[] = [makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Existing Book", author: "Author A", progress: 0.2, lastOpenedAt: 100 })];
    const resolveCalls2: Array<{ pendingToken: string; action: string }> = [];
    const bridge2 = makeBridge({
      books: books2,
      pickBooks: vi.fn(async () => ({
        ok: true as const,
        value: {
          cancelled: false,
          entryPoint: "picker" as const,
          items: [{
            outcome: "needs_package_conflict_choice" as const,
            book: null,
            shouldOpenReader: false,
            pendingToken: "55555555-5555-4555-8555-555555555555",
            existingBookId: books2[0].id,
            existingTitle: "Existing Book",
            candidateTitle: "Incoming Book",
            canAddSeparately: true,
            locatorReset: false,
            errorCode: null,
            message: "Conflict.",
          }],
        },
      })),
      resolveImportConflict: vi.fn(async (request: { pendingToken: string; action: "replace" | "add_separately" | "cancel" }) => {
        resolveCalls2.push(request);
        const added = makeBook({ id: "66666666-6666-4666-8666-666666666666", title: "Incoming Book", author: "Author A", progress: 0, lastOpenedAt: 300 });
        books2.push(added);
        return { ok: true as const, value: { outcome: "imported" as const, book: added, shouldOpenReader: false, pendingToken: null, existingBookId: books2[0].id, existingTitle: "Existing Book", candidateTitle: "Incoming Book", canAddSeparately: false, locatorReset: false, errorCode: null, message: "Added separately." } };
      }),
      listLibrary: async () => ({ ok: true, value: [...books2] }),
      getLaunchState: async () => ({ ok: true, value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books2.length } }),
    });
    ({ container, root } = await renderApp(bridge2));
    await act(async () => { getButtonByText(container, "Add book").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(queryButtonByText(container, "Add separately")).not.toBeNull();
    await act(async () => { getButtonByText(container, "Add separately").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(resolveCalls2[0]).toEqual({ pendingToken: "55555555-5555-4555-8555-555555555555", action: "add_separately" });
    expect(container.textContent).toContain("Incoming Book");
  });

  it("same-URI changed-bytes conflict hides Add separately and offers only Replace and Cancel", async () => {
    const existing = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Existing Book", author: "Author A", progress: 0.2, lastOpenedAt: 100 });
    const books: AndroidLibraryBook[] = [existing];
    const resolveImportConflict = vi.fn(async (request: { pendingToken: string; action: "replace" | "add_separately" | "cancel" }) => ({
      ok: true as const,
      value: {
        outcome: "cancelled" as const,
        book: null,
        shouldOpenReader: false,
        pendingToken: null,
        existingBookId: existing.id,
        existingTitle: existing.title,
        candidateTitle: "Existing Book",
        canAddSeparately: false,
        locatorReset: false,
        errorCode: null,
        message: "Cancelled.",
      },
    }));
    const bridge = makeBridge({
      books,
      pickBooks: vi.fn(async () => ({
        ok: true as const,
        value: {
          cancelled: false,
          entryPoint: "picker" as const,
          items: [{
            outcome: "needs_replacement_confirmation" as const,
            book: null,
            shouldOpenReader: false,
            pendingToken: "77777777-7777-4777-8777-777777777777",
            existingBookId: existing.id,
            existingTitle: existing.title,
            candidateTitle: "Existing Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Needs confirmation.",
          }],
        },
      })),
      resolveImportConflict,
    });

    ({ container, root } = await renderApp(bridge));
    await act(async () => { getButtonByText(container, "Add book").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Replace this book?");
    expect(queryButtonByText(container, "Replace")).not.toBeNull();
    expect(queryButtonByText(container, "Cancel")).not.toBeNull();
    expect(queryButtonByText(container, "Add separately")).toBeNull();

    await act(async () => { getButtonByText(container, "Cancel").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(resolveImportConflict).toHaveBeenCalledWith({ pendingToken: "77777777-7777-4777-8777-777777777777", action: "cancel" });
    expect(container.querySelector('[role="dialog"]')).toBeNull();
  });

  it("OPEN_WITH opens Reader when shouldOpenReader is true; SHARE_TO_LEAF stays in Library with confirmation banner", async () => {
    const openWithBook = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Opened Book", author: "Author A", progress: 0, lastOpenedAt: 100 });
    const sharedBook = makeBook({ id: "22222222-2222-4222-8222-222222222222", title: "Shared Book", author: "Author B", progress: 0, lastOpenedAt: 200 });

    // OPEN_WITH case
    const books1: AndroidLibraryBook[] = [openWithBook];
    const bridge1 = makeBridge({
      books: books1,
      consumePendingImports: vi.fn(async () => ({
        ok: true as const,
        value: {
          cancelled: false,
          entryPoint: "open_with" as const,
          items: [{
            outcome: "imported" as const,
            book: openWithBook,
            shouldOpenReader: true,
            pendingToken: null,
            existingBookId: null,
            existingTitle: null,
            candidateTitle: "Opened Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Imported.",
          }],
        },
      })),
    });
    ({ container, root } = await renderApp(bridge1));
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(container.querySelector('[data-reader-active="true"]')).not.toBeNull();
    expect(container.textContent).toContain("Opened Book");
    expect(container.querySelector('.topbar-nav')).toBeNull();
    expect(container.querySelector('.bottom-nav')).toBeNull();

    // SHARE_TO_LEAF case
    if (root) await act(async () => { root.unmount(); });
    container.remove();
    const books2: AndroidLibraryBook[] = [sharedBook];
    const bridge2 = makeBridge({
      books: books2,
      consumePendingImports: vi.fn(async () => ({
        ok: true as const,
        value: {
          cancelled: false,
          entryPoint: "share_to_leaf" as const,
          items: [{
            outcome: "imported" as const,
            book: sharedBook,
            shouldOpenReader: false,
            pendingToken: null,
            existingBookId: null,
            existingTitle: null,
            candidateTitle: "Shared Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Imported.",
          }],
        },
      })),
    });
    ({ container, root } = await renderApp(bridge2));
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(text(container.querySelector(".page-title"))).toBe("Home");
    expect(container.querySelector(".import-banner")).not.toBeNull();
    expect(container.textContent).toContain("Shared to Leaf");
  });

  it("temporary-grant recovery shows recovery modal, handles SOURCE_CHANGED, and succeeds on matching pick", async () => {
    const books: AndroidLibraryBook[] = [];
    const recoveredBook = makeBook({ id: "88888888-8888-4888-8888-888888888888", title: "Recovered Book", author: "Author R", progress: 0, lastOpenedAt: 500 });
    let recoverCalls = 0;
    const recoverTemporaryGrant = vi.fn(async (request: { pendingToken: string }) => {
      recoverCalls += 1;
      if (recoverCalls === 1) {
        const value: AndroidRecoverTemporaryGrantResponse = {
          cancelled: false,
          item: {
            outcome: "error",
            book: null,
            shouldOpenReader: false,
            pendingToken: request.pendingToken,
            existingBookId: null,
            existingTitle: null,
            candidateTitle: "Recovered Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: "SOURCE_CHANGED",
            message: "Wrong file.",
          },
        };
        return { ok: true as const, value };
      }
      books.push(recoveredBook);
      const value: AndroidRecoverTemporaryGrantResponse = {
        cancelled: false,
        item: {
          outcome: "imported",
          book: recoveredBook,
          shouldOpenReader: false,
          pendingToken: null,
          existingBookId: null,
          existingTitle: null,
          candidateTitle: "Recovered Book",
          canAddSeparately: false,
          locatorReset: false,
          errorCode: null,
          message: "Imported.",
        },
      };
      return { ok: true as const, value };
    });

    const bridge = makeBridge({
      books,
      pickBooks: vi.fn(async () => ({
        ok: true as const,
        value: {
          cancelled: false,
          entryPoint: "picker" as const,
          items: [{
            outcome: "needs_persistent_pick" as const,
            book: null,
            shouldOpenReader: false,
            pendingToken: "99999999-9999-4999-8999-999999999999",
            existingBookId: null,
            existingTitle: null,
            candidateTitle: "Recovered Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Needs persistent pick.",
          }],
        },
      })),
      recoverTemporaryGrant,
      listLibrary: async () => ({ ok: true, value: [...books] }),
      getLaunchState: async () => ({ ok: true, value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length } }),
    });

    ({ container, root } = await renderApp(bridge));
    await act(async () => { getButtonByText(container, "Add book").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Choose the saved file");
    expect(container.textContent).toContain("Recovered Book");

    // wrong file
    await act(async () => { getButtonByText(container, "Choose saved original").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(recoverTemporaryGrant).toHaveBeenCalledWith({ pendingToken: "99999999-9999-4999-8999-999999999999" });
    expect(container.textContent).toContain("doesn't match the book Leaf was asked to keep");
    expect(container.querySelector('[role="dialog"]')).not.toBeNull(); // still open
    expect(container.textContent).not.toContain("Recovered Book is ready"); // not added

    // success
    await act(async () => { getButtonByText(container, "Choose saved original").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    expect(container.textContent).toContain("Recovered Book");
    expect(container.querySelectorAll(".book-card").length).toBe(1);
  });
});

describe("Android shell (A09)", () => {
  let container: HTMLElement;
  let root: Root;

  beforeEach(() => {
    document.body.innerHTML = "";
  });

  afterEach(async () => {
    if (root) {
      await act(async () => {
        root.unmount();
      });
    }
    if (container?.parentNode) container.parentNode.removeChild(container);
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  it("event-driven revalidation fires on mount, foreground visibilitychange, and switching into Home/Library (no polling timers)", async () => {
    const setIntervalSpy = vi.spyOn(window, "setInterval");
    const books: AndroidLibraryBook[] = [
      makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Dune", author: "Frank Herbert", progress: 0.2, availability: "readable", lastOpenedAt: 100 }),
    ];
    let revalidateCalls = 0;
    const revalidateLibrary = vi.fn(async () => {
      revalidateCalls += 1;
      // After first mount call, simulate availability change then erasure.
      if (revalidateCalls === 2) {
        books[0] = { ...books[0], availability: "temporarily_unavailable" };
        return { ok: true as const, value: { checkedCount: 1, updatedCount: 1, erasedCount: 0, books: [...books] } };
      }
      if (revalidateCalls === 3) {
        books.splice(0, books.length);
        return { ok: true as const, value: { checkedCount: 1, updatedCount: 0, erasedCount: 1, books: [] } };
      }
      return { ok: true as const, value: { checkedCount: 1, updatedCount: 0, erasedCount: 0, books: [...books] } };
    });
    const bridge = makeBridge({
      books,
      revalidateLibrary,
      listLibrary: async () => ({ ok: true, value: [...books] }),
      getLaunchState: async () => ({ ok: true, value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: books.length } }),
    });

    ({ container, root } = await renderApp(bridge));

    // mount trigger (after refreshAll + consumePendingImports)
    expect(revalidateLibrary).toHaveBeenCalledTimes(1);

    // Foreground visibilitychange triggers revalidate and updates card status
    await act(async () => {
      document.dispatchEvent(new Event("visibilitychange"));
    });
    await act(async () => { await Promise.resolve(); });
    expect(revalidateLibrary.mock.calls.length).toBeGreaterThanOrEqual(2);
    expect(container.textContent).toContain("Temporarily unavailable");

    // Switch to settings (no revalidate) then back to Home (triggers revalidate) -> erasure notice
    const callsBefore = revalidateLibrary.mock.calls.length;
    await act(async () => { (container.querySelector('button[data-nav="settings"]') as HTMLButtonElement).click(); });
    expect(revalidateLibrary.mock.calls.length).toBe(callsBefore);
    await act(async () => { (container.querySelector('button[data-nav="home"]') as HTMLButtonElement).click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(revalidateLibrary.mock.calls.length).toBeGreaterThan(callsBefore);
    expect(container.textContent).toContain("Removed 1 book whose original file was deleted.");

    // Clicking already-active Home tab does not spam calls
    const callsAfterHome = revalidateLibrary.mock.calls.length;
    await act(async () => { (container.querySelector('button[data-nav="home"]') as HTMLButtonElement).click(); });
    expect(revalidateLibrary.mock.calls.length).toBe(callsAfterHome);

    // No polling timers
    expect(setIntervalSpy).not.toHaveBeenCalled();
  });

  it("pre-open source_changed with replacement confirmation preserves book and opens Replace/Cancel modal", async () => {
    const book = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Dune", author: "Frank Herbert", progress: 0.42, availability: "readable", lastOpenedAt: 100 });
    const books: AndroidLibraryBook[] = [book];
    const prepareOpenBook = vi.fn(async () => ({
      ok: true as const,
      value: {
        outcome: "source_changed" as const,
        session: null,
        book: { ...book, availability: "temporarily_unavailable" as const },
        conflictItem: {
          outcome: "needs_replacement_confirmation" as const,
          book: null,
          shouldOpenReader: false,
          pendingToken: "44444444-4444-4444-8444-444444444444",
          existingBookId: book.id,
          existingTitle: "Dune",
          candidateTitle: "Dune",
          canAddSeparately: false,
          locatorReset: false,
          errorCode: null,
          message: "Needs confirmation.",
        },
        cloudOfflineHint: false,
        errorCode: null,
        message: "The original file changed since Leaf last opened it.",
      },
    }));
    const bridge = makeBridge({
      books,
      prepareOpenBook,
      listLibrary: async () => ({ ok: true, value: [...books] }),
    });
    ({ container, root } = await renderApp(bridge));

    const openBtn = container.querySelector(".book-card-open") as HTMLButtonElement;
    await act(async () => { openBtn.click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(prepareOpenBook).toHaveBeenCalledWith({ bookId: book.id });
    // Book preserved in library
    expect(container.textContent).toContain("Dune");
    // Notice shown
    expect(container.textContent).toContain("The original file changed since Leaf last opened it.");
    // Conflict modal opened
    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Replace this book?");
    expect(queryButtonByText(container, "Replace")).not.toBeNull();
    expect(queryButtonByText(container, "Cancel")).not.toBeNull();
    expect(queryButtonByText(container, "Add separately")).toBeNull();
    // Still on unified browse screen (Home)
    expect(text(container.querySelector(".page-title"))).toBe("Home");
  });

  it("pre-open unavailable with cloudOfflineHint shows guidance, preserves progress, and opens details with Re-select file", async () => {
    const book = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Cloud Book", author: "Author C", progress: 0.37, availability: "readable", lastOpenedAt: 100 });
    const books: AndroidLibraryBook[] = [book];
    const prepareOpenBook = vi.fn(async () => ({
      ok: true as const,
      value: {
        outcome: "unavailable" as const,
        session: null,
        book: { ...book, availability: "temporarily_unavailable" as const },
        conflictItem: null,
        cloudOfflineHint: true,
        errorCode: "SOURCE_UNREADABLE" as const,
        message: "This book is temporarily unavailable.",
      },
    }));
    const bridge = makeBridge({
      books,
      prepareOpenBook,
      listLibrary: async () => {
        // reflect updated availability after refresh
        books[0] = { ...book, availability: "temporarily_unavailable" };
        return { ok: true, value: [...books] };
      },
    });
    ({ container, root } = await renderApp(bridge));

    const openBtn = container.querySelector(".book-card-open") as HTMLButtonElement;
    await act(async () => { openBtn.click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    // Preserved in library with progress
    expect(container.textContent).toContain("Cloud Book");
    expect(container.textContent).toContain("37%");

    // Calm banner with cloud-offline guidance and no-copy message
    expect(container.textContent).toContain("Cloud-stored files must be made available offline on this device");
    expect(container.textContent).toContain("Leaf never copies them into an app collection");
    expect(container.textContent).not.toContain("Downloading");
    expect(container.textContent).not.toContain("copying into Leaf");

    // Details sheet opened with Re-select file
    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Book details & actions");
    expect(queryButtonByText(container, "Re-select file")).not.toBeNull();
    expect(container.textContent).toContain("disconnected");
    expect(container.textContent).toContain("cloud-provider");
    // stays on unified browse screen behind dialog
    expect(text(container.querySelector(".page-title"))).toBe("Home");
  });

  it("Re-select file relinks matching SHA to readable with confirmation banner, and mismatched SHA routes to Replace/Cancel modal", async () => {
    const book = makeBook({ id: "11111111-1111-4111-8111-111111111111", title: "Relink Book", author: "Author R", progress: 0.51, availability: "temporarily_unavailable", lastOpenedAt: 100 });
    const books: AndroidLibraryBook[] = [book];
    const relinkCalls: Array<{ bookId: string }> = [];
    let relinkMode: "match" | "mismatch" = "match";
    const relinkBook = vi.fn(async (request: { bookId: string }) => {
      relinkCalls.push(request);
      if (relinkMode === "match") {
        books[0] = { ...books[0], availability: "readable", accessGeneration: 2 };
        return {
          ok: true as const,
          value: {
            cancelled: false,
            item: {
              outcome: "duplicate_preserved" as const,
              book: { ...books[0] },
              shouldOpenReader: false,
              pendingToken: null,
              existingBookId: book.id,
              existingTitle: book.title,
              candidateTitle: book.title,
              canAddSeparately: false,
              locatorReset: false,
              errorCode: null,
              message: "File access restored. Your reading place was preserved.",
            },
          },
        };
      }
      return {
        ok: true as const,
        value: {
          cancelled: false,
          item: {
            outcome: "needs_replacement_confirmation" as const,
            book: null,
            shouldOpenReader: false,
            pendingToken: "55555555-5555-4555-8555-555555555555",
            existingBookId: book.id,
            existingTitle: book.title,
            candidateTitle: "Relink Book",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Needs confirmation.",
          },
        },
      };
    });
    const bridge = makeBridge({
      books,
      relinkBook,
      listLibrary: async () => ({ ok: true, value: [...books] }),
    });
    ({ container, root } = await renderApp(bridge));

    // Open details for unavailable book
    const moreBtn = container.querySelector(".book-more-btn") as HTMLButtonElement;
    await act(async () => { moreBtn.click(); });
    expect(container.textContent).toContain("Book details & actions");
    const relinkBtn = queryButtonByText(container, "Re-select file");
    expect(relinkBtn).not.toBeNull();

    // Matching SHA relink
    await act(async () => { relinkBtn!.click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });
    expect(relinkCalls).toEqual([{ bookId: book.id }]);
    expect(container.textContent).toContain("File access restored. Your reading place was preserved.");
    expect(container.querySelector('[role="dialog"]')).toBeNull();
    // Book is readable now (no unavailable badge)
    expect(container.textContent).not.toContain("Temporarily unavailable");

    // Now mismatched SHA path: make the book unavailable again and refresh via revalidate on tab switch
    relinkMode = "mismatch";
    books[0] = { ...books[0], availability: "temporarily_unavailable", accessGeneration: 3 };
    await act(async () => { (container.querySelector('button[data-nav="settings"]') as HTMLButtonElement).click(); });
    await act(async () => { await Promise.resolve(); });
    await act(async () => { (container.querySelector('button[data-nav="home"]') as HTMLButtonElement).click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    const moreBtn2 = container.querySelector(".book-more-btn") as HTMLButtonElement;
    await act(async () => { moreBtn2.click(); });
    expect(queryButtonByText(container, "Re-select file")).not.toBeNull();
    await act(async () => { getButtonByText(container, "Re-select file").click(); });
    await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); }); await act(async () => { await Promise.resolve(); });

    expect(container.querySelectorAll('[role="dialog"]').length).toBe(1);
    expect(container.textContent).toContain("Replace this book?");
    expect(queryButtonByText(container, "Replace")).not.toBeNull();
    expect(queryButtonByText(container, "Cancel")).not.toBeNull();
    expect(queryButtonByText(container, "Add separately")).toBeNull();
  });

  it("checks for app updates automatically on launch, shows Home install banner when ready, and exposes App updates in Settings", async () => {
    const installAppUpdate = vi.fn(async () => ({
      ok: true as const,
      value: { version: "0.1.3-alpha", state: "installing" as const, latestVersion: "0.1.4-alpha" },
    }));
    const checkAppUpdates = vi.fn(async () => ({
      ok: true as const,
      value: {
        version: "0.1.3-alpha",
        state: "ready" as const,
        latestVersion: "0.1.4-alpha",
        releaseNotes: "Faster page turning and cleaner chrome.",
      },
    }));
    const bridge = makeBridge({
      books: [],
      checkAppUpdates,
      installAppUpdate,
      getAppUpdateStatus: async () => ({
        ok: true as const,
        value: { version: "0.1.3-alpha", state: "ready" as const, latestVersion: "0.1.4-alpha" },
      }),
    });
    ({ container, root } = await renderApp(bridge));

    expect(checkAppUpdates).toHaveBeenCalledTimes(1);
    const banner = container.querySelector('[data-testid="home-update-banner"]');
    expect(banner).not.toBeNull();
    expect(text(banner)).toContain("Leaf 0.1.4-alpha is ready");

    // Settings groups sections into Reading, Translation, Sync, and App tabs.
    await act(async () => { (container.querySelector('button[data-nav="settings"]') as HTMLButtonElement).click(); });
    expect(container.querySelector('#settings-tab-reading')?.getAttribute("aria-selected")).toBe("true");
    expect(container.textContent).toContain("Appearance & fonts");
    expect(container.textContent).not.toContain("App updates");

    // Switching to Translation and Sync shows only their grouped content.
    await act(async () => { (container.querySelector('#settings-tab-translation') as HTMLButtonElement).click(); });
    expect(container.textContent).toContain("Cloud translation");
    expect(container.textContent).not.toContain("Connected Devices");

    await act(async () => { (container.querySelector('#settings-tab-sync') as HTMLButtonElement).click(); });
    expect(container.textContent).toContain("Connected Devices");
    expect(container.textContent).not.toContain("Cloud translation");

    // App tab shows App updates panel with version badge, summary, and Install update button.
    await act(async () => { (container.querySelector('#settings-tab-app') as HTMLButtonElement).click(); });
    expect(container.textContent).toContain("App updates");
    expect(container.textContent).toContain("Version 0.1.3-alpha");
    expect(container.textContent).toContain("Faster page turning and cleaner chrome.");

    await act(async () => { getButtonByText(container, "Install update").click(); });
    expect(installAppUpdate).toHaveBeenCalledTimes(1);
  });
});
