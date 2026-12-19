import React, { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AndroidConnectedDevicesPanel } from "../android/leaf-app/src/AndroidConnectedDevicesPanel";
import type {
  AndroidPeerLiveStatus,
  AndroidPeerStatus,
  LeafAndroidBridge,
  LeafBridgeResult,
} from "../android/leaf-app/src/bridge/android-bridge";

const ok = <T,>(value: T): LeafBridgeResult<T> => ({ ok: true, value });

async function flushMicrotasks(rounds = 8): Promise<void> {
  for (let i = 0; i < rounds; i += 1) {
    await act(async () => {
      await Promise.resolve();
    });
  }
}

describe("AndroidConnectedDevicesPanel post-pairing stability", () => {
  let root: Root;
  let container: HTMLDivElement;

  beforeEach(() => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    container = document.createElement("div");
    document.body.appendChild(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => {
      root.unmount();
    });
    container.remove();
    vi.unstubAllGlobals();
  });

  it("queries live status only once after pairing completes even when parent re-renders with new callbacks and peer arrays", async () => {
    const liveStatus: AndroidPeerLiveStatus = {
      online: true,
      pathType: "direct",
      serverDeviceName: "Laptop",
      librarySyncCapable: true,
      credentialSyncCapable: true,
      remoteOllamaCapable: true,
      remoteAnkiCapable: true,
    };

    const makeStatus = (): AndroidPeerStatus => ({
      running: true,
      identityError: false,
      endpointId: "b".repeat(64),
      settings: {
        librarySyncEnabled: true,
        credentialSyncEnabled: false,
        deviceName: "Phone",
      },
      // Always returns a fresh array reference like the native Capacitor bridge does.
      peers: [{
        endpointId: "a".repeat(64),
        deviceId: "11111111-1111-4111-8111-111111111111",
        deviceName: "Laptop",
        platform: "windows",
        pairedAt: 1000,
        lastSeenAt: 2000,
      }],
      pairing: {
        state: "completed",
        peerDeviceName: "Laptop",
        peerPlatform: "windows",
        peerEndpointId: "a".repeat(64),
      },
      liveStatus,
      pendingSync: {
        lastSyncAt: null,
        lastSyncSkippedCount: 0,
        clockSkewWarningMs: null,
        freshImportPrompts: [],
        legacyConflicts: [],
        editionMatchCandidates: [],
        activeSessionUpdates: [],
      },
    });

    const getPeerStatus = vi.fn(async () => ok(makeStatus()));
    const queryPeerLiveStatus = vi.fn(async () => ok(liveStatus));
    const bridge = {
      getPeerStatus,
      queryPeerLiveStatus,
    } as unknown as LeafAndroidBridge;

    // Wrapper that re-renders with a brand-new inline onSyncCompleted callback whenever notified.
    function Host(): React.ReactElement {
      const [, setTick] = React.useState(0);
      return React.createElement(AndroidConnectedDevicesPanel, {
        bridge,
        onSyncCompleted: async () => {
          setTick((n) => n + 1);
        },
      });
    }

    await act(async () => {
      root.render(React.createElement(Host));
    });
    await flushMicrotasks(12);

    expect(queryPeerLiveStatus).toHaveBeenCalledTimes(1);
    expect(container.textContent).toContain("Online · Direct");
  });

  it("browses books on paired laptop, requests a book, and supports hosting a pairing ticket", async () => {
    const laptopId = "a".repeat(64);
    const missingHash = "c".repeat(64);
    let downloaded = false;
    let pairingState: AndroidPeerStatus["pairing"] = { state: "idle" };
    let receivedBooksFolder = "Documents/Books";
    let receivedBooksCustomFolder = false;

    const makeStatus = (): AndroidPeerStatus => ({
      running: true,
      identityError: false,
      endpointId: "b".repeat(64),
      receivedBooksFolder,
      receivedBooksCustomFolder,
      settings: {
        librarySyncEnabled: true,
        credentialSyncEnabled: false,
        deviceName: "Tablet",
      },
      peers: [{
        endpointId: laptopId,
        deviceId: "11111111-1111-4111-8111-111111111111",
        deviceName: "Work Laptop",
        platform: "windows",
        pairedAt: 1000,
        lastSeenAt: 2000,
      }],
      pairing: pairingState,
      pendingSync: {
        lastSyncAt: 2000,
        lastSyncSkippedCount: 1,
        clockSkewWarningMs: null,
        freshImportPrompts: [],
        legacyConflicts: [],
        editionMatchCandidates: [],
        activeSessionUpdates: [],
      },
    });

    const makeCatalog = () => ({
      endpointId: laptopId,
      deviceName: "Work Laptop",
      platform: "windows",
      lastSyncedAt: 2000,
      books: [{
        peerEndpointId: laptopId,
        contentHash: missingHash,
        title: "Laptop Book",
        author: "Laptop Author",
        fileSizeBytes: 1_500_000,
        overallProgress: 0.4,
        lastOpenedAt: 2000,
        available: true,
        syncedAt: 2000,
        onThisDevice: downloaded,
      }],
    });

    const onSyncCompleted = vi.fn();
    const requestPeerBook = vi.fn(async () => {
      downloaded = true;
      return ok({
        outcome: "imported" as const,
        bookId: "77777777-7777-4777-8777-777777777777",
        title: "Laptop Book",
        author: "Laptop Author",
      });
    });
    const startPeerHostingPairing = vi.fn(async () => {
      pairingState = {
        state: "waiting_for_peer",
        ticket: `leaf-pair:v1:${"b".repeat(64)}:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`,
        expiresAt: Date.now() + 180_000,
      };
      return ok(makeStatus());
    });

    const chooseReceivedBooksDir = vi.fn(async () => {
      receivedBooksFolder = "Books";
      receivedBooksCustomFolder = true;
      return ok({ cancelled: false, status: makeStatus() });
    });

    const bridge = {
      getPeerStatus: vi.fn(async () => ok(makeStatus())),
      getPeerBookCatalog: vi.fn(async () => ok(makeCatalog())),
      refreshPeerBookCatalog: vi.fn(async () => ok(makeCatalog())),
      requestPeerBook,
      startPeerHostingPairing,
      chooseReceivedBooksDir,
    } as unknown as LeafAndroidBridge;

    await act(async () => {
      root.render(React.createElement(AndroidConnectedDevicesPanel, { bridge, onSyncCompleted }));
    });
    await flushMicrotasks(8);

    expect(container.textContent).toContain("Books on other devices");
    expect(container.textContent).toContain("Laptop Book");

    const requestBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Request book")!;
    await act(async () => requestBtn.click());
    await flushMicrotasks(8);

    expect(requestPeerBook).toHaveBeenCalledWith(laptopId, missingHash);
    expect(onSyncCompleted).toHaveBeenCalledOnce();
    expect(container.textContent).toContain('Downloaded "Laptop Book" from Work Laptop');
    expect(container.textContent).toContain("On this device");

    // Expand "Pair another device" and generate a pairing ticket for Phone <-> Tablet
    const showPairBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Show")!;
    await act(async () => showPairBtn.click());
    const hostBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Generate pairing ticket")!;
    await act(async () => hostBtn.click());
    await flushMicrotasks(4);

    expect(startPeerHostingPairing).toHaveBeenCalledOnce();
    expect(container.querySelector("textarea")?.value).toContain("leaf-pair:v1:");

    // Verify selecting custom received books folder (e.g. Books on tablet)
    expect(container.textContent).toContain("Documents/Books");
    const chooseFolderBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Choose folder…")!;
    await act(async () => chooseFolderBtn.click());
    await flushMicrotasks(4);
    expect(chooseReceivedBooksDir).toHaveBeenCalledOnce();
    expect(container.textContent).toContain("Received books will be saved to Books.");
  });
});
