import { useCallback, useEffect, useRef, useState } from "react";
import type { ReaderSelection } from "../../../src/renderer/reader-adapter";
import type { AndroidTranslationResultState } from "./AndroidTranslationPanel";
import {
  translationFailureCode,
  type LeafAndroidBridge,
  type TranslationProvidersSnapshot,
  type TranslationServiceId,
} from "./bridge/android-bridge";

const MAX_PROVISIONAL_STREAM_CHARS = 20_000;

export function useReaderTranslation(
  bridge: LeafAndroidBridge,
  sessionId: string,
  snapshot: TranslationProvidersSnapshot | null,
  onSnapshot: (snapshot: TranslationProvidersSnapshot) => void,
) {
  const selectionRef = useRef<ReaderSelection>();
  const [hasSelection, setHasSelection] = useState(false);
  const [selectionTooLong, setSelectionTooLong] = useState(false);
  const [result, setResult] = useState<AndroidTranslationResultState | null>(null);
  const resultRef = useRef<AndroidTranslationResultState | null>(null);
  const requestRef = useRef<string | null>(null);
  const activeProviderRef = useRef<TranslationServiceId | null>(null);
  const provisionalBufferRef = useRef("");

  const show = useCallback((next: AndroidTranslationResultState | null) => {
    if (next?.kind !== "streaming") {
      provisionalBufferRef.current = "";
    }
    resultRef.current = next;
    setResult(next);
  }, []);

  const cancel = useCallback(() => {
    const requestId = requestRef.current;
    requestRef.current = null;
    activeProviderRef.current = null;
    provisionalBufferRef.current = "";
    if (requestId) void bridge.cancelTranslation({ sessionId, requestId });
  }, [bridge, sessionId]);

  const close = useCallback(() => {
    cancel();
    show(null);
  }, [cancel, show]);

  const clearSelection = useCallback(() => {
    selectionRef.current = undefined;
    setHasSelection(false);
    setSelectionTooLong(false);
    close();
  }, [close]);

  const onSelection = useCallback((selection: ReaderSelection | undefined) => {
    const previous = selectionRef.current;
    if (previous?.text === selection?.text && previous?.cfi === selection?.cfi) return;
    selectionRef.current = selection;
    setHasSelection(Boolean(selection));
    setSelectionTooLong(false);
    close();
  }, [close]);

  const onSelectionTooLong = useCallback(() => setSelectionTooLong(true), []);

  useEffect(() => {
    if (!selectionTooLong) return;
    const timer = window.setTimeout(() => setSelectionTooLong(false), 4500);
    return () => window.clearTimeout(timer);
  }, [selectionTooLong]);

  useEffect(() => {
    if (typeof bridge.subscribeRemoteTranslationDelta !== "function") return;
    return bridge.subscribeRemoteTranslationDelta((event) => {
      if (event.sessionId !== sessionId) return;
      if (!requestRef.current || event.requestId !== requestRef.current) return;
      const currentKind = resultRef.current?.kind;
      if (currentKind !== "loading" && currentKind !== "streaming") return;
      if (!event.delta) return;
      const combined = provisionalBufferRef.current + event.delta;
      provisionalBufferRef.current = combined.length > MAX_PROVISIONAL_STREAM_CHARS
        ? combined.slice(0, MAX_PROVISIONAL_STREAM_CHARS)
        : combined;
      show({
        kind: "streaming",
        provider: activeProviderRef.current ?? "remote_ollama",
        text: provisionalBufferRef.current,
      });
    });
  }, [bridge, sessionId, show]);

  useEffect(() => {
    close();
    selectionRef.current = undefined;
    setHasSelection(false);
    setSelectionTooLong(false);
    const interrupt = () => {
      const kind = resultRef.current?.kind;
      if (kind !== "loading" && kind !== "streaming") return;
      const failedProvider = activeProviderRef.current;
      cancel();
      show({ kind: "error", code: "cancelled", failedProvider });
    };
    const onVisibility = () => {
      if (document.visibilityState === "hidden") interrupt();
    };
    document.addEventListener("visibilitychange", onVisibility);
    window.addEventListener("pagehide", interrupt);
    return () => {
      cancel();
      document.removeEventListener("visibilitychange", onVisibility);
      window.removeEventListener("pagehide", interrupt);
    };
  }, [cancel, close, show]);

  async function translate(): Promise<void> {
    const text = selectionRef.current?.text;
    const kind = resultRef.current?.kind;
    if (!text || kind === "loading" || kind === "streaming") return;
    cancel();
    const requestId = crypto.randomUUID();
    const currentProvider = snapshot?.current ?? null;
    requestRef.current = requestId;
    activeProviderRef.current = currentProvider;
    provisionalBufferRef.current = "";
    show({ kind: "loading", provider: currentProvider });
    const response = await bridge.translateSelection({ sessionId, requestId, text });
    if (requestRef.current !== requestId) return;
    if (response.ok && response.value.requestId === requestId) {
      const { provider, fallback, text: translated, snapshot: updated } = response.value;
      onSnapshot(updated);
      show({ kind: "success", provider, fallback, text: translated });
      return;
    }
    // Discard any provisional streaming tokens immediately on failure (including MODEL_UNEXPECTED_RELOAD).
    provisionalBufferRef.current = "";
    show({
      kind: "error",
      code: response.ok ? "service_error" : translationFailureCode(response.error.code),
      failedProvider: currentProvider,
    });
    const refreshed = await bridge.listTranslationProviders();
    if (requestRef.current === requestId && refreshed.ok) onSnapshot(refreshed.value);
  }

  async function copy(): Promise<boolean> {
    const requestId = requestRef.current;
    if (!requestId || resultRef.current?.kind !== "success") return false;
    const response = await bridge.copyTranslation({ sessionId, requestId });
    return requestRef.current === requestId && response.ok;
  }

  async function copySelection(): Promise<boolean> {
    const text = selectionRef.current?.text;
    if (!text) return false;
    const response = await bridge.copySelection({ sessionId, text });
    return response.ok;
  }

  function getSelection(): ReaderSelection | undefined {
    return selectionRef.current;
  }

  return { hasSelection, selectionTooLong, result, resultRef, getSelection, onSelection, onSelectionTooLong, translate, close, clearSelection, copy, copySelection };
}
