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
});
