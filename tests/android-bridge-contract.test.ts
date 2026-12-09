import { describe, expect, it, vi } from "vitest";
import {
  createLeafAndroidBridge,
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
  const base: LeafBridgePlugin = {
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
          fontFamily: "Georgia",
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
          fontId: "georgia",
          familyName: "Georgia",
          sourceKind: "bundled",
          installedAt: 100,
        },
      ],
    })),
    getGuardStats: vi.fn(async () => ({
      ok: true,
      value: { blockedNavigations: 2, blockedResources: 3, blockedDownloads: 1 },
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
  };
  return { ...base, ...overrides };
}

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
    expect(fonts).toEqual({
      ok: true,
      value: [{ fontId: "georgia", familyName: "Georgia", sourceKind: "bundled", installedAt: 100 }],
    });

    const guard = await bridge.getGuardStats();
    expect(guard).toEqual({
      ok: true,
      value: { blockedNavigations: 2, blockedResources: 3, blockedDownloads: 1 },
    });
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
});
