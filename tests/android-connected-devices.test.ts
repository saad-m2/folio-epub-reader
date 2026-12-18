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
});
