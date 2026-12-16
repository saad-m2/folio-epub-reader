import { useCallback, useEffect, useRef, useState } from "react";
import type { ReaderSelection } from "../../../src/renderer/reader-adapter";
import type { AndroidTranslationResultState } from "./AndroidTranslationPanel";
import { translationFailureCode, type LeafAndroidBridge, type TranslationProvidersSnapshot } from "./bridge/android-bridge";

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

  const show = useCallback((next: AndroidTranslationResultState | null) => {
    resultRef.current = next;
    setResult(next);
  }, []);

  const cancel = useCallback(() => {
    const requestId = requestRef.current;
    requestRef.current = null;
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
    close();
    selectionRef.current = undefined;
    setHasSelection(false);
    setSelectionTooLong(false);
    const interrupt = () => {
      if (resultRef.current?.kind !== "loading") return;
      cancel();
      show({ kind: "error", code: "cancelled" });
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
    if (!text || resultRef.current?.kind === "loading") return;
    cancel();
    const requestId = crypto.randomUUID();
    requestRef.current = requestId;
    show({ kind: "loading", provider: snapshot?.current ?? null });
    const response = await bridge.translateSelection({ sessionId, requestId, text });
    if (requestRef.current !== requestId) return;
    if (response.ok && response.value.requestId === requestId) {
      const { provider, fallback, text: translated, snapshot: updated } = response.value;
      onSnapshot(updated);
      show({ kind: "success", provider, fallback, text: translated });
      return;
    }
    show({ kind: "error", code: response.ok ? "service_error" : translationFailureCode(response.error.code) });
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

  return { hasSelection, selectionTooLong, result, resultRef, onSelection, onSelectionTooLong, translate, close, clearSelection, copy, copySelection };
}
