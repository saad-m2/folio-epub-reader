import { describe, expect, it, vi } from "vitest";
import {
  createLeafAndroidBridge,
  loadSessionArchiveBytes,
  MAX_ARCHIVE_CHUNK_BYTES,
  MAX_ARCHIVE_TOTAL_BYTES,
  type LeafBridgePlugin,
} from "../android/leaf-app/src/bridge/android-bridge";

const BOOK_ID = "11111111-1111-4111-8111-111111111111";
const BOOK_ID_2 = "22222222-2222-4222-8222-222222222222";
const SESSION_ID = "33333333-3333-4333-8333-333333333333";

function expectUuid(value: unknown): void {
  expect(value).toMatch(
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i,
  );
}

function makePlugin(overrides: Partial<LeafBridgePlugin> = {}): LeafBridgePlugin {
  const unavailable = async () => ({
    ok: false,
    error: { code: "SERVICE_UNAVAILABLE", correlationId: SESSION_ID },
  });
  const base: LeafBridgePlugin = {
    getAppUpdateStatus: vi.fn(async () => ({ ok: true, value: { version: "0.1.3-alpha", state: "idle" } })),
    checkAppUpdates: vi.fn(async () => ({ ok: true, value: { version: "0.1.3-alpha", state: "current" } })),
    installAppUpdate: vi.fn(async () => ({ ok: true, value: { version: "0.1.3-alpha", state: "installing" } })),
    listTranslationProviders: vi.fn(unavailable),
    saveTranslationAccount: vi.fn(unavailable),
    removeTranslationAccount: vi.fn(unavailable),
    checkTranslationProvider: vi.fn(unavailable),
    chooseTranslationProvider: vi.fn(unavailable),
    translateSelection: vi.fn(unavailable),
    cancelTranslation: vi.fn(unavailable),
    copyTranslation: vi.fn(unavailable),
    copySelection: vi.fn(unavailable),
    getLaunchState: vi.fn(async () => ({
      ok: true,
      value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: 2 },
    })),
    listLibrary: vi.fn(async () => ({
      ok: true,
      value: [
        {
          id: BOOK_ID,
          title: "Dune",
          author: "Frank Herbert",
          progress: 0.25,
          missing: false,
          availability: "readable",
          accessGeneration: 1,
          hasCover: true,
          lastOpenedAt: 1000,
        },
      ],
    })),
    getBookDetails: vi.fn(async () => ({
      ok: true,
      value: {
        id: BOOK_ID,
        title: "Dune",
        author: "Frank Herbert",
        progress: 0.25,
        missing: false,
        availability: "readable",
        accessGeneration: 1,
        hasCover: true,
        lastOpenedAt: 1000,
      },
    })),
    openSession: vi.fn(async () => ({
      ok: true,
      value: {
        sessionId: SESSION_ID,
        bookId: BOOK_ID,
        accessGeneration: 1,
        progress: 0.25,
        locator: { href: "chapter-1.xhtml", navProgress: 0.1 },
      },
    })),
    closeSession: vi.fn(async () => ({
      ok: true,
      value: { sessionId: SESSION_ID, closed: true },
    })),
    saveLocator: vi.fn(async () => ({
      ok: true,
      value: { saved: true, bookId: BOOK_ID, accessGeneration: 2 },
    })),
    removeBook: vi.fn(async () => ({
      ok: true,
      value: { removed: true, bookId: BOOK_ID },
    })),
    getSettings: vi.fn(async () => ({
      ok: true,
      value: {
        mode: "paginated",
        pageLayout: "single",
        appearance: {
          theme: "dark",
          fontSize: 18,
          margin: 24,
          lineHeight: 1.5,
          paragraphSpacing: 1,
          fontFamily: "Liberation Sans Reader",
        },
      },
    })),
    saveSettings: vi.fn(async (request: unknown) => ({
      ok: true,
      value: request,
    })),
    listFonts: vi.fn(async () => ({
      ok: true,
      value: [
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
      ],
    })),
    downloadFont: vi.fn(async () => ({
      ok: true,
      value: {
        fontId: "atkinson-hyperlegible",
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
      },
    })),
    getFontData: vi.fn(async () => ({
      ok: true,
      value: {
        fontId: "liberation-sans",
        familyName: "Liberation Sans Reader",
        mime: "font/ttf",
        dataBase64: "dGVzdA==",
      },
    })),
    getGuardStats: vi.fn(async () => ({
      ok: true,
      value: { blockedNavigations: 2, blockedResources: 3, blockedDownloads: 1 },
    })),
    readSessionArchiveChunk: vi.fn(async () => ({
      ok: true,
      value: { sessionId: SESSION_ID, offset: 0, totalBytes: 0, eof: true, dataBase64: "" },
    })),
    pickBooks: vi.fn(async () => ({
      ok: true,
      value: { cancelled: false, entryPoint: "picker", items: [] },
    })),
    consumePendingImports: vi.fn(async () => ({
      ok: true,
      value: { cancelled: false, entryPoint: "open_with", items: [] },
    })),
    resolveImportConflict: vi.fn(async () => ({
      ok: true,
      value: {
        outcome: "cancelled",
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
    })),
    recoverTemporaryGrant: vi.fn(async () => ({
      ok: true,
      value: { cancelled: true, item: null },
    })),
    getBookCover: vi.fn(async () => ({
      ok: true,
      value: { bookId: BOOK_ID, dataUrl: null },
    })),
    revalidateLibrary: vi.fn(async () => ({
      ok: true,
      value: { checkedCount: 1, updatedCount: 0, erasedCount: 0, books: [] },
    })),
    prepareOpenBook: vi.fn(async () => ({
      ok: true,
      value: {
        outcome: "opened",
        session: {
          sessionId: SESSION_ID,
          bookId: BOOK_ID,
          accessGeneration: 1,
          progress: 0.25,
          locator: { href: "chapter-1.xhtml", navProgress: 0.1 },
        },
        book: {
          id: BOOK_ID,
          title: "Dune",
          author: "Frank Herbert",
          progress: 0.25,
          missing: false,
          availability: "readable",
          accessGeneration: 1,
          hasCover: true,
          lastOpenedAt: 1000,
        },
        conflictItem: null,
        cloudOfflineHint: false,
        errorCode: null,
        message: "Opened.",
      },
    })),
    relinkBook: vi.fn(async () => ({
      ok: true,
      value: { cancelled: true, item: null },
    })),
  };
  return { ...base, ...overrides };
}

