import React, { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  AndroidTranslationProviderSelect,
  AndroidTranslationResult,
  firstAvailableCloudProvider,
} from "../android/leaf-app/src/AndroidTranslationPanel";
import { useReaderTranslation } from "../android/leaf-app/src/use-reader-translation";
import type {
  LeafAndroidBridge,
  RemoteTranslationDeltaEvent,
  TranslationProvider,
  TranslationProvidersSnapshot,
  TranslationServiceId,
} from "../android/leaf-app/src/bridge/android-bridge";

function makeSnapshot(current: TranslationServiceId | null = "remote_ollama"): TranslationProvidersSnapshot {
  return {
    current,
    remoteOllamaAvailable: true,
    providers: [
      { provider: "microsoft", configured: true, availability: "available", credentialError: false },
      { provider: "zpk", configured: false, availability: "unknown", credentialError: false },
      { provider: "lara", configured: false, availability: "unknown", credentialError: false },
      { provider: "traduck", configured: false, availability: "unknown", credentialError: false },
      { provider: "deepl", configured: false, availability: "unknown", credentialError: false },
    ],
  };
}

describe("Android Remote Ollama streaming translation UX", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    vi.unstubAllGlobals();
  });

  it("streams tagged provisional deltas with Copy disabled until verified done:true, and ignores mismatched session/request deltas", async () => {
    const deltaListeners = new Set<(event: RemoteTranslationDeltaEvent) => void>();
    let resolveTranslate!: (value: Awaited<ReturnType<LeafAndroidBridge["translateSelection"]>>) => void;
    let capturedRequestId = "";
    const copySpy = vi.fn(async () => ({ ok: true as const, value: {} }));

    const bridge = {
      subscribeRemoteTranslationDelta(listener: (event: RemoteTranslationDeltaEvent) => void) {
        deltaListeners.add(listener);
        return () => deltaListeners.delete(listener);
      },
      translateSelection: vi.fn((req: { sessionId: string; requestId: string; text: string }) => {
        capturedRequestId = req.requestId;
        return new Promise<Awaited<ReturnType<LeafAndroidBridge["translateSelection"]>>>((resolve) => {
          resolveTranslate = resolve;
        });
      }),
      cancelTranslation: vi.fn(async () => ({ ok: true as const, value: {} })),
      copyTranslation: copySpy,
      copySelection: vi.fn(async () => ({ ok: true as const, value: {} })),
      listTranslationProviders: vi.fn(async () => ({ ok: true as const, value: makeSnapshot("remote_ollama") })),
    } as unknown as LeafAndroidBridge;

    const snapshot = makeSnapshot("remote_ollama");
    let hookApi!: ReturnType<typeof useReaderTranslation>;

    function Harness() {
      const api = useReaderTranslation(bridge, "session-A", snapshot, vi.fn());
      hookApi = api;
      return api.result
        ? React.createElement(AndroidTranslationResult, {
            state: api.result,
            onClose: api.close,
            onRetry: () => { void api.translate(); },
            onCopy: api.copy,
            fallbackCloudProvider: firstAvailableCloudProvider(snapshot),
            onSwitchToCloud: vi.fn(async () => true),
          })
        : null;
    }

    await act(async () => root.render(React.createElement(Harness)));
    await act(async () => {
      hookApi.onSelection({ text: "Guten Morgen", cfi: "epubcfi(/6/2!/4/2)", rects: [] });
    });

    // Trigger explicit translate (selection alone never submits).
    expect(bridge.translateSelection).not.toHaveBeenCalled();
    act(() => { void hookApi.translate(); });
    expect(bridge.translateSelection).toHaveBeenCalledTimes(1);
    expect(capturedRequestId).toBeTruthy();

    // Emit deltas for wrong session and wrong requestId — must be ignored!
    await act(async () => {
      for (const listener of deltaListeners) {
        listener({ sessionId: "session-WRONG", requestId: capturedRequestId, delta: "LEAK_WRONG_SESSION" });
        listener({ sessionId: "session-A", requestId: "req-WRONG", delta: "LEAK_WRONG_REQ" });
      }
    });
    expect(container.textContent).not.toContain("LEAK_WRONG_SESSION");
    expect(container.textContent).not.toContain("LEAK_WRONG_REQ");

    // Emit valid provisional streaming deltas.
    await act(async () => {
      for (const listener of deltaListeners) {
        listener({ sessionId: "session-A", requestId: capturedRequestId, delta: "Good " });
        listener({ sessionId: "session-A", requestId: capturedRequestId, delta: "morning" });
      }
    });
    expect(container.textContent).toContain("Good morning");
    expect(container.textContent).toContain("provisional until complete");

    // Copy button MUST be disabled during provisional streaming and hookApi.copy() must return false.
    const streamingCopyBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Copy");
    expect(streamingCopyBtn?.disabled).toBe(true);
    expect(await hookApi.copy()).toBe(false);
    expect(copySpy).not.toHaveBeenCalled();

    // Now resolve with verified done:true final output.
    await act(async () => {
      resolveTranslate({
        ok: true,
        value: {
          requestId: capturedRequestId,
          provider: "remote_ollama",
          fallback: false,
          text: "Good morning.",
          snapshot,
        },
      });
    });

    const finalCopyBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Copy");
    expect(finalCopyBtn?.disabled).toBe(false);
    expect(container.textContent).toContain("Good morning.");
    expect(await hookApi.copy()).toBe(true);
    expect(copySpy).toHaveBeenCalledTimes(1);
  });

  it("discards provisional streaming text immediately on MODEL_UNEXPECTED_RELOAD and offers 1-tap cloud switch without silent resubmission", async () => {
    const deltaListeners = new Set<(event: RemoteTranslationDeltaEvent) => void>();
    let resolveTranslate!: (value: Awaited<ReturnType<LeafAndroidBridge["translateSelection"]>>) => void;
    let capturedRequestId = "";
    const switchCloudSpy = vi.fn(async (_provider: TranslationProvider) => true);

    const bridge = {
      subscribeRemoteTranslationDelta(listener: (event: RemoteTranslationDeltaEvent) => void) {
        deltaListeners.add(listener);
        return () => deltaListeners.delete(listener);
      },
      translateSelection: vi.fn((req: { sessionId: string; requestId: string; text: string }) => {
        capturedRequestId = req.requestId;
        return new Promise<Awaited<ReturnType<LeafAndroidBridge["translateSelection"]>>>((resolve) => {
          resolveTranslate = resolve;
        });
      }),
      cancelTranslation: vi.fn(async () => ({ ok: true as const, value: {} })),
      copyTranslation: vi.fn(async () => ({ ok: true as const, value: {} })),
      copySelection: vi.fn(async () => ({ ok: true as const, value: {} })),
      listTranslationProviders: vi.fn(async () => ({ ok: true as const, value: makeSnapshot("remote_ollama") })),
    } as unknown as LeafAndroidBridge;

    const snapshot = makeSnapshot("remote_ollama");
    let hookApi!: ReturnType<typeof useReaderTranslation>;

    function Harness() {
      const api = useReaderTranslation(bridge, "session-B", snapshot, vi.fn());
      hookApi = api;
      return api.result
        ? React.createElement(AndroidTranslationResult, {
            state: api.result,
            onClose: api.close,
            onRetry: () => { void api.translate(); },
            onCopy: api.copy,
            fallbackCloudProvider: firstAvailableCloudProvider(snapshot),
            onSwitchToCloud: switchCloudSpy,
          })
        : null;
    }

    await act(async () => root.render(React.createElement(Harness)));
    await act(async () => {
      hookApi.onSelection({ text: "Der lange Satz", cfi: "epubcfi(/6/2!/4/4)", rects: [] });
    });
    act(() => { void hookApi.translate(); });

    await act(async () => {
      for (const listener of deltaListeners) {
        listener({ sessionId: "session-B", requestId: capturedRequestId, delta: "PARTIAL_PROVISIONAL_TOKEN" });
      }
    });
    expect(container.textContent).toContain("PARTIAL_PROVISIONAL_TOKEN");

    // Server reports MODEL_UNEXPECTED_RELOAD mid-stream.
    await act(async () => {
      resolveTranslate({
        ok: false,
        error: { code: "MODEL_UNEXPECTED_RELOAD", correlationId: "00000000-0000-4000-8000-000000000001" },
      });
    });

    // Provisional token MUST be completely gone!
    expect(container.textContent).not.toContain("PARTIAL_PROVISIONAL_TOKEN");
    expect(container.textContent).toContain("reloaded mid-translation");

    // 1-tap Switch to Microsoft Translator switches provider WITHOUT silently resubmitting selection!
    const switchBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent?.includes("Switch to Microsoft Translator"));
    expect(switchBtn).toBeTruthy();
    await act(async () => switchBtn!.click());
    expect(switchCloudSpy).toHaveBeenCalledWith("microsoft");
    // Still only the original 1 translateSelection call — never auto-resubmitted!
    expect(bridge.translateSelection).toHaveBeenCalledTimes(1);
    expect(container.textContent).toContain("Switched to Microsoft Translator. Press Retry to translate.");
  });

  it("cancels active stream and clears provisional buffer on pagehide", async () => {
    const deltaListeners = new Set<(event: RemoteTranslationDeltaEvent) => void>();
    let capturedRequestId = "";
    const cancelSpy = vi.fn(async () => ({ ok: true as const, value: {} }));

    const bridge = {
      subscribeRemoteTranslationDelta(listener: (event: RemoteTranslationDeltaEvent) => void) {
        deltaListeners.add(listener);
        return () => deltaListeners.delete(listener);
      },
      translateSelection: vi.fn((req: { sessionId: string; requestId: string; text: string }) => {
        capturedRequestId = req.requestId;
        return new Promise(() => { /* stays pending */ });
      }),
      cancelTranslation: cancelSpy,
      copyTranslation: vi.fn(async () => ({ ok: true as const, value: {} })),
      copySelection: vi.fn(async () => ({ ok: true as const, value: {} })),
      listTranslationProviders: vi.fn(async () => ({ ok: true as const, value: makeSnapshot("remote_ollama") })),
    } as unknown as LeafAndroidBridge;

    const snapshot = makeSnapshot("remote_ollama");
    let hookApi!: ReturnType<typeof useReaderTranslation>;

    function Harness() {
      const api = useReaderTranslation(bridge, "session-C", snapshot, vi.fn());
      hookApi = api;
      return api.result
        ? React.createElement(AndroidTranslationResult, {
            state: api.result,
            onClose: api.close,
            onRetry: () => { void api.translate(); },
            onCopy: api.copy,
          })
        : null;
    }

    await act(async () => root.render(React.createElement(Harness)));
    await act(async () => {
      hookApi.onSelection({ text: "Hallo", cfi: "epubcfi(/6/2!/4/6)", rects: [] });
    });
    act(() => { void hookApi.translate(); });
    await act(async () => {
      for (const listener of deltaListeners) {
        listener({ sessionId: "session-C", requestId: capturedRequestId, delta: "PROVISIONAL_WIPED_ON_HIDE" });
      }
    });
    expect(container.textContent).toContain("PROVISIONAL_WIPED_ON_HIDE");

    await act(async () => {
      window.dispatchEvent(new Event("pagehide"));
    });
    expect(cancelSpy).toHaveBeenCalledWith({ sessionId: "session-C", requestId: capturedRequestId });
    expect(container.textContent).not.toContain("PROVISIONAL_WIPED_ON_HIDE");
  });

  it("renders Load on Laptop when unloaded and only Unload on Laptop once loaded", async () => {
    const loadSpy = vi.fn(async () => {});
    const unloadSpy = vi.fn(async () => {});
    const snapshot = makeSnapshot("remote_ollama");

    await act(async () =>
      root.render(
        React.createElement(AndroidTranslationProviderSelect, {
          snapshot,
          onChoose: vi.fn(async () => true),
          remoteLiveStatus: {
            online: true,
            pathType: "direct",
            librarySyncCapable: true,
            credentialSyncCapable: false,
            remoteOllamaCapable: true,
            ollamaState: "unloaded",
          },
          onLoadRemoteOllama: loadSpy,
          onUnloadRemoteOllama: unloadSpy,
        }),
      ),
    );

    expect(container.textContent).toContain("Laptop online (Direct) · Model not loaded");
    const loadBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Load on Laptop");
    const hiddenUnloadBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Unload on Laptop");
    expect(loadBtn).toBeTruthy();
    expect(hiddenUnloadBtn).toBeUndefined();
    await act(async () => loadBtn!.click());
    expect(loadSpy).toHaveBeenCalledOnce();

    await act(async () =>
      root.render(
        React.createElement(AndroidTranslationProviderSelect, {
          snapshot,
          onChoose: vi.fn(async () => true),
          remoteLiveStatus: {
            online: true,
            pathType: "direct",
            librarySyncCapable: true,
            credentialSyncCapable: false,
            remoteOllamaCapable: true,
            ollamaState: "loaded",
          },
          onLoadRemoteOllama: loadSpy,
          onUnloadRemoteOllama: unloadSpy,
        }),
      ),
    );

    expect(container.textContent).toContain("Laptop online (Direct) · Model loaded");
    const hiddenLoadBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Load on Laptop");
    const unloadBtn = Array.from(container.querySelectorAll<HTMLButtonElement>("button"))
      .find((b) => b.textContent === "Unload on Laptop");
    expect(hiddenLoadBtn).toBeUndefined();
    expect(unloadBtn).toBeTruthy();
    await act(async () => unloadBtn!.click());
    expect(unloadSpy).toHaveBeenCalledOnce();
  });
});
