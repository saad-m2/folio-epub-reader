import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties } from "react";
import type { Appearance, PageLayout, ReaderLocation, ReaderMode } from "../../../src/shared/contracts";
import { ReaderAdapter, type ReaderFontProvider, type ReaderInteraction, type ReaderSelection, type ReaderSnapshot, type TocItem } from "../../../src/renderer/reader-adapter";
import {
  loadSessionArchiveBytes,
  type AndroidFontRecord,
  type AndroidLibraryBook,
  type AndroidOpenSessionResponse,
  type AndroidPeerLiveStatus,
  type LeafAndroidBridge,
  type Settings,
  type TranslationProvidersSnapshot,
  type TranslationServiceId,
} from "./bridge/android-bridge";
import {
  DEFAULT_ANDROID_APPEARANCE,
  SPREAD_BREAKPOINT_PX,
  computeReaderStatus,
  flattenToc,
  normalizeReaderSettings,
  resolveEffectiveAppearance,
  resolveEffectivePageLayout,
  shouldTriggerViewportReflow,
  type NormalizedReaderSettings,
} from "./reader-layout";
import { AndroidAppearancePanel } from "./AndroidAppearancePanel";
import { AndroidAnkiSheet } from "./AndroidAnkiSheet";
import {
  AndroidTranslationProviderSelect,
  AndroidTranslationResult,
  firstAvailableCloudProvider,
} from "./AndroidTranslationPanel";
import { useReaderTranslation } from "./use-reader-translation";
import { appearanceColors } from "../../../src/renderer/appearance";

export interface ReaderAdapterLike {
  open(input: { archiveBytes: ArrayBuffer; mode: ReaderMode; pageLayout?: PageLayout; appearance: Appearance; initialLocation?: ReaderLocation }): Promise<ReaderSnapshot>;
  close(): Promise<void>;
  goTo(location: ReaderLocation): Promise<ReaderSnapshot>;
  goToProgress?(fraction: number): Promise<ReaderSnapshot>;
  setMode(mode: ReaderMode, appearance: Appearance, pageLayout?: PageLayout): Promise<ReaderSnapshot>;
  setPageLayout(pageLayout: PageLayout, appearance: Appearance): Promise<ReaderSnapshot>;
  applyAppearance(appearance: Appearance): Promise<ReaderSnapshot>;
  reflow(appearance: Appearance): Promise<ReaderSnapshot>;
  next(): Promise<void>;
  previous(): Promise<void>;
  captureLocation(): ReaderLocation;
  clearSelection?(): void;
  subscribe(listener: (snapshot: ReaderSnapshot) => void): () => void;
  subscribeInteraction(listener: (interaction: ReaderInteraction) => void): () => void;
  subscribeSelection?(listener: (selection: ReaderSelection | undefined) => void): () => void;
  subscribeSelectionTooLong?(listener: () => void): () => void;
}

type ActiveSheet = "toc" | "settings" | "anki" | null;

export interface AndroidReaderViewProps {
  bridge: LeafAndroidBridge;
  book: AndroidLibraryBook;
  session: AndroidOpenSessionResponse;
  settings: Settings | null;
  browseLabel: string;
  onBack: () => void | Promise<void>;
  onSettingsChange: (next: Settings) => void;
  onProgressSaved: (bookId: string, overallProgress: number) => void;
  onSessionInvalidated: (bookId: string, message: string) => void;
  onRegisterReaderBackHandler?: (handler: (() => boolean) | null) => void;
  adapterFactory?: (host: HTMLElement) => ReaderAdapterLike;
  fonts: readonly AndroidFontRecord[];
  downloadingFontId: string | null;
  fontError: string | null;
  onDownloadFont: (fontId: string) => Promise<void>;
  fontProvider?: ReaderFontProvider;
  translationSnapshot: TranslationProvidersSnapshot | null;
  onTranslationSnapshot: (snapshot: TranslationProvidersSnapshot) => void;
  onChooseTranslationProvider: (provider: TranslationServiceId) => Promise<boolean>;
  remoteLiveStatus?: AndroidPeerLiveStatus | null;
  remoteBusy?: boolean;
  remoteError?: string | null;
  onRefreshRemoteStatus?: () => Promise<void>;
  onLoadRemoteOllama?: () => Promise<void>;
  onUnloadRemoteOllama?: () => Promise<void>;
}

const SAVE_DEBOUNCE_MS = 500;
const RESIZE_DEBOUNCE_MS = 150;

function isSameSettings(a: Settings, b: Settings): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}

function focusableElements(root: HTMLElement | null): HTMLElement[] {
  if (!root) return [];
  const selector = 'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';
  return Array.from(root.querySelectorAll<HTMLElement>(selector)).filter((el) => {
    if (el.getAttribute("aria-hidden") === "true") return false;
    const style = window.getComputedStyle(el);
    return style.display !== "none" && style.visibility !== "hidden";
  });
}

function trapFocus(event: KeyboardEvent, container: HTMLElement | null): void {
  if (event.key !== "Tab" || !container) return;
  const items = focusableElements(container);
  if (items.length === 0) {
    event.preventDefault();
    container.focus();
    return;
  }
  const first = items[0];
  const last = items[items.length - 1];
  const active = document.activeElement as HTMLElement | null;
  if (event.shiftKey) {
    if (active === first || !container.contains(active)) {
      event.preventDefault();
      last.focus();
    }
  } else if (active === last) {
    event.preventDefault();
    first.focus();
  }
}