describe("Android cloud translation bridge", () => {
  it("validates selection length, session ID and request ID before calling native code", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);
    const request = { sessionId: SESSION_ID, requestId: BOOK_ID, text: "Guten Tag." };
    await expect(bridge.translateSelection({ ...request, text: "x".repeat(5001) })).resolves.toMatchObject({
      ok: false, error: { code: "INVALID_REQUEST" },
    });
    await expect(bridge.translateSelection({ ...request, sessionId: "invalid" })).resolves.toMatchObject({
      ok: false, error: { code: "INVALID_REQUEST" },
    });
    expect(plugin.translateSelection).not.toHaveBeenCalled();
    await bridge.translateSelection(request);
    expect(plugin.translateSelection).toHaveBeenCalledWith(request);
  });

  it("validates copySelection payload before calling native code", async () => {
    const plugin = makePlugin({ copySelection: vi.fn(async () => ({ ok: true, value: {} })) });
    const bridge = createLeafAndroidBridge(plugin);
    await expect(bridge.copySelection({ sessionId: SESSION_ID, text: "   " })).resolves.toMatchObject({
      ok: false, error: { code: "INVALID_REQUEST" },
    });
    await expect(bridge.copySelection({ sessionId: SESSION_ID, text: "x".repeat(5001) })).resolves.toMatchObject({
      ok: false, error: { code: "INVALID_REQUEST" },
    });
    await expect(bridge.copySelection({ sessionId: "bad", text: "Hallo" })).resolves.toMatchObject({
      ok: false, error: { code: "INVALID_REQUEST" },
    });
    expect(plugin.copySelection).not.toHaveBeenCalled();
    await expect(bridge.copySelection({ sessionId: SESSION_ID, text: "  Guten Tag.  " })).resolves.toEqual({
      ok: true, value: {},
    });
    expect(plugin.copySelection).toHaveBeenCalledWith({ sessionId: SESSION_ID, text: "Guten Tag." });
  });
});

