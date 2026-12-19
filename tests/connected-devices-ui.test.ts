import React, { act, createRef } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { SettingsView } from "../src/renderer/settings";
import type { PeerCompanionStatusView } from "../src/main/peer-companion";

describe("Desktop Settings -> Connected Devices UI", () => {
  let root: Root;
  let container: HTMLDivElement;
  let status: PeerCompanionStatusView;

  beforeEach(async () => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    vi.stubGlobal("matchMedia", vi.fn(() => ({ matches: false })));
    status = {
      running: false,
      disabledByQualification: false,
      identityError: false,
      receivedBooksDir: "C:\\Users\\Test\\Documents\\Leaf Books",
      settings: {
        librarySyncEnabled: false,
        credentialSyncEnabled: false,
        remoteOllamaEnabled: false,
        remoteAnkiEnabled: false,
        preventIdleSleepOnAc: false,
        deviceName: "Workstation",
      },
      peers: [],
      pairing: { state: "idle" },
      pendingSync: {
        freshImportPrompts: [],
        legacyConflicts: [],
        editionMatchCandidates: [],
        activeSessionUpdates: [],
        lastSyncAt: null,
        lastSyncSkippedCount: 0,
        clockSkewWarningMs: null,
      },
      powerBlockerActive: false,
    };

    vi.stubGlobal("readerApi", {
      getPeerStatus: vi.fn(async () => ({ ok: true, value: status })),
      updatePeerSettings: vi.fn(async (patch: Record<string, unknown>) => {
        status = { ...status, running: true, settings: { ...status.settings, ...patch } as PeerCompanionStatusView["settings"] };
        return { ok: true, value: status };
      }),
      startPeerPairing: vi.fn(async () => {
        status = {
          ...status,
          running: true,
          pairing: {
            state: "waiting_for_peer",
            ticket: `leaf-pair:v1:${"a".repeat(64)}:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`,
            qrSvgDataUri: "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=",
            endpointId: "a".repeat(64),
            expiresAt: Date.now() + 180_000,
          },
        };
        return { ok: true, value: status.pairing };
      }),
      copyPairingTicket: vi.fn(async () => ({ ok: true, value: { copied: true } })),
      confirmPeerPairing: vi.fn(async () => {
        status = {
          ...status,
          pairing: { state: "completed", peerDeviceName: "Pixel 9", peerEndpointId: "b".repeat(64) },
          peers: [
            {
              endpointId: "b".repeat(64),
              deviceId: "11111111-1111-4111-8111-111111111111",
              deviceName: "Pixel 9",
              platform: "android",
              pairedAt: Date.now(),
              lastSeenAt: Date.now(),
              credentialSyncEnabled: false,
            },
          ],
        };
        return { ok: true, value: status.pairing };
      }),
      cancelPeerPairing: vi.fn(async () => ({ ok: true, value: { state: "idle" } })),
      unpairPeer: vi.fn(async () => {
        status = { ...status, peers: [] };
        return { ok: true, value: status };
      }),
      resetPeerIdentity: vi.fn(async () => ({ ok: true, value: status })),
      resolvePeerFreshImport: vi.fn(async () => ({ ok: true, value: status.pendingSync })),
      resolvePeerLegacyConflict: vi.fn(async () => ({ ok: true, value: status.pendingSync })),
      resolvePeerEditionCandidate: vi.fn(async () => ({ ok: true, value: status.pendingSync })),
      resolvePeerActiveSessionUpdate: vi.fn(async () => ({ ok: true, value: null })),
      getPeerBookCatalog: vi.fn(async (endpointId: string) => ({
        ok: true,
        value: {
          endpointId,
          deviceName: status.peers.find((p) => p.endpointId === endpointId)?.deviceName ?? "Peer",
          platform: "android",
          lastSyncedAt: null,
          books: [],
        },
      })),
      refreshPeerBookCatalog: vi.fn(async (endpointId: string) => ({
        ok: true,
        value: {
          endpointId,
          deviceName: status.peers.find((p) => p.endpointId === endpointId)?.deviceName ?? "Peer",
          platform: "android",
          lastSyncedAt: Date.now(),
          books: [],
        },
      })),
      requestPeerBook: vi.fn(async () => ({
        ok: true,
        value: {
          outcome: "imported",
          bookId: "99999999-9999-4999-8999-999999999999",
          title: "Remote Novel",
          author: "Remote Author",
          filePath: "C:\\Users\\Test\\Documents\\Leaf Books\\Remote Novel.epub",
        },
      })),
      chooseReceivedBooksDir: vi.fn(async () => ({ ok: true, value: { cancelled: true, status } })),
    });

    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
    await act(async () => root.render(React.createElement(SettingsView, {
      settings: {
        mode: "continuous",
        pageLayout: "single",
        appearance: { theme: "light", fontSize: 18, margin: 48, lineHeight: 1.55, paragraphSpacing: 0.75, fontFamily: "Liberation Sans Reader" },
      },
      fonts: [],
      persist: vi.fn(),
      downloadFont: vi.fn(),
      fontNotice: "",
      headingRef: createRef<HTMLHeadingElement>(),
    })));
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    vi.unstubAllGlobals();
  });

  it("renders Connected Devices toggles, offline SVG QR img, and mutual SAS confirmation", async () => {
    await act(async () => container.querySelector<HTMLButtonElement>("#settings-tab-devices")!.click());
    expect(container.textContent).toContain("Desktop Leaf must remain open");
    expect(container.textContent).toContain("Enable library sync");
    expect(container.textContent).toContain("Host remote Ollama translation");
    expect(container.textContent).toContain("Prevent idle sleep while plugged into AC power");

    const pairBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("#settings-panel-devices button"))
      .find((b) => b.textContent === "Pair device")!;
    await act(async () => pairBtn.click());

    const img = container.querySelector<HTMLImageElement>('#settings-panel-devices img[alt*="QR"]');
    expect(img?.getAttribute("src")).toMatch(/^data:image\/svg\+xml;base64,/);

    // Simulate peer connecting and advancing to awaiting_confirmation
    status = {
      ...status,
      pairing: {
        state: "awaiting_confirmation",
        sas: "120683",
        peerDeviceName: "Pixel 9",
        peerPlatform: "android",
        peerEndpointId: "b".repeat(64),
        expiresAt: Date.now() + 120_000,
      },
    };
    const copyBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("#settings-panel-devices button"))
      .find((b) => b.textContent === "Copy pairing ticket")!;
    await act(async () => copyBtn.click());
    expect(window.readerApi.copyPairingTicket).toHaveBeenCalledOnce();
  });

  it("browses books by paired device and requests a missing book", async () => {
    const phoneId = "b".repeat(64);
    const tabletId = "c".repeat(64);
    const missingHash = "d".repeat(64);
    const existingHash = "e".repeat(64);
    let downloaded = false;

    status = {
      ...status,
      running: true,
      settings: { ...status.settings, librarySyncEnabled: true },
      peers: [
        {
          endpointId: phoneId,
          deviceId: "11111111-1111-4111-8111-111111111111",
          deviceName: "Pixel 9",
          platform: "android",
          pairedAt: 1000,
          lastSeenAt: 2000,
          credentialSyncEnabled: false,
        },
        {
          endpointId: tabletId,
          deviceId: "22222222-2222-4222-8222-222222222222",
          deviceName: "Galaxy Tab",
          platform: "android",
          pairedAt: 500,
          lastSeenAt: 1500,
          credentialSyncEnabled: false,
        },
      ],
    };

    const makeCatalog = (endpointId: string) => ({
      endpointId,
      deviceName: endpointId === phoneId ? "Pixel 9" : "Galaxy Tab",
      platform: "android" as const,
      lastSyncedAt: Date.now(),
      books: endpointId === phoneId
        ? [
            {
              peerEndpointId: phoneId,
              contentHash: missingHash,
              title: "Phone Exclusive Book",
              author: "Author One",
              fileSizeBytes: 2 * 1024 * 1024,
              overallProgress: 0.25,
              lastOpenedAt: 2000,
              available: true,
              syncedAt: Date.now(),
              onThisDevice: downloaded,
            },
            {
              peerEndpointId: phoneId,
              contentHash: existingHash,
              title: "Shared Book",
              author: "Author Two",
              fileSizeBytes: 1024 * 1024,
              overallProgress: 0.5,
              lastOpenedAt: 1000,
              available: true,
              syncedAt: Date.now(),
              onThisDevice: true,
            },
          ]
        : [
            {
              peerEndpointId: tabletId,
              contentHash: "f".repeat(64),
              title: "Tablet Guide",
              author: "Author Three",
              fileSizeBytes: 512 * 1024,
              overallProgress: 0,
              lastOpenedAt: 1000,
              available: true,
              syncedAt: Date.now(),
              onThisDevice: false,
            },
          ],
    });

    const onLibraryChanged = vi.fn();
    vi.mocked(window.readerApi.getPeerBookCatalog).mockImplementation(async (endpointId: string) => ({
      ok: true,
      value: makeCatalog(endpointId),
    }));
    vi.mocked(window.readerApi.refreshPeerBookCatalog).mockImplementation(async (endpointId: string) => ({
      ok: true,
      value: makeCatalog(endpointId),
    }));
    vi.mocked(window.readerApi.requestPeerBook).mockImplementation(async () => {
      downloaded = true;
      return {
        ok: true,
        value: {
          outcome: "imported",
          bookId: "99999999-9999-4999-8999-999999999999",
          title: "Phone Exclusive Book",
          author: "Author One",
          filePath: "C:\\Users\\Test\\Documents\\Leaf Books\\Phone Exclusive Book.epub",
        },
      };
    });

    await act(async () => root.render(React.createElement(SettingsView, {
      settings: {
        mode: "continuous",
        pageLayout: "single",
        appearance: { theme: "light", fontSize: 18, margin: 48, lineHeight: 1.55, paragraphSpacing: 0.75, fontFamily: "Liberation Sans Reader" },
      },
      fonts: [],
      persist: vi.fn(),
      downloadFont: vi.fn(),
      fontNotice: "",
      headingRef: createRef<HTMLHeadingElement>(),
      onLibraryChanged,
    })));

    await act(async () => container.querySelector<HTMLButtonElement>("#settings-tab-devices")!.click());
    expect(container.textContent).toContain("Books on other devices");
    expect(container.textContent).toContain("Phone Exclusive Book");
    expect(container.textContent).toContain("Shared Book");
    expect(container.textContent).toContain("On this device");

    // Request the missing book from Pixel 9
    const requestBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("#settings-panel-devices button"))
      .find((b) => b.textContent === "Request book")!;
    await act(async () => requestBtn.click());
    expect(window.readerApi.requestPeerBook).toHaveBeenCalledWith(phoneId, missingHash);
    expect(onLibraryChanged).toHaveBeenCalledOnce();
    expect(container.textContent).toContain('Received "Phone Exclusive Book" from Pixel 9');

    // Switch device tab to Galaxy Tab
    const tabletTab = Array.from(container.querySelectorAll<HTMLButtonElement>('#settings-panel-devices [role="tab"]'))
      .find((b) => b.textContent?.includes("Galaxy Tab"))!;
    await act(async () => tabletTab.click());
    expect(container.textContent).toContain("Tablet Guide");
  });
});