function TocTree(props: {
  items: TocItem[];
  activeNavId?: string;
  depth?: number;
  onSelect: (item: TocItem) => void;
}): JSX.Element {
  const depth = props.depth ?? 0;
  return (
    <ul className="toc-tree">
      {props.items.map((item) => {
        const active = item.id === props.activeNavId;
        return (
          <li key={item.id} className="toc-node">
            <button
              type="button"
              aria-current={active ? "location" : undefined}
              data-depth={String(depth)}
              className={["toc-item", active ? "active" : ""].filter(Boolean).join(" ")}
              style={{ paddingLeft: `${12 + depth * 18}px` } as CSSProperties}
              onClick={() => props.onSelect(item)}
            >
              {item.label || "Untitled section"}
            </button>
            {item.children?.length ? (
              <TocTree items={item.children} activeNavId={props.activeNavId} depth={depth + 1} onSelect={props.onSelect} />
            ) : null}
          </li>
        );
      })}
    </ul>
  );
}

export function AndroidReaderView(props: AndroidReaderViewProps): JSX.Element {
  const {
    bridge,
    book,
    session,
    settings,
    browseLabel,
    onBack,
    onSettingsChange,
    onProgressSaved,
    onSessionInvalidated,
    onRegisterReaderBackHandler,
    adapterFactory,
    fonts,
    downloadingFontId,
    fontError,
    onDownloadFont,
    fontProvider,
    translationSnapshot,
    onTranslationSnapshot,
    onChooseTranslationProvider,
    remoteLiveStatus = null,
    remoteBusy = false,
    remoteError = null,
    onRefreshRemoteStatus,
    onLoadRemoteOllama,
    onUnloadRemoteOllama,
  } = props;
  const fallbackCloudProvider = useMemo(
    () => firstAvailableCloudProvider(translationSnapshot),
    [translationSnapshot],
  );
  const translation = useReaderTranslation(bridge, session.sessionId, translationSnapshot, onTranslationSnapshot);
  const { resultRef: translationResultRef, close: closeTranslation, clearSelection: clearTranslationSelection } = translation;
  const normalized = useMemo(() => normalizeReaderSettings(settings), [settings]);
  const [snapshot, setSnapshot] = useState<ReaderSnapshot | null>(null);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [chromeVisible, setChromeVisible] = useState(true);
  const [activeSheet, setActiveSheet] = useState<ActiveSheet>(null);
  const [ankiDraft, setAnkiDraft] = useState<{ word: string; context: string }>({ word: "", context: "" });
  const [viewportWidth, setViewportWidth] = useState<number>(typeof window !== "undefined" ? window.innerWidth : 390);
  const [localSettings, setLocalSettings] = useState<NormalizedReaderSettings>(() => normalizeReaderSettings(settings));
  const [marginClamped, setMarginClamped] = useState(false);
  const [scrubDraft, setScrubDraft] = useState<number | null>(null);
  const [selectionCopyNotice, setSelectionCopyNotice] = useState<string | null>(null);
  const [syncBanner, setSyncBanner] = useState<{ bookId: string; overallProgress: number } | null>(null);
  const [syncBannerBusy, setSyncBannerBusy] = useState(false);
  const [systemDark, setSystemDark] = useState<boolean>(
    typeof window !== "undefined" && typeof window.matchMedia === "function"
      ? window.matchMedia("(prefers-color-scheme: dark)").matches
      : true,
  );

  const stageRef = useRef<HTMLDivElement | null>(null);
  const translateButtonRef = useRef<HTMLButtonElement | null>(null);
  const translationSheetRef = useRef<HTMLDivElement | null>(null);
  const selectionCopyTimerRef = useRef<number | null>(null);
  const topbarRef = useRef<HTMLElement | null>(null);
  const bottombarRef = useRef<HTMLElement | null>(null);
  const adapterRef = useRef<ReaderAdapterLike | null>(null);
  const snapshotRef = useRef<ReaderSnapshot | null>(null);
  const saveTimerRef = useRef<number | null>(null);
  const resizeTimerRef = useRef<number | null>(null);
  const prevSizeRef = useRef<{ width: number; height: number }>({ width: 0, height: 0 });
  const lastAppliedLayoutRef = useRef<PageLayout>(resolveEffectivePageLayout(normalized.mode, normalized.pageLayout, viewportWidth));
  const lastAppliedMarginRef = useRef<number>(localSettings.appearance.margin);
  const settingsRef = useRef<NormalizedReaderSettings>(localSettings);
  const activeSheetRef = useRef<ActiveSheet>(null);
  const sessionRef = useRef(session);
  const tocTriggerRef = useRef<HTMLButtonElement | null>(null);
  const ankiTriggerRef = useRef<HTMLButtonElement | null>(null);
  const settingsTriggerRef = useRef<HTMLButtonElement | null>(null);
  const tocDialogRef = useRef<HTMLDivElement | null>(null);
  const ankiDialogRef = useRef<HTMLDivElement | null>(null);
  const settingsDialogRef = useRef<HTMLDivElement | null>(null);
  const openingRef = useRef(false);
  const installedFamilies = useMemo(() => fonts.filter((font) => font.installed).map((font) => font.familyName), [fonts]);
  const installedFamiliesRef = useRef(installedFamilies);
  useEffect(() => { installedFamiliesRef.current = installedFamilies; }, [installedFamilies]);

  const dismissTranslation = useCallback(() => {
    const restoreFocus = translationSheetRef.current?.contains(document.activeElement);
    clearTranslationSelection();
    adapterRef.current?.clearSelection?.();
    if (restoreFocus) {
      window.setTimeout(() => stageRef.current?.focus({ preventScroll: true }), 0);
    }
  }, [clearTranslationSelection]);

  const showSelectionCopyNotice = useCallback((message: string) => {
    if (selectionCopyTimerRef.current !== null) {
      window.clearTimeout(selectionCopyTimerRef.current);
    }
    setSelectionCopyNotice(message);
    selectionCopyTimerRef.current = window.setTimeout(() => {
      selectionCopyTimerRef.current = null;
      setSelectionCopyNotice(null);
    }, 2000);
  }, []);

  const handleOpenAnkiFromSelection = useCallback(() => {
    const sel = translation.getSelection();
    if (!sel) return;
    setAnkiDraft({
      word: sel.text.trim().slice(0, 300),
      context: (sel.context ?? "").trim().slice(0, 6000),
    });
    clearTranslationSelection();
    adapterRef.current?.clearSelection?.();
    setChromeVisible(true);
    setActiveSheet("anki");
  }, [clearTranslationSelection, translation]);

  const handleCopySelection = useCallback(async () => {
    const ok = await translation.copySelection();
    if (ok) {
      clearTranslationSelection();
      adapterRef.current?.clearSelection?.();
      showSelectionCopyNotice("Copied to clipboard.");
    } else {
      showSelectionCopyNotice("Couldn't copy selection.");
    }
  }, [clearTranslationSelection, showSelectionCopyNotice, translation]);

  useEffect(() => () => {
    if (selectionCopyTimerRef.current !== null) {
      window.clearTimeout(selectionCopyTimerRef.current);
      selectionCopyTimerRef.current = null;
    }
  }, []);

  useEffect(() => {
    if (translation.hasSelection || translation.result) {
      if (selectionCopyTimerRef.current !== null) {
        window.clearTimeout(selectionCopyTimerRef.current);
        selectionCopyTimerRef.current = null;
      }
      setSelectionCopyNotice(null);
    }
  }, [translation.hasSelection, translation.result]);

  useEffect(() => { sessionRef.current = session; }, [session]);
  useEffect(() => { settingsRef.current = localSettings; }, [localSettings]);
  useEffect(() => { activeSheetRef.current = activeSheet; }, [activeSheet]);
  useEffect(() => {
    if (activeSheet === "settings" && translationSnapshot?.current === "remote_ollama" && onRefreshRemoteStatus) {
      void onRefreshRemoteStatus();
    }
  }, [activeSheet, translationSnapshot?.current, onRefreshRemoteStatus]);

  useEffect(() => {
    if (typeof bridge.getPeerStatus !== "function") return;
    let cancelled = false;
    const poll = async () => {
      try {
        const res = await bridge.getPeerStatus?.();
        if (cancelled || !res?.ok) return;
        const match = res.value.pendingSync.activeSessionUpdates.find((u) => u.bookId === book.id) ?? null;
        setSyncBanner((prev) => {
          if (!match) return null;
          if (prev && prev.bookId === match.bookId && prev.overallProgress === match.overallProgress) return prev;
          return { bookId: match.bookId, overallProgress: match.overallProgress };
        });
      } catch {
        // Best-effort poll.
      }
    };
    void poll();
    const onVisible = () => {
      if (document.visibilityState === "visible") void poll();
    };
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      cancelled = true;
      document.removeEventListener("visibilitychange", onVisible);
    };
  }, [book.id, bridge]);

  const resolveSyncBanner = useCallback(async (jumpToRemote: boolean) => {
    if (!syncBanner || syncBannerBusy || typeof bridge.resolvePeerActiveSessionUpdate !== "function") return;
    setSyncBannerBusy(true);
    try {
      const res = await bridge.resolvePeerActiveSessionUpdate(syncBanner.bookId, jumpToRemote);
      setSyncBanner(null);
      if (jumpToRemote && res.ok && res.value.locator && adapterRef.current) {
        const nextSnap = await adapterRef.current.goTo(res.value.locator);
        setSnapshot(nextSnap);
        onProgressSaved(book.id, res.value.overallProgress ?? nextSnap.overallProgress);
      }
    } finally {
      setSyncBannerBusy(false);
    }
  }, [book.id, bridge, onProgressSaved, syncBanner, syncBannerBusy]);
  useEffect(() => { snapshotRef.current = snapshot; }, [snapshot]);
  useEffect(() => {
    const next = normalizeReaderSettings(settings);
    setLocalSettings((prev) => (isSameSettings(prev, next) ? prev : next));
  }, [settings]);

  const effectiveLayout = useMemo(
    () => resolveEffectivePageLayout(localSettings.mode, localSettings.pageLayout, viewportWidth),
    [localSettings.mode, localSettings.pageLayout, viewportWidth],
  );
  const effectiveLayoutRef = useRef(effectiveLayout);
  useEffect(() => { effectiveLayoutRef.current = effectiveLayout; }, [effectiveLayout]);

  const clearSaveTimer = useCallback(() => {
    if (saveTimerRef.current !== null) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
  }, []);

  const flushLocation = useCallback(async () => {
    clearSaveTimer();
    const adapter = adapterRef.current;
    const currentSession = sessionRef.current;
    if (!adapter || !currentSession) return;
    try {
      const location = adapter.captureLocation();
      if (!location?.href) return;
      const progress = Math.max(0, Math.min(1, snapshotRef.current?.overallProgress ?? currentSession.progress ?? 0));
      const result = await bridge.saveLocator({
        sessionId: currentSession.sessionId,
        bookId: book.id,
        location,
        progress,
      });
      if (result.ok) {
        onProgressSaved(book.id, progress);
      } else if (result.error.code === "UNAUTHORIZED") {
        onSessionInvalidated(book.id, "This reading session ended because the book changed or is no longer available.");
      }
    } catch {
      // Best-effort flush; next open falls back to last saved locator.
    }
  }, [book.id, bridge, clearSaveTimer, onProgressSaved, onSessionInvalidated]);

  const scheduleSave = useCallback((location: ReaderLocation, overallProgress: number) => {
    if (!location?.href) return;
    clearSaveTimer();
    saveTimerRef.current = window.setTimeout(() => {
      saveTimerRef.current = null;
      const currentSession = sessionRef.current;
      if (!currentSession) return;
      void (async () => {
        const result = await bridge.saveLocator({
          sessionId: currentSession.sessionId,
          bookId: book.id,
          location,
          progress: Math.max(0, Math.min(1, overallProgress)),
        });
        if (result.ok) {
          onProgressSaved(book.id, Math.max(0, Math.min(1, overallProgress)));
        } else if (result.error.code === "UNAUTHORIZED") {
          onSessionInvalidated(book.id, "This reading session ended because the book changed or is no longer available.");
        }
      })();
    }, SAVE_DEBOUNCE_MS);
  }, [book.id, bridge, clearSaveTimer, onProgressSaved, onSessionInvalidated]);

  // Open session / load archive
  const initialSettingsRef = useRef(normalized);
  useEffect(() => { initialSettingsRef.current = normalized; }, [normalized]);
  useEffect(() => {
    let cancelled = false;
    const controller = new AbortController();
    const host = stageRef.current;
    const adapter = adapterFactory
      ? adapterFactory(host!)
      : new ReaderAdapter(host!, {
        reflowPolicy: "preserve-passage",
        hideScrollbars: true,
        paginatedPageMargins: true,
        touchNavigation: true,
        fontProvider,
      });
    adapterRef.current = adapter;
    openingRef.current = true;
    setIsLoading(true);
    setError(null);
    setSnapshot(null);
    snapshotRef.current = null;
    setChromeVisible(true);
    setActiveSheet(null);

    void (async () => {
      const archiveResult = await loadSessionArchiveBytes(bridge, session.sessionId, { signal: controller.signal });
      if (cancelled) return;
      if (!archiveResult.ok) {
        if (archiveResult.error.code === "CANCELLED") return;
        if (archiveResult.error.code === "UNAUTHORIZED") {
          onSessionInvalidated(book.id, "This reading session ended because the book changed or is no longer available.");
          return;
        }
        setError(archiveResult.error.code === "QUOTA_EXCEEDED"
          ? "This book is too large to open in the reader right now."
          : "Couldn't load this book right now.");
        setIsLoading(false);
        openingRef.current = false;
        return;
      }

      try {
        const initial = initialSettingsRef.current;
        const initialLayout = resolveEffectivePageLayout(initial.mode ?? "continuous", initial.pageLayout ?? "single", stageRef.current?.clientWidth || window.innerWidth);
        lastAppliedLayoutRef.current = initialLayout;
        const resolved = resolveEffectiveAppearance(initial.appearance ?? DEFAULT_ANDROID_APPEARANCE, stageRef.current?.clientWidth || window.innerWidth, initialLayout, installedFamiliesRef.current);
        lastAppliedMarginRef.current = resolved.appearance.margin;
        setMarginClamped(resolved.marginClamped);
        const opened = await adapter.open({
          archiveBytes: archiveResult.value,
          mode: (initial.mode ?? "continuous") as ReaderMode,
          pageLayout: initialLayout,
          appearance: resolved.appearance,
          initialLocation: session.locator ?? undefined,
        });
        if (cancelled) return;
        snapshotRef.current = opened;
        setSnapshot(opened);
        setIsLoading(false);
        setChromeVisible(false);
        openingRef.current = false;
      } catch {
        if (cancelled) return;
        setError("Couldn't open this book in the reader.");
        setIsLoading(false);
        openingRef.current = false;
      }
    })();

    const unsubscribe = adapter.subscribe((next: ReaderSnapshot) => {
      if (cancelled) return;
      snapshotRef.current = next;
      setSnapshot(next);
      if (!openingRef.current) {
        scheduleSave(next.location, next.overallProgress);
      }
    });

    const unsubscribeInteraction = adapter.subscribeInteraction((interaction: ReaderInteraction) => {
      if (cancelled || activeSheetRef.current !== null) return;
      if (translationResultRef.current) {
        if (interaction.kind === "reader-click" || (interaction.kind === "key" && interaction.key === "Escape")) {
          dismissTranslation();
        }
        return;
      }
      if (interaction.kind === "swipe") {
        if (settingsRef.current.mode === "paginated") {
          if (interaction.direction === "next") { void adapter.next(); return; }
          if (interaction.direction === "previous") { void adapter.previous(); return; }
        }
        return;
      }
      if (interaction.kind === "reader-click") {
        if (settingsRef.current.mode === "paginated") {
          if (interaction.zone === "left") { void adapter.previous(); return; }
          if (interaction.zone === "right") { void adapter.next(); return; }
        }
        setChromeVisible((v) => !v);
        return;
      }
      if (interaction.kind === "key") {
        if (interaction.key === "Escape") {
          setChromeVisible((v) => !v);
          return;
        }
        if (settingsRef.current.mode === "paginated") {
          if (interaction.key === "ArrowRight" || interaction.key === "PageDown" || interaction.key === " " || interaction.key === "Spacebar") {
            void adapter.next();
          } else if (interaction.key === "ArrowLeft" || interaction.key === "PageUp") {
            void adapter.previous();
          }
        }
      }
    });
    const unsubscribeSelection = adapter.subscribeSelection?.(translation.onSelection);
    const unsubscribeSelectionTooLong = adapter.subscribeSelectionTooLong?.(translation.onSelectionTooLong);

    return () => {
      cancelled = true;
      clearSaveTimer();
      unsubscribe();
      unsubscribeInteraction();
      unsubscribeSelection?.();
      unsubscribeSelectionTooLong?.();
      void (async () => {
        try {
          await adapter.close();
        } catch {
          // ignore
        }
      })();
      if (adapterRef.current === adapter) adapterRef.current = null;
      controller.abort();
    };
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [adapterFactory, book.id, bridge, session.sessionId]);

  // Flush on visibility/pagehide
  useEffect(() => {
    const onVisibility = () => {
      if (document.visibilityState === "hidden") void flushLocation();
    };
    const onPageHide = () => { void flushLocation(); };
    document.addEventListener("visibilitychange", onVisibility);
    window.addEventListener("pagehide", onPageHide);
    return () => {
      document.removeEventListener("visibilitychange", onVisibility);
      window.removeEventListener("pagehide", onPageHide);
    };
  }, [flushLocation]);

  // System theme change
  useEffect(() => {
    const mql = window.matchMedia?.("(prefers-color-scheme: dark)");
    if (!mql) return;
    const onChange = () => {
      setSystemDark(mql.matches);
      if ((settingsRef.current.appearance ?? DEFAULT_ANDROID_APPEARANCE).theme !== "system") return;
      const adapter = adapterRef.current;
      if (!adapter || isLoading) return;
      const width = stageRef.current?.clientWidth || window.innerWidth;
      const resolved = resolveEffectiveAppearance(
        settingsRef.current.appearance,
        width,
        lastAppliedLayoutRef.current,
        installedFamiliesRef.current,
      );
      void adapter.applyAppearance(resolved.appearance);
    };
    mql.addEventListener?.("change", onChange);
    return () => mql.removeEventListener?.("change", onChange);
  }, [isLoading]);

  // Resize/orientation observer
  useEffect(() => {
    const node = stageRef.current;
    if (!node) return;
    const measure = () => {
      const width = Math.round(node.clientWidth || window.innerWidth);
      const height = Math.round(node.clientHeight || window.innerHeight);
      return { width, height };
    };
    prevSizeRef.current = measure();
    setViewportWidth(prevSizeRef.current.width);

    const handle = () => {
      if (resizeTimerRef.current !== null) window.clearTimeout(resizeTimerRef.current);
      resizeTimerRef.current = window.setTimeout(() => {
        resizeTimerRef.current = null;
        const next = measure();
        const prev = prevSizeRef.current;
        const hint = { visualHeight: window.visualViewport?.height, innerHeight: window.innerHeight };
        const widthChanged = Math.abs(next.width - prev.width) >= 2;
        if (widthChanged) setViewportWidth(next.width);
        if (!shouldTriggerViewportReflow(prev, next, hint)) {
          if (widthChanged || Math.abs(next.height - prev.height) > 0) prevSizeRef.current = next;
          return;
        }
        prevSizeRef.current = next;
        const adapter = adapterRef.current;
        if (!adapter || isLoading || error) return;
        const currentSettings = settingsRef.current;
        const nextEffective = resolveEffectivePageLayout(currentSettings.mode, currentSettings.pageLayout, next.width);
        const resolved = resolveEffectiveAppearance(currentSettings.appearance, next.width, nextEffective, installedFamiliesRef.current);
        const marginChanged = resolved.appearance.margin !== lastAppliedMarginRef.current;
        setMarginClamped(resolved.marginClamped);
        lastAppliedMarginRef.current = resolved.appearance.margin;
        if (currentSettings.mode === "paginated" && nextEffective !== lastAppliedLayoutRef.current) {
          lastAppliedLayoutRef.current = nextEffective;
          void adapter.setPageLayout(nextEffective, resolved.appearance);
          return;
        }
        if (marginChanged) {
          void adapter.applyAppearance(resolved.appearance);
          return;
        }
        void adapter.reflow(resolved.appearance);
      }, RESIZE_DEBOUNCE_MS);
    };

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== "undefined") {
      ro = new ResizeObserver(() => handle());
      ro.observe(node);
    } else {
      window.addEventListener("resize", handle);
    }
    window.addEventListener("orientationchange", handle);
    return () => {
      if (resizeTimerRef.current !== null) window.clearTimeout(resizeTimerRef.current);
      if (ro) ro.disconnect();
      else window.removeEventListener("resize", handle);
      window.removeEventListener("orientationchange", handle);
    };
  }, [error, isLoading]);

  const closeSheet = useCallback((restoreTo: "toc" | "settings" | "anki" | null) => {
    setActiveSheet(null);
    const target = restoreTo === "toc"
      ? tocTriggerRef.current
      : restoreTo === "settings"
        ? settingsTriggerRef.current
        : restoreTo === "anki"
          ? ankiTriggerRef.current
          : null;
    if (target) {
      window.setTimeout(() => {
        if (target.isConnected) target.focus();
      }, 0);
    }
  }, []);

  // Back handler registration
  useEffect(() => {
    if (!onRegisterReaderBackHandler) return;
    const handler = (): boolean => {
      if (activeSheetRef.current === "toc") {
        closeSheet("toc");
        return true;
      }
      if (activeSheetRef.current === "settings") {
        closeSheet("settings");
        return true;
      }
      if (activeSheetRef.current === "anki") {
        closeSheet("anki");
        return true;
      }
      if (translationResultRef.current) {
        dismissTranslation();
        return true;
      }
      void flushLocation();
      void onBack();
      return true;
    };
    onRegisterReaderBackHandler(handler);
    return () => onRegisterReaderBackHandler(null);
  }, [closeSheet, dismissTranslation, flushLocation, onBack, onRegisterReaderBackHandler, translationResultRef]);

  // Sheet focus trap / escape
  useEffect(() => {
    if (!activeSheet) return;
    const container = activeSheet === "toc"
      ? tocDialogRef.current
      : activeSheet === "anki"
        ? ankiDialogRef.current
        : settingsDialogRef.current;
    const focusTarget = focusableElements(container)[0] ?? container;
    focusTarget?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        closeSheet(activeSheet);
        return;
      }
      trapFocus(event, container);
    };
    document.addEventListener("keydown", onKeyDown);
    return () => document.removeEventListener("keydown", onKeyDown);
  }, [activeSheet, closeSheet]);

  const onExit = useCallback(() => {
    void flushLocation();
    void onBack();
  }, [flushLocation, onBack]);

  const persistAndApplySettings = useCallback(async (next: NormalizedReaderSettings) => {
    const prev = settingsRef.current;
    if (isSameSettings(prev, next)) return;
    setLocalSettings(next);
    settingsRef.current = next;
    const saveResult = await bridge.saveSettings(next);
    if (saveResult.ok) {
      onSettingsChange(saveResult.value);
    }

    const adapter = adapterRef.current;
    if (!adapter || isLoading || error) return;
    const stageWidth = stageRef.current?.clientWidth || window.innerWidth;
    const nextEffective = resolveEffectivePageLayout(next.mode, next.pageLayout, stageWidth);
    const resolved = resolveEffectiveAppearance(next.appearance, stageWidth, nextEffective, installedFamiliesRef.current);
    setMarginClamped(resolved.marginClamped);
    lastAppliedMarginRef.current = resolved.appearance.margin;
    if (next.mode !== prev.mode) {
      lastAppliedLayoutRef.current = nextEffective;
      await adapter.setMode(next.mode, resolved.appearance, nextEffective);
      return;
    }
    if (next.pageLayout !== prev.pageLayout && next.mode === "paginated") {
      if (nextEffective !== lastAppliedLayoutRef.current) {
        lastAppliedLayoutRef.current = nextEffective;
        await adapter.setPageLayout(nextEffective, resolved.appearance);
      }
      // when not effective (narrow), still keep setting; no-op for adapter
    }
    if (JSON.stringify(next.appearance) !== JSON.stringify(prev.appearance)) {
      await adapter.applyAppearance(resolved.appearance);
    }
  }, [bridge, error, isLoading, onSettingsChange]);

  const status = computeReaderStatus(snapshot, book.title, session.progress);
  const overallPercent = Math.round(Math.max(0, Math.min(1, snapshot?.overallProgress ?? session.progress ?? 0)) * 100);
  const scrubberPercent = scrubDraft ?? overallPercent;
  const stageColors = useMemo(
    () => appearanceColors(localSettings.appearance ?? DEFAULT_ANDROID_APPEARANCE, systemDark),
    [localSettings.appearance, systemDark],
  );
  const showChrome = chromeVisible || isLoading || Boolean(error) || activeSheet !== null;

  const commitScrub = useCallback((percent: number) => {
    const clamped = Math.max(0, Math.min(100, Math.round(percent)));
    setScrubDraft(null);
    const adapter = adapterRef.current;
    if (!adapter || isLoading || error) return;
    if (typeof adapter.goToProgress === "function") {
      void adapter.goToProgress(clamped / 100);
    }
  }, [error, isLoading]);

  useEffect(() => {
    const active = document.activeElement as HTMLElement | null;
    for (const bar of [topbarRef.current, bottombarRef.current]) {
      if (!bar) continue;
      if (!showChrome && active && bar.contains(active)) {
        active.blur();
        stageRef.current?.focus();
      }
      (bar as HTMLElement & { inert?: boolean }).inert = !showChrome;
    }
  }, [showChrome]);
  const tocItems = snapshot?.toc ?? [];
  const flatToc = useMemo(() => flattenToc(tocItems), [tocItems]);
  const activeNavId = snapshot?.location.navId;
  const hasToc = Boolean(snapshot?.hasNavigation && flatToc.length > 0);
  const pageLayoutChoice = localSettings.pageLayout;
  const canUseDouble = viewportWidth >= SPREAD_BREAKPOINT_PX;

  return (
    <section
      className="reader-view"
      data-reader-active="true"
      data-reading-mode={localSettings.mode}
      data-effective-layout={effectiveLayout}
      aria-label={book.title}
      style={{ backgroundColor: stageColors.background }}
    >
      <div className="reader-stage-wrap">
        <div className="reader-stage" ref={stageRef} role="region" aria-label="Book content" tabIndex={-1} />
        {isLoading ? (
          <div className="reader-stage-overlay" role="status" aria-live="polite">
            <p className="reader-overlay-title">Opening book…</p>
            <p className="reader-overlay-copy">Loading your place.</p>
          </div>
        ) : null}
        {error ? (
          <div className="reader-stage-overlay" role="alert">
            <p className="reader-overlay-title">Couldn't open this book</p>
            <p className="reader-overlay-copy">{error}</p>
            <div className="reader-overlay-actions">
              <button type="button" className="btn-secondary" onClick={onExit}>Back to {browseLabel}</button>
            </div>
          </div>
        ) : null}
      </div>

      <header ref={topbarRef} className="reader-floating-topbar" data-chrome-visible={showChrome ? "true" : "false"} aria-hidden={!showChrome}>
        <button type="button" className="reader-icon-btn reader-back-btn" onClick={onExit} aria-label={`Back to ${browseLabel}`}>
          <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
            <path d="M19 12H5" />
            <path d="m11 6-6 6 6 6" />
          </svg>
        </button>
        <div className="reader-chrome-title-wrap">
          <h2 id="reader-book-title" className="reader-chrome-title">{book.title}</h2>
        </div>
        <div className="reader-chrome-actions">
          <button
            ref={ankiTriggerRef}
            type="button"
            className={["reader-icon-btn", activeSheet === "anki" ? "active" : ""].filter(Boolean).join(" ")}
            aria-label="Anki"
            aria-haspopup="dialog"
            aria-expanded={activeSheet === "anki"}
            aria-controls="reader-anki-sheet"
            data-testid="reader-anki-trigger"
            onClick={() => {
              setAnkiDraft({ word: "", context: "" });
              setChromeVisible(true);
              setActiveSheet((v) => (v === "anki" ? null : "anki"));
            }}
          >
            <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
              <rect x="4" y="6" width="13" height="15" rx="2" />
              <path d="M8 6V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1h-2" />
              <path d="M10.5 10.5v6M7.5 13.5h6" />
            </svg>
          </button>
          <button
            ref={tocTriggerRef}
            type="button"
            className={["reader-icon-btn", activeSheet === "toc" ? "active" : ""].filter(Boolean).join(" ")}
            aria-label="Contents"
            aria-haspopup="dialog"
            aria-expanded={activeSheet === "toc"}
            aria-controls="reader-toc-sheet"
            data-testid="reader-toc-trigger"
            onClick={() => { setChromeVisible(true); setActiveSheet((v) => (v === "toc" ? null : "toc")); }}
          >
            <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
              <path d="M9 6h11M9 12h11M9 18h11" />
              <circle cx="4.5" cy="6" r="1.2" fill="currentColor" stroke="none" />
              <circle cx="4.5" cy="12" r="1.2" fill="currentColor" stroke="none" />
              <circle cx="4.5" cy="18" r="1.2" fill="currentColor" stroke="none" />
            </svg>
          </button>
          <button
            ref={settingsTriggerRef}
            type="button"
            className={["reader-icon-btn", activeSheet === "settings" ? "active" : ""].filter(Boolean).join(" ")}
            aria-label="Reader settings"
            aria-haspopup="dialog"
            aria-expanded={activeSheet === "settings"}
            aria-controls="reader-settings-sheet"
            data-testid="reader-settings-trigger"
            onClick={() => { setChromeVisible(true); setActiveSheet((v) => (v === "settings" ? null : "settings")); }}
          >
            <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
              <path d="M12 8.2a3.8 3.8 0 1 0 0 7.6 3.8 3.8 0 0 0 0-7.6Z" />
              <path d="M4.5 12h2M17.5 12h2M12 4.5v2M12 17.5v2M6.7 6.7l1.4 1.4M15.9 15.9l1.4 1.4M17.3 6.7l-1.4 1.4M8.1 15.9l-1.4 1.4" />
            </svg>
          </button>
        </div>
      </header>

      <footer ref={bottombarRef} className="reader-floating-bottombar" data-chrome-visible={showChrome ? "true" : "false"} aria-hidden={!showChrome}>
        <div className="reader-status">
          <span className="reader-status-label" data-testid="reader-status-label">{status.label}</span>
          <span className="reader-status-percent" data-testid="reader-status-percent">{scrubberPercent}%</span>
        </div>
        <div className="reader-scrubber-row">
          <input
            type="range"
            className="reader-scrubber"
            min={0}
            max={100}
            step={1}
            value={scrubberPercent}
            aria-label="Reading progress"
            aria-valuetext={`${scrubberPercent}%`}
            style={{ "--scrub-pct": `${scrubberPercent}%` } as CSSProperties}
            onInput={(event) => {
              const nextVal = Number((event.target as HTMLInputElement).value);
              setScrubDraft(nextVal);
            }}
            onChange={(event) => {
              const nextVal = Number(event.target.value);
              commitScrub(nextVal);
            }}
          />
        </div>
      </footer>

      {activeSheet === null && !isLoading && !error ? (
        translation.result ? (
          <div
            className="reader-translation-backdrop"
            data-testid="reader-translation-backdrop"
            onMouseDown={(event) => {
              if (event.target === event.currentTarget || (event.target as HTMLElement).closest("button")) {
                event.preventDefault();
              }
            }}
            onClick={(event) => {
              if (event.target === event.currentTarget) {
                event.preventDefault();
                event.stopPropagation();
                dismissTranslation();
              }
            }}
          >
            <div ref={translationSheetRef} className="reader-translation-sheet-wrap">
              <AndroidTranslationResult
                state={translation.result}
                onClose={dismissTranslation}
                onRetry={() => { void translation.translate(); }}
                onCopy={translation.copy}
                fallbackCloudProvider={fallbackCloudProvider}
                onSwitchToCloud={(provider) => onChooseTranslationProvider(provider)}
              />
            </div>
          </div>
        ) : translation.hasSelection || translation.selectionTooLong ? (
          <div className="reader-translation-action">
            {translation.hasSelection ? (
              <div className="reader-selection-bar" role="group" aria-label="Selection actions">
                <button
                  ref={translateButtonRef}
                  type="button"
                  className="btn-primary"
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={(event) => {
                    const focusSheet = event.detail === 0 && document.activeElement === event.currentTarget;
                    void translation.translate();
                    if (focusSheet) {
                      window.setTimeout(() => translationSheetRef.current?.querySelector("button")?.focus(), 0);
                    }
                  }}
                >
                  Translate
                </button>
                <button
                  type="button"
                  className="btn-secondary reader-selection-icon-btn"
                  aria-label="Copy"
                  title="Copy"
                  data-testid="reader-selection-copy"
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => { void handleCopySelection(); }}
                >
                  <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
                    <rect x="8" y="8" width="12" height="13" rx="2" />
                    <path d="M15 8V4a1 1 0 0 0-1-1H4a1 1 0 0 0-1 1v11a1 1 0 0 0 1 1h4" />
                  </svg>
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  data-testid="reader-selection-anki"
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => { handleOpenAnkiFromSelection(); }}
                >
                  Anki
                </button>
              </div>
            ) : <p role="status">Select up to 5,000 characters to translate.</p>}
          </div>
        ) : selectionCopyNotice ? (
          <div className="reader-selection-toast" role="status" aria-live="polite">
            <p>{selectionCopyNotice}</p>
          </div>
        ) : syncBanner ? (
          <div className="reader-selection-toast reader-sync-banner" role="status" aria-live="polite" data-testid="android-sync-banner">
            <p>Newer position from paired laptop ({Math.round(syncBanner.overallProgress * 100)}%)</p>
            <div className="reader-selection-bar">
              <button
                type="button"
                className="btn-primary"
                disabled={syncBannerBusy}
                onClick={() => { void resolveSyncBanner(true); }}
              >
                Jump
              </button>
              <button
                type="button"
                className="btn-secondary"
                disabled={syncBannerBusy}
                onClick={() => { void resolveSyncBanner(false); }}
              >
                Keep current
              </button>
            </div>
          </div>
        ) : null
      ) : null}

      {activeSheet === "toc" ? (
        <div className="reader-sheet-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) { closeSheet(null); setChromeVisible(false); } }}>
          <div className="reader-sheet reader-toc-sheet" role="dialog" aria-modal="true" aria-label="Table of contents" id="reader-toc-sheet" ref={tocDialogRef} tabIndex={-1}>
            <div className="reader-sheet-handle" aria-hidden="true" />
            <div className="reader-sheet-header reader-toc-header">
              <button type="button" className="reader-icon-btn reader-sheet-close" aria-label="Close" onClick={() => closeSheet("toc")}>
                <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg>
              </button>
            </div>
            <div className="reader-sheet-body">
              {hasToc ? (
                <TocTree
                  items={tocItems}
                  activeNavId={activeNavId}
                  onSelect={(item) => {
                    const adapter = adapterRef.current;
                    if (!adapter) return;
                    void adapter.goTo({ href: item.href, navId: item.id });
                    closeSheet(null);
                    setChromeVisible(false);
                    stageRef.current?.focus();
                  }}
                />
              ) : (
                <p className="reader-empty-copy">This book doesn't include a table of contents.</p>
              )}
            </div>
          </div>
        </div>
      ) : null}

      {activeSheet === "anki" ? (
        <div className="reader-sheet-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) { closeSheet(null); setChromeVisible(false); } }}>
          <AndroidAnkiSheet
            bridge={bridge}
            initialWord={ankiDraft.word}
            initialContext={ankiDraft.context}
            onClose={() => closeSheet("anki")}
            dialogRef={ankiDialogRef}
          />
        </div>
      ) : null}

      {activeSheet === "settings" ? (
        <div className="reader-sheet-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) { closeSheet(null); setChromeVisible(false); } }}>
          <div className="reader-sheet" role="dialog" aria-modal="true" aria-labelledby="reader-settings-title" id="reader-settings-sheet" ref={settingsDialogRef} tabIndex={-1}>
            <div className="reader-sheet-handle" aria-hidden="true" />
            <div className="reader-sheet-header">
              <h3 id="reader-settings-title" className="reader-sheet-title">Reader settings</h3>
              <button type="button" className="reader-icon-btn reader-sheet-close" aria-label="Close" onClick={() => closeSheet("settings")}>
                <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18" /></svg>
              </button>
            </div>
            <div className="reader-sheet-body reader-settings-body">
              <AndroidTranslationProviderSelect
                snapshot={translationSnapshot}
                onChoose={(provider) => {
                  closeTranslation();
                  return onChooseTranslationProvider(provider);
                }}
                remoteLiveStatus={remoteLiveStatus}
                remoteBusy={remoteBusy}
                remoteError={remoteError}
                onLoadRemoteOllama={onLoadRemoteOllama}
                onUnloadRemoteOllama={onUnloadRemoteOllama}
              />
              <div className="reader-settings-group" role="group" aria-label="Reading mode">
                <p className="reader-settings-label">Reading mode</p>
                <div className="segmented-row">
                  <button type="button" className={["segmented-btn", localSettings.mode === "continuous" ? "active" : ""].join(" ")} aria-pressed={localSettings.mode === "continuous"} onClick={() => { void persistAndApplySettings({ ...settingsRef.current, mode: "continuous" }); }}>Continuous scrolling</button>
                  <button type="button" className={["segmented-btn", localSettings.mode === "paginated" ? "active" : ""].join(" ")} aria-pressed={localSettings.mode === "paginated"} onClick={() => { void persistAndApplySettings({ ...settingsRef.current, mode: "paginated" }); }}>Page-by-page</button>
                </div>
              </div>

              <div className="reader-settings-group" role="group" aria-label="Page layout">
                <p className="reader-settings-label">Page layout</p>
                <div className="segmented-row">
                  <button type="button" className={["segmented-btn", pageLayoutChoice === "single" ? "active" : ""].join(" ")} aria-pressed={pageLayoutChoice === "single"} onClick={() => { void persistAndApplySettings({ ...settingsRef.current, pageLayout: "single" }); }}>Single page</button>
                  <button type="button" className={["segmented-btn", pageLayoutChoice === "double" ? "active" : ""].join(" ")} aria-pressed={pageLayoutChoice === "double"} onClick={() => { void persistAndApplySettings({ ...settingsRef.current, pageLayout: "double" }); }}>Two pages</button>
                </div>
                {pageLayoutChoice === "double" && !canUseDouble ? (
                  <p className="reader-settings-note">Two pages turns on automatically on wider screens or in landscape.</p>
                ) : null}
              </div>

              <AndroidAppearancePanel
                idPrefix="reader"
                surface="reader"
                appearance={localSettings.appearance ?? DEFAULT_ANDROID_APPEARANCE}
                fonts={fonts}
                downloadingFontId={downloadingFontId}
                fontError={fontError}
                marginClamped={marginClamped}
                requestedMargin={localSettings.appearance.margin}
                onChangeAppearance={(appearance) => { void persistAndApplySettings({ ...settingsRef.current, appearance }); }}
                onDownloadFont={onDownloadFont}
              />
            </div>
          </div>
        </div>
      ) : null}
    </section>
  );
}