describe("android bridge contract", () => {
  it("returns cold-launch state and confirms cold launch opens library", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.getLaunchState();

    expect(result).toEqual({
      ok: true,
      value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: 2 },
    });
    expect(plugin.getLaunchState).toHaveBeenCalledTimes(1);
  });

  it("lists library books with typed availability and no raw URI fields", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.listLibrary();

    expect(result.ok).toBe(true);
    if (result.ok) {
      expect(result.value).toHaveLength(1);
      expect(result.value[0].availability).toBe("readable");
      expect(result.value[0].accessGeneration).toBe(1);
      expect("documentUri" in result.value[0]).toBe(false);
      expect("filePath" in result.value[0]).toBe(false);
    }
  });

  it("opens a session with a validated book id and typed locator response", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.openSession({ bookId: BOOK_ID });

    expect(result).toEqual({
      ok: true,
      value: {
        sessionId: SESSION_ID,
        bookId: BOOK_ID,
        accessGeneration: 1,
        progress: 0.25,
        locator: { href: "chapter-1.xhtml", navProgress: 0.1 },
      },
    });
    expect(plugin.openSession).toHaveBeenCalledWith({ bookId: BOOK_ID });
  });

  it("saves a locator through the typed bridge", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.saveLocator({
      sessionId: SESSION_ID,
      bookId: BOOK_ID,
      location: { href: "chapter-2.xhtml", cfi: "/4/2[chap02]!/0:0" },
      progress: 0.5,
    });

    expect(result).toEqual({
      ok: true,
      value: { saved: true, bookId: BOOK_ID, accessGeneration: 2 },
    });
    expect(plugin.saveLocator).toHaveBeenCalledTimes(1);
  });

  it("closes a session with a validated session id", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.closeSession({ sessionId: SESSION_ID });

    expect(result).toEqual({
      ok: true,
      value: { sessionId: SESSION_ID, closed: true },
    });
  });

  it("removes a book only when confirmed is true", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.removeBook({ bookId: BOOK_ID, confirmed: true });

    expect(result).toEqual({
      ok: true,
      value: { removed: true, bookId: BOOK_ID },
    });
    expect(plugin.removeBook).toHaveBeenCalledWith({ bookId: BOOK_ID, confirmed: true });
  });

  it("gets and saves settings through the typed bridge", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const got = await bridge.getSettings();
    expect(got.ok).toBe(true);
    if (got.ok) {
      expect(got.value.mode).toBe("paginated");
      expect(got.value.appearance?.theme).toBe("dark");
    }

    const nextSettings = {
      mode: "continuous" as const,
      pageLayout: "double" as const,
      appearance: {
        theme: "sepia" as const,
        fontSize: 20,
        margin: 32,
        lineHeight: 1.6,
        paragraphSpacing: 1.2,
        fontFamily: "Georgia",
      },
    };
    const saved = await bridge.saveSettings(nextSettings);
    expect(saved).toEqual({ ok: true, value: nextSettings });
  });

  it("lists fonts and reads guard stats", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const fonts = await bridge.listFonts();
    expect(fonts.ok).toBe(true);
    if (fonts.ok) {
      expect(fonts.value[0]).toMatchObject({
        fontId: "liberation-sans",
        familyName: "Liberation Sans Reader",
        label: "Liberation Sans",
        sourceKind: "bundled",
        bundled: true,
        installed: true,
      });
      expect(fonts.value[0].license.name).toContain("SIL Open Font License");
      expect("filePath" in fonts.value[0]).toBe(false);
    }

    const guard = await bridge.getGuardStats();
    expect(guard).toEqual({
      ok: true,
      value: { blockedNavigations: 2, blockedResources: 3, blockedDownloads: 1 },
    });
  });

  it("downloadFont/getFontData validate requests and responses (no path leakage)", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const badId = await bridge.downloadFont({ fontId: "../bad id!" as unknown as string });
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.error.code).toBe("INVALID_REQUEST");
    expect(plugin.downloadFont).not.toHaveBeenCalled();

    const download = await bridge.downloadFont({ fontId: "atkinson-hyperlegible" });
    expect(download.ok).toBe(true);
    if (download.ok) {
      expect(download.value.familyName).toBe("Atkinson Hyperlegible Reader");
      expect(download.value.installed).toBe(true);
      expect("filePath" in download.value).toBe(false);
    }

    const badDataReq = await bridge.getFontData({ fontId: "BAD/ID" as unknown as string });
    expect(badDataReq.ok).toBe(false);
    if (!badDataReq.ok) expect(badDataReq.error.code).toBe("INVALID_REQUEST");

    const data = await bridge.getFontData({ fontId: "liberation-sans" });
    expect(data).toEqual({
      ok: true,
      value: {
        fontId: "liberation-sans",
        familyName: "Liberation Sans Reader",
        mime: "font/ttf",
        dataBase64: "dGVzdA==",
      },
    });

    const leaking = createLeafAndroidBridge(makePlugin({
      getFontData: vi.fn(async () => ({
        ok: true,
        value: { fontId: "atkinson-hyperlegible", familyName: "Atkinson Hyperlegible Reader", mime: "font/ttf", dataBase64: "dGVzdA==", filePath: "/data/fonts/atkinson.ttf" },
      })),
    }));
    const leaked = await leaking.getFontData({ fontId: "atkinson-hyperlegible" });
    expect(leaked.ok).toBe(false);
    if (!leaked.ok) expect(leaked.error.code).toBe("SERVICE_UNAVAILABLE");

    const unsafeFamily = createLeafAndroidBridge(makePlugin({
      getFontData: vi.fn(async () => ({
        ok: true,
        value: { fontId: "atkinson-hyperlegible", familyName: "Bad;Font()", mime: "font/ttf", dataBase64: "dGVzdA==" },
      })),
    }));
    const unsafeFamilyRes = await unsafeFamily.getFontData({ fontId: "atkinson-hyperlegible" });
    expect(unsafeFamilyRes.ok).toBe(false);
    if (!unsafeFamilyRes.ok) expect(unsafeFamilyRes.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("rejects malformed UUIDs before calling native", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.openSession({ bookId: "not-a-uuid" });

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("INVALID_REQUEST");
      expectUuid(result.error.correlationId);
    }
    expect(plugin.openSession).not.toHaveBeenCalled();
  });

  it("rejects unconfirmed removeBook before calling native", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.removeBook({
      bookId: BOOK_ID,
      confirmed: false as unknown as true,
    });

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("INVALID_REQUEST");
      expectUuid(result.error.correlationId);
    }
    expect(plugin.removeBook).not.toHaveBeenCalled();
  });

  it("rejects out-of-range progress before calling native", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const result = await bridge.saveLocator({
      sessionId: SESSION_ID,
      bookId: BOOK_ID,
      location: { href: "chapter-1.xhtml" },
      progress: 1.5,
    });

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("INVALID_REQUEST");
      expectUuid(result.error.correlationId);
    }
    expect(plugin.saveLocator).not.toHaveBeenCalled();
  });

  it("rejects nested selectionText/translationText payloads before calling native", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const withSelection = await bridge.saveLocator({
      sessionId: SESSION_ID,
      bookId: BOOK_ID,
      location: {
        href: "chapter-1.xhtml",
        selectionText: "selected words",
      } as unknown as { href: string },
      progress: 0.1,
    });
    expect(withSelection.ok).toBe(false);
    if (!withSelection.ok) {
      expect(withSelection.error.code).toBe("INVALID_REQUEST");
    }

    const withTranslation = await bridge.saveLocator({
      sessionId: SESSION_ID,
      bookId: BOOK_ID,
      location: { href: "chapter-1.xhtml" },
      progress: 0.1,
      translationText: "translated words",
    } as unknown as {
      sessionId: string;
      bookId: string;
      location: { href: string };
      progress: number;
    });
    expect(withTranslation.ok).toBe(false);
    if (!withTranslation.ok) {
      expect(withTranslation.error.code).toBe("INVALID_REQUEST");
    }

    expect(plugin.saveLocator).not.toHaveBeenCalled();
  });

  it("rejects native responses that leak documentUri or filePath", async () => {
    const leakingUri = createLeafAndroidBridge(
      makePlugin({
        listLibrary: vi.fn(async () => ({
          ok: true,
          value: [
            {
              id: BOOK_ID,
              title: "Dune",
              author: "Frank Herbert",
              progress: 0.25,
              missing: false,
              availability: "readable",
              accessGeneration: 1,
              hasCover: false,
              lastOpenedAt: 1000,
              documentUri: "content://com.example.provider/books/1",
            },
          ],
        })),
      }),
    );

    const uriResult = await leakingUri.listLibrary();
    expect(uriResult.ok).toBe(false);
    if (!uriResult.ok) {
      expect(uriResult.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(uriResult.error.correlationId);
    }

    const leakingPath = createLeafAndroidBridge(
      makePlugin({
        getBookDetails: vi.fn(async () => ({
          ok: true,
          value: {
            id: BOOK_ID_2,
            title: "Other",
            author: "Author",
            progress: 0,
            missing: false,
            availability: "readable",
            accessGeneration: 1,
            hasCover: false,
            lastOpenedAt: 0,
            filePath: "/storage/emulated/0/Books/other.epub",
          },
        })),
      }),
    );

    const pathResult = await leakingPath.getBookDetails({ bookId: BOOK_ID_2 });
    expect(pathResult.ok).toBe(false);
    if (!pathResult.ok) {
      expect(pathResult.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(pathResult.error.correlationId);
    }
  });

  it("returns SERVICE_UNAVAILABLE with a valid correlationId when plugin is missing", async () => {
    const bridge = createLeafAndroidBridge(undefined);

    const result = await bridge.getGuardStats();

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(result.error.correlationId);
    }
  });

  it("returns SERVICE_UNAVAILABLE when native response is malformed", async () => {
    const bridge = createLeafAndroidBridge(
      makePlugin({
        getLaunchState: vi.fn(async () => ({
          ok: true,
          value: { hasSavedInstanceState: "nope", coldLaunchOpensLibrary: true, bookCount: 0 },
        })),
      }),
    );

    const result = await bridge.getLaunchState();

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(result.error.correlationId);
    }
  });

  it("pickBooks returns typed batch and rejects leaked documentUri inside items", async () => {
    const plugin = makePlugin({
      pickBooks: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          entryPoint: "picker",
          items: [
            {
              outcome: "imported",
              book: {
                id: BOOK_ID,
                title: "Dune",
                author: "Frank Herbert",
                progress: 0,
                missing: false,
                availability: "readable",
                accessGeneration: 1,
                hasCover: true,
                lastOpenedAt: 1000,
              },
              shouldOpenReader: false,
              pendingToken: null,
              existingBookId: null,
              existingTitle: null,
              candidateTitle: "Dune",
              canAddSeparately: false,
              locatorReset: false,
              errorCode: null,
              message: "Imported.",
            },
          ],
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const ok = await bridge.pickBooks();
    expect(ok.ok).toBe(true);
    if (ok.ok) {
      expect(ok.value.entryPoint).toBe("picker");
      expect(ok.value.items[0].outcome).toBe("imported");
      expect(ok.value.items[0].book?.id).toBe(BOOK_ID);
    }

    const leaking = createLeafAndroidBridge(makePlugin({
      pickBooks: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          entryPoint: "picker",
          items: [
            {
              outcome: "imported",
              book: {
                id: BOOK_ID,
                title: "Dune",
                author: "Frank Herbert",
                progress: 0,
                missing: false,
                availability: "readable",
                accessGeneration: 1,
                hasCover: false,
                lastOpenedAt: 1000,
              },
              shouldOpenReader: false,
              pendingToken: null,
              existingBookId: null,
              existingTitle: null,
              candidateTitle: "Dune",
              canAddSeparately: false,
              locatorReset: false,
              errorCode: null,
              message: "Imported.",
              documentUri: "content://secret/book.epub",
            },
          ],
        },
      })),
    }));
    const bad = await leaking.pickBooks();
    expect(bad.ok).toBe(false);
    if (!bad.ok) expect(bad.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("consumePendingImports returns typed batch", async () => {
    const plugin = makePlugin({
      consumePendingImports: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          entryPoint: "open_with",
          items: [
            {
              outcome: "duplicate_preserved",
              book: {
                id: BOOK_ID,
                title: "Dune",
                author: "Frank Herbert",
                progress: 0.25,
                missing: false,
                availability: "readable",
                accessGeneration: 1,
                hasCover: false,
                lastOpenedAt: 1000,
              },
              shouldOpenReader: true,
              pendingToken: null,
              existingBookId: BOOK_ID,
              existingTitle: "Dune",
              candidateTitle: "Dune",
              canAddSeparately: false,
              locatorReset: false,
              errorCode: null,
              message: "Already in library.",
            },
          ],
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const result = await bridge.consumePendingImports();
    expect(result.ok).toBe(true);
    if (result.ok) {
      expect(result.value.entryPoint).toBe("open_with");
      expect(result.value.items[0].shouldOpenReader).toBe(true);
      expect(result.value.items[0].outcome).toBe("duplicate_preserved");
    }
  });

  it("resolveImportConflict validates action and pendingToken before calling native", async () => {
    const plugin = makePlugin();
    const bridge = createLeafAndroidBridge(plugin);

    const badAction = await bridge.resolveImportConflict({
      pendingToken: "44444444-4444-4444-8444-444444444444",
      action: "delete" as unknown as "replace",
    });
    expect(badAction.ok).toBe(false);
    if (!badAction.ok) expect(badAction.error.code).toBe("INVALID_REQUEST");
    expect(plugin.resolveImportConflict).not.toHaveBeenCalled();

    const badToken = await bridge.resolveImportConflict({
      pendingToken: "not-a-uuid",
      action: "replace",
    });
    expect(badToken.ok).toBe(false);
    if (!badToken.ok) expect(badToken.error.code).toBe("INVALID_REQUEST");
    expect(plugin.resolveImportConflict).not.toHaveBeenCalled();
  });

  it("resolveImportConflict accepts valid actions and rejects leaked documentUri in response", async () => {
    const plugin = makePlugin({
      resolveImportConflict: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "imported",
          book: {
            id: BOOK_ID,
            title: "Dune",
            author: "Frank Herbert",
            progress: 0,
            missing: false,
            availability: "readable",
            accessGeneration: 2,
            hasCover: false,
            lastOpenedAt: 1000,
          },
          shouldOpenReader: true,
          pendingToken: null,
          existingBookId: BOOK_ID,
          existingTitle: "Dune",
          candidateTitle: "Dune",
          canAddSeparately: false,
          locatorReset: true,
          errorCode: null,
          message: "Replaced.",
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const ok = await bridge.resolveImportConflict({ pendingToken: "44444444-4444-4444-8444-444444444444", action: "replace" });
    expect(ok.ok).toBe(true);
    if (ok.ok) {
      expect(ok.value.outcome).toBe("imported");
      expect(ok.value.locatorReset).toBe(true);
    }

    const leaking = createLeafAndroidBridge(makePlugin({
      resolveImportConflict: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "imported",
          book: null,
          shouldOpenReader: false,
          pendingToken: null,
          existingBookId: null,
          existingTitle: null,
          candidateTitle: null,
          canAddSeparately: false,
          locatorReset: false,
          errorCode: null,
          message: "ok",
          documentUri: "content://leak",
        },
      })),
    }));
    const bad = await leaking.resolveImportConflict({ pendingToken: "44444444-4444-4444-8444-444444444444", action: "cancel" });
    expect(bad.ok).toBe(false);
    if (!bad.ok) expect(bad.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("recoverTemporaryGrant validates pendingToken and returns typed response", async () => {
    const plugin = makePlugin({
      recoverTemporaryGrant: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          item: {
            outcome: "error",
            book: null,
            shouldOpenReader: false,
            pendingToken: "44444444-4444-4444-8444-444444444444",
            existingBookId: null,
            existingTitle: null,
            candidateTitle: "Dune",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: "SOURCE_CHANGED",
            message: "Wrong file.",
          },
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);

    const bad = await bridge.recoverTemporaryGrant({ pendingToken: "nope" as unknown as string });
    expect(bad.ok).toBe(false);
    if (!bad.ok) expect(bad.error.code).toBe("INVALID_REQUEST");
    expect(plugin.recoverTemporaryGrant).not.toHaveBeenCalled();

    const ok = await bridge.recoverTemporaryGrant({ pendingToken: "44444444-4444-4444-8444-444444444444" });
    expect(ok.ok).toBe(true);
    if (ok.ok) {
      expect(ok.value.cancelled).toBe(false);
      expect(ok.value.item?.errorCode).toBe("SOURCE_CHANGED");
    }
  });

  it("getBookCover validates request and rejects non-image or javascript data URLs", async () => {
    const plugin = makePlugin({
      getBookCover: vi.fn(async () => ({
        ok: true,
        value: { bookId: BOOK_ID, dataUrl: "data:image/png;base64,AAAA" },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);

    const ok = await bridge.getBookCover({ bookId: BOOK_ID });
    expect(ok.ok).toBe(true);
    if (ok.ok) expect(ok.value.dataUrl).toMatch(/^data:image\/png;base64,/);

    const badId = await bridge.getBookCover({ bookId: "bad" });
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.error.code).toBe("INVALID_REQUEST");

    const jsUrl = createLeafAndroidBridge(makePlugin({
      getBookCover: vi.fn(async () => ({
        ok: true,
        value: { bookId: BOOK_ID, dataUrl: "javascript:alert(1)" },
      })),
    }));
    const badJs = await jsUrl.getBookCover({ bookId: BOOK_ID });
    expect(badJs.ok).toBe(false);
    if (!badJs.ok) expect(badJs.error.code).toBe("SERVICE_UNAVAILABLE");

    const nonImage = createLeafAndroidBridge(makePlugin({
      getBookCover: vi.fn(async () => ({
        ok: true,
        value: { bookId: BOOK_ID, dataUrl: "data:text/html;base64,PGgxPmgxPC9oMT4=" },
      })),
    }));
    const badNonImage = await nonImage.getBookCover({ bookId: BOOK_ID });
    expect(badNonImage.ok).toBe(false);
    if (!badNonImage.ok) expect(badNonImage.error.code).toBe("SERVICE_UNAVAILABLE");

    const leaking = createLeafAndroidBridge(makePlugin({
      getBookCover: vi.fn(async () => ({
        ok: true,
        value: { bookId: BOOK_ID, dataUrl: null, documentUri: "content://leak" },
      })),
    }));
    const badLeak = await leaking.getBookCover({ bookId: BOOK_ID });
    expect(badLeak.ok).toBe(false);
    if (!badLeak.ok) expect(badLeak.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("revalidateLibrary returns typed response and rejects leaked URI/path fields", async () => {
    const plugin = makePlugin({
      revalidateLibrary: vi.fn(async () => ({
        ok: true,
        value: {
          checkedCount: 2,
          updatedCount: 1,
          erasedCount: 0,
          books: [
            {
              id: BOOK_ID,
              title: "Dune",
              author: "Frank Herbert",
              progress: 0.25,
              missing: false,
              availability: "readable",
              accessGeneration: 2,
              hasCover: false,
              lastOpenedAt: 1000,
            },
          ],
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const ok = await bridge.revalidateLibrary();
    expect(ok).toEqual({
      ok: true,
      value: {
        checkedCount: 2,
        updatedCount: 1,
        erasedCount: 0,
        books: [
          {
            id: BOOK_ID,
            title: "Dune",
            author: "Frank Herbert",
            progress: 0.25,
            missing: false,
            availability: "readable",
            accessGeneration: 2,
            hasCover: false,
            lastOpenedAt: 1000,
          },
        ],
      },
    });
    expect(plugin.revalidateLibrary).toHaveBeenCalledTimes(1);

    const leaking = createLeafAndroidBridge(makePlugin({
      revalidateLibrary: vi.fn(async () => ({
        ok: true,
        value: {
          checkedCount: 1,
          updatedCount: 0,
          erasedCount: 0,
          books: [{
            id: BOOK_ID,
            title: "Dune",
            author: "Frank Herbert",
            progress: 0.25,
            missing: false,
            availability: "readable",
            accessGeneration: 1,
            hasCover: false,
            lastOpenedAt: 1000,
            documentUri: "content://leak/book.epub",
          }],
        },
      })),
    }));
    const bad = await leaking.revalidateLibrary();
    expect(bad.ok).toBe(false);
    if (!bad.ok) {
      expect(bad.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(bad.error.correlationId);
    }

    const leakingPath = createLeafAndroidBridge(makePlugin({
      revalidateLibrary: vi.fn(async () => ({
        ok: true,
        value: {
          checkedCount: 1,
          updatedCount: 0,
          erasedCount: 0,
          books: [],
          path: "/storage/emulated/0/leak.epub",
        },
      })),
    }));
    const badPath = await leakingPath.revalidateLibrary();
    expect(badPath.ok).toBe(false);
    if (!badPath.ok) expect(badPath.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("prepareOpenBook validates request/response and rejects invalid UUID, invalid outcome, and leaked fields", async () => {
    const plugin = makePlugin({
      prepareOpenBook: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "source_changed",
          session: null,
          book: {
            id: BOOK_ID,
            title: "Dune",
            author: "Frank Herbert",
            progress: 0.25,
            missing: false,
            availability: "temporarily_unavailable",
            accessGeneration: 2,
            hasCover: false,
            lastOpenedAt: 1000,
          },
          conflictItem: {
            outcome: "needs_replacement_confirmation",
            book: null,
            shouldOpenReader: false,
            pendingToken: "44444444-4444-4444-8444-444444444444",
            existingBookId: BOOK_ID,
            existingTitle: "Dune",
            candidateTitle: "Dune",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "Needs confirmation.",
          },
          cloudOfflineHint: false,
          errorCode: null,
          message: "The file changed.",
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const ok = await bridge.prepareOpenBook({ bookId: BOOK_ID });
    expect(ok.ok).toBe(true);
    if (ok.ok) {
      expect(ok.value.outcome).toBe("source_changed");
      expect(ok.value.conflictItem?.pendingToken).toBe("44444444-4444-4444-8444-444444444444");
      expect(ok.value.session).toBeNull();
    }
    expect(plugin.prepareOpenBook).toHaveBeenCalledWith({ bookId: BOOK_ID });

    const badId = await bridge.prepareOpenBook({ bookId: "not-a-uuid" });
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.error.code).toBe("INVALID_REQUEST");
    expect(plugin.prepareOpenBook).toHaveBeenCalledTimes(1);

    const badOutcome = createLeafAndroidBridge(makePlugin({
      prepareOpenBook: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "maybe",
          session: null,
          book: null,
          conflictItem: null,
          cloudOfflineHint: false,
          errorCode: null,
          message: "nope",
        },
      })),
    }));
    const badOutcomeResult = await badOutcome.prepareOpenBook({ bookId: BOOK_ID });
    expect(badOutcomeResult.ok).toBe(false);
    if (!badOutcomeResult.ok) expect(badOutcomeResult.error.code).toBe("SERVICE_UNAVAILABLE");

    const leaking = createLeafAndroidBridge(makePlugin({
      prepareOpenBook: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "unavailable",
          session: null,
          book: {
            id: BOOK_ID,
            title: "Dune",
            author: "Frank Herbert",
            progress: 0.25,
            missing: false,
            availability: "temporarily_unavailable",
            accessGeneration: 1,
            hasCover: false,
            lastOpenedAt: 1000,
            documentUri: "content://leak/book.epub",
          },
          conflictItem: null,
          cloudOfflineHint: true,
          errorCode: "SOURCE_UNREADABLE",
          message: "Unavailable.",
        },
      })),
    }));
    const badLeak = await leaking.prepareOpenBook({ bookId: BOOK_ID });
    expect(badLeak.ok).toBe(false);
    if (!badLeak.ok) expect(badLeak.error.code).toBe("SERVICE_UNAVAILABLE");

    const leakingPath = createLeafAndroidBridge(makePlugin({
      prepareOpenBook: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "error",
          session: null,
          book: null,
          conflictItem: null,
          cloudOfflineHint: false,
          errorCode: "SOURCE_UNREADABLE",
          message: "Broken.",
          path: "/sdcard/Books/dune.epub",
        },
      })),
    }));
    const badPath = await leakingPath.prepareOpenBook({ bookId: BOOK_ID });
    expect(badPath.ok).toBe(false);
    if (!badPath.ok) expect(badPath.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("relinkBook validates request/response and rejects invalid UUID and leaked fields", async () => {
    const plugin = makePlugin({
      relinkBook: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          item: {
            outcome: "duplicate_preserved",
            book: {
              id: BOOK_ID,
              title: "Dune",
              author: "Frank Herbert",
              progress: 0.25,
              missing: false,
              availability: "readable",
              accessGeneration: 2,
              hasCover: false,
              lastOpenedAt: 1000,
            },
            shouldOpenReader: false,
            pendingToken: null,
            existingBookId: BOOK_ID,
            existingTitle: "Dune",
            candidateTitle: "Dune",
            canAddSeparately: false,
            locatorReset: false,
            errorCode: null,
            message: "File access restored. Your reading place was preserved.",
          },
        },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);
    const ok = await bridge.relinkBook({ bookId: BOOK_ID });
    expect(ok.ok).toBe(true);
    if (ok.ok) {
      expect(ok.value.cancelled).toBe(false);
      expect(ok.value.item?.outcome).toBe("duplicate_preserved");
      expect(ok.value.item?.book?.availability).toBe("readable");
    }
    expect(plugin.relinkBook).toHaveBeenCalledWith({ bookId: BOOK_ID });

    const badId = await bridge.relinkBook({ bookId: "bad-id" });
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.error.code).toBe("INVALID_REQUEST");
    expect(plugin.relinkBook).toHaveBeenCalledTimes(1);

    const leaking = createLeafAndroidBridge(makePlugin({
      relinkBook: vi.fn(async () => ({
        ok: true,
        value: {
          cancelled: false,
          item: {
            outcome: "error",
            book: null,
            shouldOpenReader: false,
            pendingToken: null,
            existingBookId: null,
            existingTitle: null,
            candidateTitle: null,
            canAddSeparately: false,
            locatorReset: false,
            errorCode: "SOURCE_UNREADABLE",
            message: "Nope.",
            documentUri: "content://leak",
          },
        },
      })),
    }));
    const badLeak = await leaking.relinkBook({ bookId: BOOK_ID });
    expect(badLeak.ok).toBe(false);
    if (!badLeak.ok) expect(badLeak.error.code).toBe("SERVICE_UNAVAILABLE");

    const leakingPath = createLeafAndroidBridge(makePlugin({
      relinkBook: vi.fn(async () => ({
        ok: true,
        value: { cancelled: false, item: null, path: "/storage/book.epub" },
      })),
    }));
    const badPath = await leakingPath.relinkBook({ bookId: BOOK_ID });
    expect(badPath.ok).toBe(false);
    if (!badPath.ok) expect(badPath.error.code).toBe("SERVICE_UNAVAILABLE");
  });
});


describe("android bridge contract (A10 archive chunks)", () => {
  it("readSessionArchiveChunk validates request/response and rejects malformed chunk payloads", async () => {
    const plugin = makePlugin({
      readSessionArchiveChunk: vi.fn(async () => ({
        ok: true,
        value: { sessionId: SESSION_ID, offset: 0, totalBytes: 3, eof: true, dataBase64: "AQID" },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);

    const ok = await bridge.readSessionArchiveChunk({ sessionId: SESSION_ID, offset: 0, maxBytes: 256 * 1024 });
    expect(ok).toEqual({
      ok: true,
      value: { sessionId: SESSION_ID, offset: 0, totalBytes: 3, eof: true, dataBase64: "AQID" },
    });
    expect(plugin.readSessionArchiveChunk).toHaveBeenCalledWith({ sessionId: SESSION_ID, offset: 0, maxBytes: 256 * 1024 });

    const badId = await bridge.readSessionArchiveChunk({ sessionId: "nope", offset: 0, maxBytes: 1 });
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.error.code).toBe("INVALID_REQUEST");

    const badOffset = await bridge.readSessionArchiveChunk({ sessionId: SESSION_ID, offset: -1, maxBytes: 1 });
    expect(badOffset.ok).toBe(false);
    if (!badOffset.ok) expect(badOffset.error.code).toBe("INVALID_REQUEST");

    const badMax = await bridge.readSessionArchiveChunk({ sessionId: SESSION_ID, offset: 0, maxBytes: MAX_ARCHIVE_CHUNK_BYTES + 1 });
    expect(badMax.ok).toBe(false);
    if (!badMax.ok) expect(badMax.error.code).toBe("INVALID_REQUEST");
    expect(plugin.readSessionArchiveChunk).toHaveBeenCalledTimes(1);

    const badBase64 = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async () => ({
        ok: true,
        value: { sessionId: SESSION_ID, offset: 0, totalBytes: 3, eof: true, dataBase64: "not base64!" },
      })),
    }));
    const badBase64Result = await badBase64.readSessionArchiveChunk({ sessionId: SESSION_ID, offset: 0, maxBytes: 16 });
    expect(badBase64Result.ok).toBe(false);
    if (!badBase64Result.ok) expect(badBase64Result.error.code).toBe("SERVICE_UNAVAILABLE");

    const leaking = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async () => ({
        ok: true,
        value: { sessionId: SESSION_ID, offset: 0, totalBytes: 0, eof: true, dataBase64: "", documentUri: "content://leak" },
      })),
    }));
    const leakingResult = await leaking.readSessionArchiveChunk({ sessionId: SESSION_ID, offset: 0, maxBytes: 16 });
    expect(leakingResult.ok).toBe(false);
    if (!leakingResult.ok) expect(leakingResult.error.code).toBe("SERVICE_UNAVAILABLE");
  });

  it("loadSessionArchiveBytes reassembles multiple chunks in order and stops at eof", async () => {
    const bytes = new Uint8Array([1, 2, 3, 4, 5, 6, 7]);
    const calls: Array<{ offset: number; maxBytes: number }> = [];
    const bridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async (request: { sessionId: string; offset: number; maxBytes: number }) => {
        calls.push({ offset: request.offset, maxBytes: request.maxBytes });
        const slice = bytes.slice(request.offset, request.offset + request.maxBytes);
        const nextOffset = request.offset + slice.length;
        return {
          ok: true,
          value: {
            sessionId: request.sessionId,
            offset: request.offset,
            totalBytes: bytes.length,
            eof: nextOffset >= bytes.length,
            dataBase64: Buffer.from(slice).toString("base64"),
          },
        };
      }),
    }));

    const result = await loadSessionArchiveBytes(bridge, SESSION_ID, { chunkSize: 3 });
    expect(result.ok).toBe(true);
    if (result.ok) {
      expect(Array.from(new Uint8Array(result.value))).toEqual(Array.from(bytes));
    }
    expect(calls).toEqual([
      { offset: 0, maxBytes: 3 },
      { offset: 3, maxBytes: 3 },
      { offset: 6, maxBytes: 3 },
    ]);
  });

  it("loadSessionArchiveBytes aborts before the next chunk and does not issue a further read", async () => {
    const controller = new AbortController();
    const calls: number[] = [];
    const bridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async (request: { sessionId: string; offset: number; maxBytes: number }) => {
        calls.push(request.offset);
        controller.abort();
        return {
          ok: true,
          value: {
            sessionId: request.sessionId,
            offset: request.offset,
            totalBytes: 6,
            eof: false,
            dataBase64: Buffer.from([1, 2, 3]).toString("base64"),
          },
        };
      }),
    }));

    const result = await loadSessionArchiveBytes(bridge, SESSION_ID, { chunkSize: 3, signal: controller.signal });
    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.code).toBe("CANCELLED");
      expectUuid(result.error.correlationId);
    }
    expect(calls).toEqual([0]);
  });

  it("loadSessionArchiveBytes rejects empty non-eof chunks and oversized archives", async () => {
    const emptyChunkBridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async (request: { sessionId: string; offset: number; maxBytes: number }) => ({
        ok: true,
        value: { sessionId: request.sessionId, offset: request.offset, totalBytes: 10, eof: false, dataBase64: "" },
      })),
    }));
    const empty = await loadSessionArchiveBytes(emptyChunkBridge, SESSION_ID, { chunkSize: 3 });
    expect(empty.ok).toBe(false);
    if (!empty.ok) {
      expect(empty.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(empty.error.correlationId);
    }

    const oversizedMetaBridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async (request: { sessionId: string; offset: number; maxBytes: number }) => ({
        ok: true,
        value: { sessionId: request.sessionId, offset: request.offset, totalBytes: MAX_ARCHIVE_TOTAL_BYTES + 1, eof: true, dataBase64: "AQI=" },
      })),
    }));
    const oversizedMeta = await loadSessionArchiveBytes(oversizedMetaBridge, SESSION_ID, { chunkSize: 3 });
    expect(oversizedMeta.ok).toBe(false);
    if (!oversizedMeta.ok) {
      expect(oversizedMeta.error.code).toBe("SERVICE_UNAVAILABLE");
      expectUuid(oversizedMeta.error.correlationId);
    }

    let chunkCall = 0;
    const quotaOverflowBridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async (request: { sessionId: string; offset: number; maxBytes: number }) => {
        chunkCall += 1;
        if (chunkCall === 1) {
          return {
            ok: true,
            value: {
              sessionId: request.sessionId,
              offset: request.offset,
              totalBytes: MAX_ARCHIVE_TOTAL_BYTES,
              eof: false,
              dataBase64: Buffer.alloc(MAX_ARCHIVE_CHUNK_BYTES, 1).toString("base64"),
            },
          };
        }
        // Force totalRead > totalBytes while each chunk stays <= MAX_ARCHIVE_CHUNK_BYTES
        return {
          ok: true,
          value: {
            sessionId: request.sessionId,
            offset: request.offset,
            totalBytes: MAX_ARCHIVE_CHUNK_BYTES,
            eof: false,
            dataBase64: Buffer.from([1, 2, 3]).toString("base64"),
          },
        };
      }),
    }));
    const tooLarge = await loadSessionArchiveBytes(quotaOverflowBridge, SESSION_ID, { chunkSize: MAX_ARCHIVE_CHUNK_BYTES });
    expect(tooLarge.ok).toBe(false);
    if (!tooLarge.ok) {
      expect(tooLarge.error.code).toBe("QUOTA_EXCEEDED");
      expectUuid(tooLarge.error.correlationId);
    }
  });

  it("loadSessionArchiveBytes surfaces UNAUTHORIZED without leaking details", async () => {
    const bridge = createLeafAndroidBridge(makePlugin({
      readSessionArchiveChunk: vi.fn(async () => ({
        ok: false,
        error: { code: "UNAUTHORIZED", correlationId: "00000000-0000-4000-8000-000000000099" },
      })),
    }));
    const result = await loadSessionArchiveBytes(bridge, SESSION_ID, { chunkSize: 3 });
    expect(result).toEqual({
      ok: false,
      error: { code: "UNAUTHORIZED", correlationId: "00000000-0000-4000-8000-000000000099" },
    });
  });

  it("validates app update status responses and rejects unexpected leaked fields", async () => {
    const plugin = makePlugin({
      getAppUpdateStatus: vi.fn(async () => ({
        ok: true,
        value: { version: "0.1.3-alpha", state: "ready", latestVersion: "0.1.4-alpha", releaseNotes: "UI polish" },
      })),
      checkAppUpdates: vi.fn(async () => ({
        ok: true,
        value: { version: "0.1.3-alpha", state: "downloading", latestVersion: "0.1.4-alpha", downloadedBytes: 1024, totalBytes: 4096 },
      })),
      installAppUpdate: vi.fn(async () => ({
        ok: true,
        value: { version: "0.1.3-alpha", state: "installing", latestVersion: "0.1.4-alpha" },
      })),
    });
    const bridge = createLeafAndroidBridge(plugin);

    const status = await bridge.getAppUpdateStatus();
    expect(status).toEqual({
      ok: true,
      value: { version: "0.1.3-alpha", state: "ready", latestVersion: "0.1.4-alpha", releaseNotes: "UI polish" },
    });
    const checking = await bridge.checkAppUpdates();
    expect(checking.ok).toBe(true);
    const installing = await bridge.installAppUpdate();
    expect(installing.ok).toBe(true);

    // Extra fields (like a raw APK path or URL) must be rejected fail-closed.
    const leakingBridge = createLeafAndroidBridge(makePlugin({
      getAppUpdateStatus: vi.fn(async () => ({
        ok: true,
        value: { version: "0.1.3-alpha", state: "ready", apkPath: "/data/cache/pending-update.apk" },
      })),
    }));
    const leaked = await leakingBridge.getAppUpdateStatus();
    expect(leaked.ok).toBe(false);
    if (!leaked.ok) expect(leaked.error.code).toBe("SERVICE_UNAVAILABLE");
  });
});
