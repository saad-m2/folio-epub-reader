import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type {
  AndroidAppUpdateStatus,
  AndroidFontRecord,
  AndroidGuardStats,
  AndroidImportBatchResponse,
  AndroidImportEntryPoint,
  AndroidImportItem,
  AndroidLaunchState,
  AndroidLibraryBook,
  AndroidOpenSessionResponse,
  AndroidPeerLiveStatus,
  LeafAndroidBridge,
  LeafBridgeResult,
  LeafBridgePlugin,
  Settings,
  TranslationProvidersSnapshot,
} from "./bridge/android-bridge";
import { AndroidReaderView, type ReaderAdapterLike } from "./AndroidReaderView";
import { createLeafAndroidBridge, translationFailureCode } from "./bridge/android-bridge";
import { AndroidAppearancePanel } from "./AndroidAppearancePanel";
import { AndroidConnectedDevicesPanel } from "./AndroidConnectedDevicesPanel";
import { AndroidTranslationPanel, translationErrorMessage } from "./AndroidTranslationPanel";
import { createBridgeFontProvider, ensureShellFontLoaded } from "./font-loader";
import { appearanceColors } from "../../../src/renderer/appearance";
import { DEFAULT_ANDROID_APPEARANCE, normalizeReaderSettings, resolveEffectiveAppearance, resolveEffectivePageLayout } from "./reader-layout";
import {
  countBooksByFilter,
  filterBooks,
  formatProgressPercent,
  getBookReadingState,
  getContinueReadingBook,
  getFallbackCoverPalette,
  readingStateLabel,
  type ReadingStateFilter,
} from "./library-state";

type Tab = "home" | "settings";
type SettingsSection = "reading" | "translation" | "sync" | "app";
type VerifyState = "idle" | "pass" | "error";
type VerifyResult = { message: string; state: VerifyState };

const SETTINGS_SECTIONS: ReadonlyArray<{ id: SettingsSection; label: string }> = [
  { id: "reading", label: "Reading" },
  { id: "translation", label: "Translation" },
  { id: "sync", label: "Sync" },
  { id: "app", label: "App" },
];

function SettingsSectionIcon({ section }: { section: SettingsSection }): JSX.Element {
  switch (section) {
    case "reading":
      return (
        <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
          <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H11a3 3 0 0 1 3 3v14.5a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 16V5.5Z" />
          <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H13a3 3 0 0 0-3 3v14.5a2 2 0 0 1 2-2h7.5A2.5 2.5 0 0 0 22 16V5.5Z" />
        </svg>
      );
    case "translation":
      return (
        <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
          <path d="m5 8 6 6" />
          <path d="m4 14 6-6 2-3" />
          <path d="M2 5h12" />
          <path d="M7 2h1" />
          <path d="m22 22-5-10-5 10" />
          <path d="M14 18h6" />
        </svg>
      );
    case "sync":
      return (
        <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
          <path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" />
          <path d="M3 3v5h5" />
          <path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16" />
          <path d="M16 16h5v5" />
        </svg>
      );
    case "app":
      return (
        <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
          <circle cx="12" cy="12" r="9" />
          <path d="M12 8v4" />
          <path d="M12 16h.01" />
        </svg>
      );
  }
}

export interface LeafAppProps {
  bridge: LeafAndroidBridge;
  onRegisterBackHandler?: (handler: () => boolean) => void;
  readerAdapterFactory?: (host: HTMLElement) => ReaderAdapterLike;
}

const FILTERS: Array<{ id: ReadingStateFilter; label: string }> = [
  { id: "all", label: "All" },
  { id: "reading", label: "Reading" },
  { id: "to_read", label: "To read" },
  { id: "finished", label: "Finished" },
];

type ImportPrompt =
  | { kind: "conflict"; item: AndroidImportItem }
  | { kind: "recover"; item: AndroidImportItem; recoveryError: string | null };

type ImportBanner = { tone: "info" | "error"; lines: string[] } | null;

function byFilterLabel(filter: ReadingStateFilter): string {
  return FILTERS.find((item) => item.id === filter)?.label ?? "All";
}

function availabilityLabel(availability: AndroidLibraryBook["availability"]): string | null {
  switch (availability) {
    case "permission_lost":
      return "Permission needed";
    case "temporarily_unavailable":
      return "Temporarily unavailable";
    case "restored_needs_relink":
      return "Needs relink";
    default:
      return null;
  }
}

function availabilityMessage(availability: AndroidLibraryBook["availability"]): string {
  switch (availability) {
    case "permission_lost":
      return "Leaf no longer has permission to read this file. The original EPUB stays untouched in its folder. Re-add the same EPUB to restore access without losing your place.";
    case "temporarily_unavailable":
      return "This book is temporarily unavailable. The storage may be disconnected, or a cloud-provider file may not be cached locally for offline use. Leaf never silently downloads or copies cloud files into an app collection. The original EPUB stays untouched in its folder.";
    case "restored_needs_relink":
      return "Leaf restored this entry but needs the original file to be linked again before it can open. The original EPUB stays untouched in its folder.";
    default:
      return "This book is available to open. The original EPUB stays untouched in its folder.";
  }
}

function settingsSummary(settings: Settings | null): string {
  if (!settings) return "Unavailable";
  const mode = settings.mode ?? "continuous";
  const layout = settings.pageLayout ?? "single";
  const theme = settings.appearance?.theme ?? "system";
  const font = settings.appearance?.fontFamily ?? "Liberation Sans Reader";
  const size = settings.appearance?.fontSize ?? 18;
  return `${mode}, ${layout}, ${theme}, ${font} ${size}px`;
}

function getFocusable(container: HTMLElement | null): HTMLElement[] {
  if (!container) return [];
  const nodes = container.querySelectorAll<HTMLElement>(
    'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
  );
  return Array.from(nodes).filter((node) => !node.hasAttribute("hidden") && node.getAttribute("aria-hidden") !== "true");
}

function friendlyImportError(item: AndroidImportItem): string {
  const title = item.candidateTitle ?? item.existingTitle;
  const prefix = title ? `"${title}": ` : "";
  switch (item.errorCode) {
    case "UNSUPPORTED_EPUB":
      return `${prefix}This file isn't a supported EPUB.`;
    case "INVALID_EPUB":
      return `${prefix}This EPUB file looks invalid or incomplete.`;
    case "SOURCE_UNREADABLE":
      return `${prefix}Leaf couldn't read that file. The original was left untouched.`;
    case "QUOTA_EXCEEDED":
      return `${prefix}Leaf couldn't keep this book because local storage is full.`;
    case "SOURCE_CHANGED":
      return `${prefix}That file doesn't match the book Leaf was asked to keep. Pick the saved original EPUB.`;
    case "CANCELLED":
      return `${prefix}Import was cancelled.`;
    default:
      return item.message || `${prefix}This book couldn't be added.`;
  }
}

function summarizeImportBatch(items: AndroidImportItem[], entryPoint: AndroidImportEntryPoint): ImportBanner {
  let added = 0;
  let duplicates = 0;
  const errors: string[] = [];
  for (const item of items) {
    if (item.outcome === "imported") added += 1;
    else if (item.outcome === "duplicate_preserved") duplicates += 1;
    else if (item.outcome === "error") errors.push(friendlyImportError(item));
    else if (item.outcome === "cancelled") {
      // Ignore explicit user-cancelled item rows in summary.
    }
  }

  const parts: string[] = [];
  if (added === 1) parts.push("Added 1 book");
  if (added > 1) parts.push(`Added ${added} books`);
  if (duplicates === 1) parts.push("1 already in your library");
  if (duplicates > 1) parts.push(`${duplicates} already in your library`);
  if (errors.length === 1) parts.push("1 could not be added");
  if (errors.length > 1) parts.push(`${errors.length} could not be added`);

  if (parts.length === 0) return null;

  const lines: string[] = [parts.join(" · ") + "."];
  if (entryPoint === "share_to_leaf" && (added > 0 || duplicates > 0) && errors.length === 0) {
    lines.push("Shared to Leaf. The original file stays where it is.");
  } else if (entryPoint === "share_to_leaf" && (added > 0 || duplicates > 0)) {
    lines.push("Shared to Leaf. The original files stay where they are.");
  }
  for (const err of errors) {
    lines.push(err);
  }
  return { tone: errors.length > 0 ? "error" : "info", lines };
}

function isPromptOutcome(outcome: AndroidImportItem["outcome"]): boolean {
  return (
    outcome === "needs_replacement_confirmation" ||
    outcome === "needs_package_conflict_choice" ||
    outcome === "needs_persistent_pick"
  );
}

function LeafMark(): JSX.Element {
  return (
    <svg className="brand-mark" viewBox="0 0 24 24" aria-hidden="true">
      <path
        d="M12 2.5c-4.8 0-8.5 3.8-8.5 8.8 0 5.5 3.9 9.4 9.4 9.7.8 0 1.6-.1 2.4-.3-1.2 1.1-2.8 1.8-4.8 2l.3 1c4-.3 6.7-2 8.2-4.6 1.1-1.9 1.5-4.2 1.5-6.8 0-5.5-3.6-9.8-8.5-9.8Z"
        fill="currentColor"
        opacity="0.9"
      />
      <path d="M7 14.5c2.2-1 4-2.8 5.2-5.2 1 1.8 2.4 3.2 4.3 4.2" fill="none" stroke="#1c291b" strokeWidth="1.2" strokeLinecap="round" />
    </svg>
  );
}

function NavIcon({ name }: { name: Tab }): JSX.Element {
  const common = { className: "ico", viewBox: "0 0 24 24", "aria-hidden": true as const, focusable: "false" as const };
  switch (name) {
    case "home":
      return (
        <svg {...common}>
          <path d="M4 10.5 12 4l8 6.5" />
          <path d="M6.5 9.8V20h11V9.8" />
        </svg>
      );
    case "settings":
      return (
        <svg {...common}>
          <path d="M12 8.2a3.8 3.8 0 1 0 0 7.6 3.8 3.8 0 0 0 0-7.6Z" />
          <path d="M4.5 12h2M17.5 12h2M12 4.5v2M12 17.5v2M6.7 6.7l1.4 1.4M15.9 15.9l1.4 1.4M17.3 6.7l-1.4 1.4M8.1 15.9l-1.4 1.4" />
        </svg>
      );
  }
}

function FallbackCover({ title, author, className }: { title: string; author: string; className?: string }): JSX.Element {
  const { background, color } = getFallbackCoverPalette(title);
  return (
    <div className={["fallback-cover", className].filter(Boolean).join(" ")} style={{ backgroundColor: background, color }} aria-hidden="true">
      <div className="fallback-cover-border">
        <div className="fallback-cover-title">{title}</div>
        <svg className="fallback-cover-motif" viewBox="0 0 160 160" fill="none" stroke="currentColor" strokeWidth="1.1">
          <circle cx="80" cy="80" r="46" />
          <circle cx="80" cy="80" r="35" opacity=".5" />
          <path d="M80 133V43m0 55c-34-1-43-21-36-34 24 1 34 18 36 34Zm0 18c33-2 43-22 36-36-24 1-35 19-36 36ZM80 67c-19-14-20-29 0-41 19 12 18 27 0 41Z" />
        </svg>
        <div className="fallback-cover-author">{author}</div>
      </div>
    </div>
  );
}

function BookCover({
  book,
  className,
  coverUrls,
  onCoverResolved,
}: {
  book: AndroidLibraryBook;
  className?: string;
  coverUrls: Record<string, string | null | undefined>;
  onCoverResolved: (key: string, url: string | null) => void;
}): JSX.Element {
  const key = `${book.id}:${book.accessGeneration}`;
  const cached = coverUrls[key];
  const [broken, setBroken] = useState(false);

  useEffect(() => {
    setBroken(false);
  }, [key]);

  const showImage = book.hasCover && typeof cached === "string" && cached.length > 0 && !broken;
  if (showImage) {
    return (
      <img
        className={["book-cover-img", className].filter(Boolean).join(" ")}
        src={cached}
        alt=""
        onError={() => {
          setBroken(true);
          onCoverResolved(key, null);
        }}
      />
    );
  }
  return <FallbackCover title={book.title} author={book.author} className={className} />;
}

function ModalShell({
  title,
  labelledBy,
  onClose,
  children,
  initialFocusRef,
  dialogClassName,
}: {
  title: string;
  labelledBy: string;
  onClose: () => void;
  children: React.ReactNode;
  initialFocusRef?: React.RefObject<HTMLElement | null>;
  dialogClassName?: string;
}): JSX.Element {
  const panelRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const target = initialFocusRef?.current ?? getFocusable(panelRef.current)[0] ?? panelRef.current;
    target?.focus();
  }, [initialFocusRef]);

  const onKeyDown = (event: React.KeyboardEvent<HTMLDivElement>) => {
    if (event.key === "Escape") {
      event.stopPropagation();
      event.preventDefault();
      onClose();
      return;
    }
    if (event.key !== "Tab") return;
    const focusable = getFocusable(panelRef.current);
    if (focusable.length === 0) {
      event.preventDefault();
      panelRef.current?.focus();
      return;
    }
    const first = focusable[0]!;
    const last = focusable[focusable.length - 1]!;
    const active = document.activeElement as HTMLElement | null;
    if (event.shiftKey) {
      if (active === first || !panelRef.current?.contains(active)) {
        event.preventDefault();
        last.focus();
      }
    } else if (active === last) {
      event.preventDefault();
      first.focus();
    }
  };

  return (
    <div className="modal-backdrop" role="presentation" onMouseDown={(event) => { if (event.target === event.currentTarget) onClose(); }}>
      <div
        ref={panelRef}
        className={["modal-panel", dialogClassName].filter(Boolean).join(" ")}
        role="dialog"
        aria-modal="true"
        aria-labelledby={labelledBy}
        tabIndex={-1}
        onKeyDown={onKeyDown}
      >
        <div className="modal-header">
          <h2 id={labelledBy} className="modal-title">{title}</h2>
          <button type="button" className="icon-btn modal-close" aria-label="Close dialog" onClick={onClose}>
            <svg viewBox="0 0 24 24" className="ico" aria-hidden="true">
              <path d="M6 6l12 12M18 6 6 18" />
            </svg>
          </button>
        </div>
        {children}
      </div>
    </div>
  );
}

function BookCard({
  book,
  onOpen,
  onMore,
  coverUrls,
  onCoverResolved,
}: {
  book: AndroidLibraryBook;
  onOpen: (book: AndroidLibraryBook) => void;
  onMore: (book: AndroidLibraryBook, trigger: HTMLButtonElement) => void;
  coverUrls: Record<string, string | null | undefined>;
  onCoverResolved: (key: string, url: string | null) => void;
}): JSX.Element {
  const pct = formatProgressPercent(book.progress);
  const state = getBookReadingState(book.progress);
  const status = readingStateLabel(state, book.progress);
  const availability = availabilityLabel(book.availability);
  return (
    <article className="book-card" data-book-id={book.id}>
      <button type="button" className="book-card-open" onClick={() => onOpen(book)} aria-label={`Open ${book.title}`}>
        <div className="book-cover-wrap">
          <BookCover book={book} coverUrls={coverUrls} onCoverResolved={onCoverResolved} />
        </div>
        <div className="book-card-body">
          <h3 className="book-title">{book.title}</h3>
          <p className="book-author">{book.author}</p>
          <div className="book-meta-row">
            <span className="book-status">{status}</span>
            {availability ? <span className="book-availability">{availability}</span> : null}
          </div>
          <div className="book-progress-track" aria-hidden="true">
            <div className="book-progress-fill" style={{ width: `${pct}%` }} />
          </div>
        </div>
      </button>
      <button
        type="button"
        className="book-more-btn"
        aria-label={`More actions for ${book.title}`}
        onClick={(event) => onMore(book, event.currentTarget)}
      >
        <svg viewBox="0 0 24 24" className="ico" aria-hidden="true">
          <circle cx="6" cy="12" r="1.5" fill="currentColor" stroke="none" />
          <circle cx="12" cy="12" r="1.5" fill="currentColor" stroke="none" />
          <circle cx="18" cy="12" r="1.5" fill="currentColor" stroke="none" />
        </svg>
      </button>
    </article>
  );
}

function formatUpdateStatusCopy(status: AndroidAppUpdateStatus | null): string {
  if (!status) return "Checking update status…";
  switch (status.state) {
    case "idle":
      return "Leaf checks GitHub Releases automatically and lets you install updates directly without losing your books or reading place.";
    case "checking":
      return "Checking for updates…";
    case "downloading": {
      if (status.totalBytes && status.totalBytes > 0 && typeof status.downloadedBytes === "number") {
        const pct = Math.min(100, Math.max(0, Math.round((status.downloadedBytes / status.totalBytes) * 100)));
        return `Downloading Leaf ${status.latestVersion ?? ""} (${pct}%)… You can keep reading.`.replace(/\s+/g, " ");
      }
      return `Downloading Leaf ${status.latestVersion ?? ""}… You can keep reading.`.replace(/\s+/g, " ");
    }
    case "ready":
      return `Leaf ${status.latestVersion ?? "update"} is downloaded and verified. Tap Install update to upgrade in place.`;
    case "permission_required":
      return status.message ?? "Allow Leaf to install updates in Android settings, then tap Install update again.";
    case "installing":
      return status.message ?? "Confirm the Android update prompt to finish installing.";
    case "current":
      return "You are up to date.";
    case "error":
      return status.message ?? "Could not check for or download the update. Check your connection and try again.";
  }
}

export function LeafApp({ bridge, onRegisterBackHandler, readerAdapterFactory }: LeafAppProps): JSX.Element {
  const [translationSnapshot, setTranslationSnapshot] = useState<TranslationProvidersSnapshot | null>(null);
  const [translationSettingsError, setTranslationSettingsError] = useState<string | null>(null);
  const translationSettingsVersion = useRef(0);
  const updateTranslationSettings = useCallback(async (
    operation: () => Promise<LeafBridgeResult<TranslationProvidersSnapshot>>,
  ) => {
    const version = ++translationSettingsVersion.current;
    setTranslationSettingsError(null);
    const response = await operation();
    if (version !== translationSettingsVersion.current) return false;
    if (response.ok) {
      setTranslationSnapshot(response.value);
    } else {
      setTranslationSettingsError(translationErrorMessage(translationFailureCode(response.error.code)));
    }
    return response.ok;
  }, []);
  const [activeTab, setActiveTab] = useState<Tab>("home");
  const [settingsSection, setSettingsSection] = useState<SettingsSection>("reading");
  const settingsTabListRef = useRef<HTMLDivElement | null>(null);
  const [books, setBooks] = useState<AndroidLibraryBook[]>([]);
  const [settings, setSettings] = useState<Settings | null>(null);
  const [fonts, setFonts] = useState<AndroidFontRecord[]>([]);
  const [launch, setLaunch] = useState<AndroidLaunchState | null>(null);
  const [guard, setGuard] = useState<AndroidGuardStats | null>(null);
  const [filter, setFilter] = useState<ReadingStateFilter>("all");
  const [detailsBookId, setDetailsBookId] = useState<string | null>(null);
  const [confirmRemoveBookId, setConfirmRemoveBookId] = useState<string | null>(null);
  const [activeSession, setActiveSession] = useState<AndroidOpenSessionResponse | null>(null);
  const [activeBook, setActiveBook] = useState<AndroidLibraryBook | null>(null);
  const [readerError, setReaderError] = useState<string | null>(null);
  const [remoteLiveStatus, setRemoteLiveStatus] = useState<AndroidPeerLiveStatus | null>(null);
  const [remoteBusy, setRemoteBusy] = useState(false);
  const [remoteError, setRemoteError] = useState<string | null>(null);
  const isActivelyReading = Boolean(activeSession && activeBook);

  const remoteOllamaErrorText = useCallback((code: string): string => {
    switch (code) {
      case "SERVICE_UNAVAILABLE":
        return "Ollama isn't running on your laptop, or 'Host remote Ollama translation' is turned off in Windows Leaf Settings.";
      case "MODEL_MISSING":
        return "The supported translation model isn't installed in Ollama on your laptop.";
      case "MODEL_OUT_OF_MEMORY":
        return "Your laptop ran out of memory while loading the translation model.";
      case "MODEL_TIMEOUT":
      case "PEER_TIMEOUT":
        return "Loading the model on your laptop timed out. Try again.";
      case "PEER_OFFLINE":
        return "Paired laptop is offline or asleep. Make sure Windows Leaf is open.";
      case "MODEL_CANCELLED":
        return "Model request was cancelled.";
      default:
        return "Couldn't update the translation model on your laptop. Check Ollama and try again.";
    }
  }, []);

  const handlePeerSyncCompleted = useCallback(async () => {
    const [libRes, setRes, trRes] = await Promise.all([
      bridge.listLibrary(),
      bridge.getSettings(),
      bridge.listTranslationProviders(),
    ]);
    if (libRes.ok) setBooks(libRes.value);
    if (setRes.ok) setSettings(setRes.value);
    if (trRes.ok) setTranslationSnapshot(trRes.value);
  }, [bridge]);

  const refreshRemoteStatus = useCallback(async () => {
    if (typeof bridge.queryPeerLiveStatus !== "function") return;
    const res = await bridge.queryPeerLiveStatus();
    if (res.ok) setRemoteLiveStatus(res.value);
  }, [bridge]);

  const onLoadRemoteOllama = useCallback(async () => {
    if (typeof bridge.loadRemoteOllama !== "function" || remoteBusy) return;
    setRemoteBusy(true);
    setRemoteError(null);
    try {
      const res = await bridge.loadRemoteOllama();
      if (res.ok) {
        setRemoteLiveStatus(res.value);
      } else {
        setRemoteError(remoteOllamaErrorText(res.error.code));
        void refreshRemoteStatus();
      }
    } finally {
      setRemoteBusy(false);
    }
  }, [bridge, remoteBusy, remoteOllamaErrorText, refreshRemoteStatus]);

  const onUnloadRemoteOllama = useCallback(async () => {
    if (typeof bridge.unloadRemoteOllama !== "function" || remoteBusy) return;
    setRemoteBusy(true);
    setRemoteError(null);
    try {
      const res = await bridge.unloadRemoteOllama();
      if (res.ok) {
        setRemoteLiveStatus(res.value);
      } else {
        setRemoteError(remoteOllamaErrorText(res.error.code));
        void refreshRemoteStatus();
      }
    } finally {
      setRemoteBusy(false);
    }
  }, [bridge, remoteBusy, remoteOllamaErrorText, refreshRemoteStatus]);

  useEffect(() => {
    if (activeTab === "settings" || isActivelyReading) {
      void updateTranslationSettings(() => bridge.listTranslationProviders());
      if (translationSnapshot?.current === "remote_ollama") {
        void refreshRemoteStatus();
      }
    }
    return () => { translationSettingsVersion.current += 1; };
  }, [activeTab, bridge, isActivelyReading, refreshRemoteStatus, translationSnapshot?.current, updateTranslationSettings]);
  const [isLoading, setIsLoading] = useState(true);
  const [isRemoving, setIsRemoving] = useState(false);
  const [diagnosticsOpen, setDiagnosticsOpen] = useState(false);
  const [verifyResult, setVerifyResult] = useState<VerifyResult>({ message: "Not run.", state: "idle" });
  const [downloadingFontId, setDownloadingFontId] = useState<string | null>(null);
  const [fontError, setFontError] = useState<string | null>(null);
  const [updateStatus, setUpdateStatus] = useState<AndroidAppUpdateStatus | null>(null);
  const [updateBannerDismissed, setUpdateBannerDismissed] = useState(false);
  const [updateBusy, setUpdateBusy] = useState(false);
  const updatePollTimerRef = useRef<number | null>(null);

  const [coverUrls, setCoverUrls] = useState<Record<string, string | null | undefined>>({});
  const [importBanner, setImportBanner] = useState<ImportBanner>(null);
  const [importNotice, setImportNotice] = useState<string | null>(null);
  const [isImporting, setIsImporting] = useState(false);
  const [importPrompts, setImportPrompts] = useState<ImportPrompt[]>([]);
  const [isResolvingPrompt, setIsResolvingPrompt] = useState(false);
  const [isRelinking, setIsRelinking] = useState(false);

  const detailsTriggerRef = useRef<HTMLElement | null>(null);
  const importPromptTriggerRef = useRef<HTMLElement | null>(null);
  const addBookTriggerRef = useRef<HTMLElement | null>(null);
  const removeTriggerRef = useRef<HTMLButtonElement | null>(null);
  const confirmCancelRef = useRef<HTMLButtonElement | null>(null);
  const conflictCancelRef = useRef<HTMLButtonElement | null>(null);
  const recoverCancelRef = useRef<HTMLButtonElement | null>(null);
  const mainContentRef = useRef<HTMLElement | null>(null);
  const readerBackHandlerRef = useRef<(() => boolean) | null>(null);
  const activeSessionRef = useRef<AndroidOpenSessionResponse | null>(null);
  const activeBookRef = useRef<AndroidLibraryBook | null>(null);
  const openRequestSeqRef = useRef(0);
  const removingRef = useRef(false);
  const pickInFlightRef = useRef(false);
  const consumeInFlightRef = useRef(false);
  const revalidateInFlightRef = useRef(false);
  const revalidateQueuedRef = useRef(false);
  const coverFetchesRef = useRef<Set<string>>(new Set());
  const pendingFocusRestoreRef = useRef<
    "after_remove" | "details_trigger" | "add_book_trigger" | "import_prompt_trigger" | null
  >(null);
  const fontsRef = useRef<AndroidFontRecord[]>([]);
  const downloadInFlightRef = useRef<Set<string>>(new Set());
  useEffect(() => { fontsRef.current = fonts; }, [fonts]);

  const activeImportPrompt = importPrompts[0] ?? null;

  const focusConnectedOrFallback = useCallback((preferred: HTMLElement | null) => {
    if (preferred && preferred.isConnected && typeof preferred.focus === "function") {
      preferred.focus();
      return;
    }
    const container = mainContentRef.current;
    const firstCard = container?.querySelector<HTMLElement>(".book-card-open");
    if (firstCard && firstCard.isConnected) {
      firstCard.focus();
      return;
    }
    const firstChip = container?.querySelector<HTMLElement>(".chip");
    if (firstChip && firstChip.isConnected) {
      firstChip.focus();
      return;
    }
    container?.focus();
  }, []);

  const refreshLibrary = useCallback(async () => {
    const [libraryRes, launchRes] = await Promise.all([bridge.listLibrary(), bridge.getLaunchState()]);
    if (libraryRes.ok) {
      setBooks(libraryRes.value);
      const validKeys = new Set(libraryRes.value.map((book) => `${book.id}:${book.accessGeneration}`));
      setCoverUrls((prev) => {
        let changed = false;
        const next: Record<string, string | null | undefined> = {};
        for (const [key, value] of Object.entries(prev)) {
          if (validKeys.has(key)) {
            next[key] = value;
          } else {
            changed = true;
          }
        }
        if (!changed && Object.keys(next).length === Object.keys(prev).length) return prev;
        return next;
      });
      for (const key of Array.from(coverFetchesRef.current)) {
        if (!validKeys.has(key)) coverFetchesRef.current.delete(key);
      }
    }
    if (launchRes.ok) setLaunch(launchRes.value);
    return { libraryRes, launchRes };
  }, [bridge]);

  const refreshAll = useCallback(async () => {
    const [launchRes, libraryRes, settingsRes, fontsRes, guardRes] = await Promise.all([
      bridge.getLaunchState(),
      bridge.listLibrary(),
      bridge.getSettings(),
      bridge.listFonts(),
      bridge.getGuardStats(),
    ]);
    if (launchRes.ok) setLaunch(launchRes.value);
    if (libraryRes.ok) {
      setBooks(libraryRes.value);
      const validKeys = new Set(libraryRes.value.map((book) => `${book.id}:${book.accessGeneration}`));
      setCoverUrls((prev) => {
        const next: Record<string, string | null | undefined> = {};
        for (const [key, value] of Object.entries(prev)) {
          if (validKeys.has(key)) next[key] = value;
        }
        return next;
      });
    }
    if (settingsRes.ok) setSettings(settingsRes.value);
    if (fontsRes.ok) {
      setFonts(fontsRes.value);
      for (const font of fontsRes.value) {
        if (font.installed) {
          void ensureShellFontLoaded(bridge, font);
        }
      }
    }
    if (guardRes.ok) setGuard(guardRes.value);
    return { launchRes, libraryRes };
  }, [bridge]);

  useEffect(() => {
    activeBookRef.current = activeBook;
  }, [activeBook]);

  const fontProvider = useMemo(() => createBridgeFontProvider(bridge, () => fontsRef.current), [bridge]);

  const onDownloadFont = useCallback(async (fontId: string) => {
    if (downloadInFlightRef.current.has(fontId)) return;
    downloadInFlightRef.current.add(fontId);
    setDownloadingFontId(fontId);
    setFontError(null);
    try {
      const result = await bridge.downloadFont({ fontId });
      if (!result.ok) {
        setFontError("Couldn't download this font right now. Check your connection and try again.");
        return;
      }
      const nextFont = result.value;
      setFonts((prev) => {
        const next = prev.some((font) => font.fontId === nextFont.fontId)
          ? prev.map((font) => (font.fontId === nextFont.fontId ? nextFont : font))
          : [...prev, nextFont];
        fontsRef.current = next;
        return next;
      });
      await ensureShellFontLoaded(bridge, nextFont);
    } catch {
      setFontError("Couldn't download this font right now. Check your connection and try again.");
    } finally {
      downloadInFlightRef.current.delete(fontId);
      setDownloadingFontId((current) => (current === fontId ? null : current));
    }
  }, [bridge]);

  const revalidateLibrary = useCallback(async () => {
    if (revalidateInFlightRef.current) {
      revalidateQueuedRef.current = true;
      return;
    }
    revalidateInFlightRef.current = true;
    try {
      do {
        revalidateQueuedRef.current = false;
        const result = await bridge.revalidateLibrary();
        if (!result.ok) continue;
        const nextBooks = result.value.books;
        const validIds = new Set(nextBooks.map((book) => book.id));
        const validCoverKeys = new Set(nextBooks.map((book) => `${book.id}:${book.accessGeneration}`));
        setBooks(nextBooks);
        setCoverUrls((prev) => {
          let changed = false;
          const next: Record<string, string | null | undefined> = {};
          for (const [key, value] of Object.entries(prev)) {
            if (validCoverKeys.has(key)) {
              next[key] = value;
            } else {
              changed = true;
            }
          }
          if (!changed && Object.keys(next).length === Object.keys(prev).length) return prev;
          return next;
        });
        for (const key of Array.from(coverFetchesRef.current)) {
          if (!validCoverKeys.has(key)) coverFetchesRef.current.delete(key);
        }
        const currentActive = activeBookRef.current;
        if (currentActive && !validIds.has(currentActive.id)) {
          const prevSession = activeSessionRef.current;
          activeSessionRef.current = null;
          setActiveSession(null);
          setActiveBook(null);
          setReaderError(null);
          if (prevSession) {
            void bridge.closeSession({ sessionId: prevSession.sessionId });
          }
        } else if (currentActive) {
          const updated = nextBooks.find((book) => book.id === currentActive.id) ?? null;
          if (updated) {
            setActiveBook(updated);
          }
        }
        if (result.value.erasedCount > 0) {
          setImportNotice(`Removed ${result.value.erasedCount} book${result.value.erasedCount === 1 ? "" : "s"} whose original file was deleted.`);
        }
      } while (revalidateQueuedRef.current);
    } finally {
      revalidateInFlightRef.current = false;
    }
  }, [bridge]);

  const openBook = useCallback(async (book: AndroidLibraryBook) => {
    const seq = ++openRequestSeqRef.current;
    setReaderError(null);
    setImportNotice(null);
    const previousSession = activeSessionRef.current;
    if (previousSession) {
      activeSessionRef.current = null;
      setActiveSession(null);
      await bridge.closeSession({ sessionId: previousSession.sessionId });
    }

    const result = await bridge.prepareOpenBook({ bookId: book.id });
    if (seq !== openRequestSeqRef.current) {
      if (result.ok && result.value.outcome === "opened" && result.value.session) {
        await bridge.closeSession({ sessionId: result.value.session.sessionId });
      }
      return;
    }

    if (!result.ok) {
      setActiveBook(null);
      activeSessionRef.current = null;
      setActiveSession(null);
      setReaderError(`Couldn't open "${book.title}" (${result.error.code}).`);
      setActiveTab("home");
      return;
    }

    const prepared = result.value;
    switch (prepared.outcome) {
      case "opened": {
        if (!prepared.session || !prepared.book) {
          setActiveBook(null);
          activeSessionRef.current = null;
          setActiveSession(null);
          setReaderError(`Couldn't open "${book.title}".`);
          setActiveTab("home");
          return;
        }
        activeSessionRef.current = prepared.session;
        setActiveSession(prepared.session);
        setActiveBook(prepared.book);
        setActiveTab("home");
        void refreshLibrary();
        return;
      }
      case "source_changed": {
        await refreshLibrary();
        setImportNotice(prepared.message || "This file changed since Leaf last opened it.");
        if (prepared.conflictItem) {
          if (
            prepared.conflictItem.outcome === "needs_replacement_confirmation" &&
            prepared.conflictItem.pendingToken
          ) {
            if (!importPromptTriggerRef.current) {
              importPromptTriggerRef.current = (document.activeElement as HTMLElement | null) ?? null;
            }
            setImportPrompts((prev) => [...prev, { kind: "conflict", item: prepared.conflictItem! }]);
          } else if (prepared.conflictItem.outcome === "error") {
            setImportBanner({ tone: "error", lines: [prepared.conflictItem.message || friendlyImportError(prepared.conflictItem)] });
          }
        }
        return;
      }
      case "unavailable": {
        await refreshLibrary();
        const cloudNote = prepared.cloudOfflineHint
          ? " Cloud-stored files must be made available offline on this device. Leaf never copies them into an app collection."
          : "";
        const baseMessage = prepared.message || "This book is temporarily unavailable.";
        const message = prepared.cloudOfflineHint && !/cloud|offline|never copies/i.test(baseMessage)
          ? `${baseMessage}${cloudNote}`
          : baseMessage;
        setImportBanner({ tone: "info", lines: [message] });
        setDetailsBookId(book.id);
        return;
      }
      case "erased": {
        await refreshLibrary();
        if (activeBookRef.current?.id === book.id) {
          const prevSession = activeSessionRef.current;
          activeSessionRef.current = null;
          setActiveSession(null);
          setActiveBook(null);
          setReaderError(null);
          if (prevSession) void bridge.closeSession({ sessionId: prevSession.sessionId });
        }
        setImportNotice(prepared.message || "This book's original file was deleted, so Leaf removed it from your library.");
        return;
      }
      case "error":
      default: {
        setActiveBook(null);
        activeSessionRef.current = null;
        setActiveSession(null);
        setReaderError(prepared.message || `Couldn't open "${book.title}".`);
        setActiveTab("home");
        return;
      }
    }
  }, [bridge, refreshLibrary]);

  const pendingOpenAfterPromptsRef = useRef<AndroidLibraryBook | null>(null);

  const processImportItems = useCallback(async (items: AndroidImportItem[], entryPoint: AndroidImportEntryPoint) => {
    if (items.length === 0) return;

    const succeeded = items.some((item) => item.outcome === "imported" || item.outcome === "duplicate_preserved");
    if (succeeded) {
      await refreshLibrary();
    }

    const prompts: ImportPrompt[] = [];
    for (const item of items) {
      if (item.outcome === "needs_replacement_confirmation" || item.outcome === "needs_package_conflict_choice") {
        prompts.push({ kind: "conflict", item });
      } else if (item.outcome === "needs_persistent_pick") {
        prompts.push({ kind: "recover", item, recoveryError: null });
      }
    }

    const openItem = items.find((item) => item.shouldOpenReader && item.book && !isPromptOutcome(item.outcome));
    if (openItem && openItem.book) {
      if (prompts.length === 0) {
        await openBook(openItem.book);
      } else {
        pendingOpenAfterPromptsRef.current = openItem.book;
      }
    } else {
      const banner = summarizeImportBatch(items, entryPoint);
      if (banner) {
        setImportBanner(banner);
      }
      if (entryPoint === "share_to_leaf" && (succeeded || items.some((i) => i.outcome !== "cancelled"))) {
        activeSessionRef.current = null;
        setActiveSession(null);
        setActiveBook(null);
        setActiveTab("home");
      }
      if (entryPoint === "picker" && (succeeded || items.some((i) => i.outcome === "error"))) {
        setActiveTab("home");
      }
    }

    if (prompts.length > 0) {
      if (!importPromptTriggerRef.current) {
        importPromptTriggerRef.current = (document.activeElement as HTMLElement | null) ?? null;
      }
      setImportPrompts((prev) => [...prev, ...prompts]);
    }
  }, [openBook, refreshLibrary]);

  const handleImportBatchResult = useCallback(async (result: { ok: true; value: AndroidImportBatchResponse } | { ok: false; error: { code: string } }) => {
    if (!result.ok) {
      setImportBanner({ tone: "error", lines: [`Couldn't import books (${result.error.code}).`] });
      return;
    }
    if (result.value.cancelled) return;
    await processImportItems(result.value.items, result.value.entryPoint);
  }, [processImportItems]);

  const onAddBook = useCallback(async (trigger: HTMLElement | null) => {
    if (pickInFlightRef.current) return;
    addBookTriggerRef.current = trigger;
    importPromptTriggerRef.current = trigger;
    pickInFlightRef.current = true;
    setIsImporting(true);
    setImportNotice(null);
    try {
      const result = await bridge.pickBooks();
      await handleImportBatchResult(result);
    } finally {
      pickInFlightRef.current = false;
      setIsImporting(false);
    }
  }, [bridge, handleImportBatchResult]);

  const consumePendingQueuedRef = useRef(false);

  const consumePendingImports = useCallback(async () => {
    if (consumeInFlightRef.current) {
      consumePendingQueuedRef.current = true;
      return;
    }
    consumeInFlightRef.current = true;
    try {
      do {
        consumePendingQueuedRef.current = false;
        const result = await bridge.consumePendingImports();
        if (!result.ok) {
          // Silent on background consume failure to avoid noisy startup; picker path reports errors.
          continue;
        }
        if (result.value.cancelled || result.value.items.length === 0) continue;
        await processImportItems(result.value.items, result.value.entryPoint);
      } while (consumePendingQueuedRef.current);
    } finally {
      consumeInFlightRef.current = false;
    }
  }, [bridge, processImportItems]);

  useEffect(() => {
    let mounted = true;
    void (async () => {
      setIsLoading(true);
      await refreshAll();
      if (!mounted) return;
      setActiveTab("home");
      setIsLoading(false);
      await consumePendingImports();
      if (!mounted) return;
      await revalidateLibrary();
      if (!mounted) return;
      const updateRes = await bridge.checkAppUpdates();
      if (mounted && updateRes.ok) {
        setUpdateStatus(updateRes.value);
      }
    })();
    return () => {
      mounted = false;
    };
  }, [bridge, consumePendingImports, refreshAll, revalidateLibrary]);

  useEffect(() => {
    if (updatePollTimerRef.current !== null) {
      window.clearTimeout(updatePollTimerRef.current);
      updatePollTimerRef.current = null;
    }
    if (updateStatus?.state !== "checking" && updateStatus?.state !== "downloading") {
      return;
    }
    let cancelled = false;
    updatePollTimerRef.current = window.setTimeout(() => {
      updatePollTimerRef.current = null;
      void (async () => {
        const res = await bridge.getAppUpdateStatus();
        if (!cancelled && res.ok) {
          setUpdateStatus(res.value);
        }
      })();
    }, 1000);
    return () => {
      cancelled = true;
      if (updatePollTimerRef.current !== null) {
        window.clearTimeout(updatePollTimerRef.current);
        updatePollTimerRef.current = null;
      }
    };
  }, [bridge, updateStatus]);

  useEffect(() => {
    const refreshUpdateStatus = () => {
      void (async () => {
        const res = await bridge.getAppUpdateStatus();
        if (res.ok) setUpdateStatus(res.value);
      })();
    };
    const onVisibility = () => {
      if (document.visibilityState === "visible") refreshUpdateStatus();
    };
    window.addEventListener("focus", refreshUpdateStatus);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("focus", refreshUpdateStatus);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [bridge]);

  const onCheckUpdates = useCallback(async () => {
    if (updateBusy) return;
    setUpdateBusy(true);
    setUpdateBannerDismissed(false);
    try {
      const res = await bridge.checkAppUpdates();
      if (res.ok) setUpdateStatus(res.value);
    } finally {
      setUpdateBusy(false);
    }
  }, [bridge, updateBusy]);

  const onInstallUpdate = useCallback(async () => {
    if (updateBusy) return;
    setUpdateBusy(true);
    try {
      const res = await bridge.installAppUpdate();
      if (res.ok) setUpdateStatus(res.value);
    } finally {
      setUpdateBusy(false);
    }
  }, [bridge, updateBusy]);

  useEffect(() => {
    const onFocus = () => { void consumePendingImports(); };
    const onPendingImports = () => { void consumePendingImports(); };
    const onVisibility = () => {
      if (document.visibilityState === "visible") {
        void consumePendingImports();
      }
    };
    window.addEventListener("focus", onFocus);
    window.addEventListener("leaf-pending-imports", onPendingImports);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("focus", onFocus);
      window.removeEventListener("leaf-pending-imports", onPendingImports);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [consumePendingImports]);

  useEffect(() => {
    const onFocus = () => { void revalidateLibrary(); };
    const onVisibility = () => {
      if (document.visibilityState === "visible") {
        void revalidateLibrary();
      }
    };
    window.addEventListener("focus", onFocus);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("focus", onFocus);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [revalidateLibrary]);

  // Cover fetching for visible books
  useEffect(() => {
    const wanted = books.filter((book) => book.hasCover);
    for (const book of wanted) {
      const key = `${book.id}:${book.accessGeneration}`;
      if (coverUrls[key] !== undefined) continue;
      if (coverFetchesRef.current.has(key)) continue;
      coverFetchesRef.current.add(key);
      void (async () => {
        const result = await bridge.getBookCover({ bookId: book.id });
        if (!result.ok) {
          setCoverUrls((prev) => (prev[key] !== undefined ? prev : { ...prev, [key]: null }));
          return;
        }
        const url = result.value.dataUrl;
        setCoverUrls((prev) => ({ ...prev, [key]: url }));
      })();
    }
  }, [books, bridge, coverUrls]);

  const counts = useMemo(() => countBooksByFilter(books), [books]);
  const visibleBooks = useMemo(() => filterBooks(books, filter), [books, filter]);
  const continueBook = useMemo(() => getContinueReadingBook(books), [books]);
  const detailsBook = useMemo(() => (detailsBookId ? books.find((book) => book.id === detailsBookId) ?? null : null), [books, detailsBookId]);
  const confirmBook = useMemo(() => (confirmRemoveBookId ? books.find((book) => book.id === confirmRemoveBookId) ?? null : null), [books, confirmRemoveBookId]);

  const goToTab = useCallback((tab: Tab) => {
    setActiveTab((prev) => {
      if (tab === "home" && prev !== "home") {
        void revalidateLibrary();
      }
      return tab;
    });
  }, [revalidateLibrary]);

  const closeDetails = useCallback(() => {
    pendingFocusRestoreRef.current = "details_trigger";
    setDetailsBookId(null);
  }, []);

  const closeConfirmRemove = useCallback(() => {
    setConfirmRemoveBookId(null);
  }, []);

  const dismissImportBanner = useCallback(() => {
    setImportBanner(null);
    setImportNotice(null);
  }, []);

  const closeImportPrompt = useCallback((restoreFocus: boolean) => {
    setImportPrompts((prev) => prev.slice(1));
    if (restoreFocus) {
      pendingFocusRestoreRef.current = "import_prompt_trigger";
    }
  }, []);

  const onCancelImportPrompt = useCallback(async () => {
    if (!activeImportPrompt || isResolvingPrompt) return;
    const token = activeImportPrompt.item.pendingToken;
    if (token) {
      setIsResolvingPrompt(true);
      try {
        await bridge.resolveImportConflict({ pendingToken: token, action: "cancel" });
      } finally {
        setIsResolvingPrompt(false);
      }
    }
    pendingOpenAfterPromptsRef.current = null;
    closeImportPrompt(true);
  }, [activeImportPrompt, bridge, closeImportPrompt, isResolvingPrompt]);

  const onResolveConflict = useCallback(async (action: "replace" | "add_separately" | "cancel") => {
    if (!activeImportPrompt || activeImportPrompt.kind !== "conflict" || isResolvingPrompt) return;
    const token = activeImportPrompt.item.pendingToken;
    if (!token) {
      closeImportPrompt(true);
      return;
    }
    if (action === "cancel") {
      await onCancelImportPrompt();
      return;
    }
    setIsResolvingPrompt(true);
    try {
      const result = await bridge.resolveImportConflict({ pendingToken: token, action });
      if (!result.ok) {
        setImportBanner({ tone: "error", lines: [`Couldn't resolve the import (${result.error.code}).`] });
        closeImportPrompt(true);
        return;
      }
      const resolved = result.value;
      if (resolved.outcome === "imported" || resolved.outcome === "duplicate_preserved") {
        await refreshLibrary();
        if (resolved.locatorReset) {
          setImportNotice("The original file changed. Reading position was reset to the beginning.");
        }
        if (action === "replace") {
          const replacedId = activeImportPrompt.item.existingBookId ?? resolved.book?.id ?? null;
          if (replacedId && activeBook?.id === replacedId) {
            activeSessionRef.current = null;
            setActiveSession(null);
            setActiveBook(null);
            setReaderError(null);
          }
        }
        if (resolved.shouldOpenReader && resolved.book) {
          pendingOpenAfterPromptsRef.current = null;
          closeImportPrompt(false);
          // Restore focus target will be handled by reader view shift; clear trigger.
          importPromptTriggerRef.current = null;
          await openBook(resolved.book);
          return;
        }
        // Share-to-leaf / picker success: stay on Home.
        if (resolved.book && !resolved.shouldOpenReader) {
          setImportBanner({ tone: "info", lines: [`"${resolved.book.title}" is ready in your library.`] });
          setActiveTab("home");
        }
      } else if (resolved.outcome === "error") {
        setImportBanner({ tone: "error", lines: [friendlyImportError(resolved)] });
      } else if (isPromptOutcome(resolved.outcome)) {
        // Should not normally happen; queue it.
        setImportPrompts((prev) => {
          const rest = prev.slice(1);
          const next: ImportPrompt = resolved.outcome === "needs_persistent_pick"
            ? { kind: "recover", item: resolved, recoveryError: null }
            : { kind: "conflict", item: resolved };
          return [next, ...rest];
        });
        return;
      }

      const rest = importPrompts.slice(1);
      closeImportPrompt(rest.length === 0);
      if (rest.length === 0 && pendingOpenAfterPromptsRef.current) {
        const book = pendingOpenAfterPromptsRef.current;
        pendingOpenAfterPromptsRef.current = null;
        await openBook(book);
      }
    } finally {
      setIsResolvingPrompt(false);
    }
  }, [activeBook?.id, activeImportPrompt, bridge, closeImportPrompt, importPrompts, isResolvingPrompt, onCancelImportPrompt, openBook, refreshLibrary]);

  const onRecoverTemporaryGrant = useCallback(async () => {
    if (!activeImportPrompt || activeImportPrompt.kind !== "recover" || isResolvingPrompt) return;
    const token = activeImportPrompt.item.pendingToken;
    if (!token) {
      closeImportPrompt(true);
      return;
    }
    setIsResolvingPrompt(true);
    try {
      const result = await bridge.recoverTemporaryGrant({ pendingToken: token });
      if (!result.ok) {
        setImportPrompts((prev) => {
          if (prev.length === 0) return prev;
          const current = prev[0];
          if (!current || current.kind !== "recover") return prev;
          const next: ImportPrompt = { ...current, recoveryError: `Couldn't check that file (${result.error.code}). Try again.` };
          return [next, ...prev.slice(1)];
        });
        return;
      }
      if (result.value.cancelled) {
        // User cancelled the picker - keep the prompt open so they can retry or cancel cleanly.
        return;
      }
      const item = result.value.item;
      if (!item) {
        setImportPrompts((prev) => {
          if (prev.length === 0) return prev;
          const current = prev[0];
          if (!current || current.kind !== "recover") return prev;
          return [{ ...current, recoveryError: "Leaf couldn't finish linking that file. Try again." }, ...prev.slice(1)];
        });
        return;
      }
      if (item.outcome === "error") {
        const msg = item.errorCode === "SOURCE_CHANGED"
          ? "That file doesn't match the book Leaf was asked to keep. Pick the saved original EPUB, or cancel."
          : friendlyImportError(item);
        setImportPrompts((prev) => {
          if (prev.length === 0) return prev;
          const current = prev[0];
          if (!current || current.kind !== "recover") return prev;
          return [{ ...current, recoveryError: msg }, ...prev.slice(1)];
        });
        return;
      }
      if (item.outcome === "imported" || item.outcome === "duplicate_preserved") {
        await refreshLibrary();
        const rest = importPrompts.slice(1);
        closeImportPrompt(rest.length === 0);
        if (item.shouldOpenReader && item.book) {
          pendingOpenAfterPromptsRef.current = null;
          importPromptTriggerRef.current = null;
          await openBook(item.book);
          return;
        }
        if (item.book) {
          setImportBanner({ tone: "info", lines: [`"${item.book.title}" is ready in your library. The original file stays where it is.`] });
        }
        setActiveTab("home");
        if (rest.length === 0 && pendingOpenAfterPromptsRef.current) {
          const book = pendingOpenAfterPromptsRef.current;
          pendingOpenAfterPromptsRef.current = null;
          await openBook(book);
        }
        return;
      }
      if (isPromptOutcome(item.outcome)) {
        // e.g. needs conflict choice after recovery
        setImportPrompts((prev) => {
          const rest = prev.slice(1);
          const next: ImportPrompt = item.outcome === "needs_persistent_pick"
            ? { kind: "recover", item, recoveryError: null }
            : { kind: "conflict", item };
          return [next, ...rest];
        });
        return;
      }
      // cancelled or other
      closeImportPrompt(importPrompts.length <= 1);
    } finally {
      setIsResolvingPrompt(false);
    }
  }, [activeImportPrompt, bridge, closeImportPrompt, importPrompts, isResolvingPrompt, openBook, refreshLibrary]);

  const handleBack = useCallback((): boolean => {
    if (confirmRemoveBookId) {
      closeConfirmRemove();
      return true;
    }
    if (activeImportPrompt) {
      void onCancelImportPrompt();
      return true;
    }
    if (detailsBookId) {
      closeDetails();
      return true;
    }
    if (isActivelyReading && readerBackHandlerRef.current) {
      return readerBackHandlerRef.current();
    }
    if (isActivelyReading) {
      activeSessionRef.current = null;
      setActiveSession(null);
      setActiveBook(null);
      setActiveTab("home");
      return true;
    }
    if (activeTab === "settings") {
      setActiveTab("home");
      void revalidateLibrary();
      return true;
    }
    return false;
  }, [activeImportPrompt, activeTab, closeConfirmRemove, closeDetails, confirmRemoveBookId, detailsBookId, isActivelyReading, onCancelImportPrompt, revalidateLibrary]);

  useEffect(() => {
    if (!onRegisterBackHandler) return;
    onRegisterBackHandler(handleBack);
  }, [handleBack, onRegisterBackHandler]);

  useEffect(() => {
    const w = window as unknown as { __leafHandleBack?: () => boolean };
    w.__leafHandleBack = handleBack;
    return () => {
      if (w.__leafHandleBack === handleBack) w.__leafHandleBack = undefined;
    };
  }, [handleBack]);

  useEffect(() => {
    if (confirmRemoveBookId || detailsBookId || activeImportPrompt) {
      return;
    }
    const mode = pendingFocusRestoreRef.current;
    if (!mode) {
      return;
    }
    pendingFocusRestoreRef.current = null;
    if (mode === "add_book_trigger") {
      focusConnectedOrFallback(addBookTriggerRef.current);
    } else if (mode === "details_trigger") {
      focusConnectedOrFallback(detailsTriggerRef.current);
    } else if (mode === "import_prompt_trigger") {
      focusConnectedOrFallback(importPromptTriggerRef.current ?? addBookTriggerRef.current);
    } else if (mode === "after_remove") {
      focusConnectedOrFallback(null);
    }
  }, [activeImportPrompt, books, confirmRemoveBookId, detailsBookId, focusConnectedOrFallback]);

  useEffect(() => {
    if (detailsBookId && !books.some((book) => book.id === detailsBookId)) {
      pendingFocusRestoreRef.current = "after_remove";
      setDetailsBookId(null);
      setConfirmRemoveBookId(null);
    }
  }, [books, detailsBookId]);

  const onOpenFromDetails = useCallback(async (book: AndroidLibraryBook) => {
    setDetailsBookId(null);
    await openBook(book);
  }, [openBook]);

  const onRelinkBook = useCallback(async (book: AndroidLibraryBook) => {
    if (isRelinking) return;
    setIsRelinking(true);
    setImportBanner(null);
    setImportNotice(null);
    try {
      const result = await bridge.relinkBook({ bookId: book.id });
      if (!result.ok) {
        setImportBanner({ tone: "error", lines: [`Couldn't re-select that file (${result.error.code}).`] });
        return;
      }
      const value = result.value;
      if (value.cancelled) {
        return;
      }
      const item = value.item;
      if (!item) {
        setImportBanner({ tone: "error", lines: ["Couldn't re-select that file."] });
        return;
      }
      if (item.outcome === "duplicate_preserved") {
        await refreshLibrary();
        pendingFocusRestoreRef.current = "details_trigger";
        setDetailsBookId(null);
        setImportNotice(item.message || "File access restored. Your reading place was preserved.");
        return;
      }
      if (item.outcome === "needs_replacement_confirmation") {
        if (item.pendingToken) {
          importPromptTriggerRef.current = detailsTriggerRef.current ?? (document.activeElement as HTMLElement | null);
          pendingFocusRestoreRef.current = null;
          setDetailsBookId(null);
          setImportPrompts((prev) => [...prev, { kind: "conflict", item }]);
          return;
        }
        setImportBanner({ tone: "error", lines: [item.message || "This file needs confirmation, but the request could not be completed."] });
        return;
      }
      if (item.outcome === "error") {
        setImportBanner({ tone: "error", lines: [item.message || friendlyImportError(item)] });
        return;
      }
      await refreshLibrary();
      if (item.message) {
        setImportNotice(item.message);
      }
    } finally {
      setIsRelinking(false);
    }
  }, [bridge, isRelinking, refreshLibrary]);

  const onConfirmRemove = useCallback(async () => {
    if (!confirmRemoveBookId || removingRef.current) return;
    removingRef.current = true;
    setIsRemoving(true);
    const bookId = confirmRemoveBookId;
    try {
      const result = await bridge.removeBook({ bookId, confirmed: true });
      if (result.ok) {
        pendingFocusRestoreRef.current = "after_remove";
        setConfirmRemoveBookId(null);
        setDetailsBookId(null);
        const libraryRes = await bridge.listLibrary();
        if (libraryRes.ok) {
          setBooks(libraryRes.value);
          const validKeys = new Set(libraryRes.value.map((book) => `${book.id}:${book.accessGeneration}`));
          setCoverUrls((prev) => {
            const next: Record<string, string | null | undefined> = {};
            for (const [key, value] of Object.entries(prev)) {
              if (validKeys.has(key)) next[key] = value;
            }
            return next;
          });
        }
        if (activeBook?.id === bookId) {
          activeSessionRef.current = null;
          setActiveSession(null);
          setActiveBook(null);
        }
      } else {
        setReaderError(`Couldn't remove book (${result.error.code}).`);
        setConfirmRemoveBookId(null);
      }
    } finally {
      removingRef.current = false;
      setIsRemoving(false);
    }
  }, [activeBook?.id, bridge, confirmRemoveBookId]);

  const onRunSelfCheck = useCallback(async () => {
    setVerifyResult({ message: "Running self-check…", state: "idle" });
    const checks: string[] = [];

    const launchRes = await bridge.getLaunchState();
    checks.push(launchRes.ok ? "launch:ok" : `launch:${launchRes.error.code}`);
    const libraryRes = await bridge.listLibrary();
    checks.push(libraryRes.ok ? "library:ok" : `library:${libraryRes.error.code}`);
    const settingsRes = await bridge.getSettings();
    checks.push(settingsRes.ok ? "settings:ok" : `settings:${settingsRes.error.code}`);
    const guardRes = await bridge.getGuardStats();
    checks.push(guardRes.ok ? "guard:ok" : `guard:${guardRes.error.code}`);

    const leakingPlugin = {
      async getLaunchState() {
        return {
          ok: true,
          value: {
            hasSavedInstanceState: false,
            coldLaunchOpensLibrary: true,
            bookCount: 1,
            documentUri: "content://com.android.providers/secret/book.epub",
          },
        } as unknown;
      },
    } as unknown as LeafBridgePlugin;
    const leakingBridge = createLeafAndroidBridge(leakingPlugin);
    const leaked = await leakingBridge.getLaunchState();
    const leakedRejected = !leaked.ok && leaked.error.code === "SERVICE_UNAVAILABLE";
    checks.push(`leak:${leakedRejected ? "rejected" : "accepted"}`);

    let removeCalled = false;
    const removePlugin = {
      async removeBook() {
        removeCalled = true;
        return { ok: true, value: { removed: true, bookId: "00000000-0000-4000-8000-000000000001" } };
      },
    } as unknown as LeafBridgePlugin;
    const removeBridge = createLeafAndroidBridge(removePlugin);
    const unconfirmed = await removeBridge.removeBook({
      bookId: "00000000-0000-4000-8000-000000000001",
      confirmed: false as unknown as true,
    });
    const unconfirmedRejected = !unconfirmed.ok && unconfirmed.error.code === "INVALID_REQUEST" && removeCalled === false;
    checks.push(`unconfirmed:${unconfirmedRejected ? "rejected" : "accepted"}`);

    let saveCalled = false;
    const savePlugin = {
      async saveLocator() {
        saveCalled = true;
        return { ok: true, value: { saved: true, bookId: "00000000-0000-4000-8000-000000000001", accessGeneration: 1 } };
      },
    } as unknown as LeafBridgePlugin;
    const saveBridge = createLeafAndroidBridge(savePlugin);
    const forbidden = await saveBridge.saveLocator({
      sessionId: "00000000-0000-4000-8000-000000000002",
      bookId: "00000000-0000-4000-8000-000000000001",
      location: { href: "chapter-1.xhtml", selectionText: "secret selection" } as unknown as { href: string },
      progress: 0.25,
    });
    const forbiddenRejected = !forbidden.ok && forbidden.error.code === "INVALID_REQUEST" && saveCalled === false;
    checks.push(`forbidden:${forbiddenRejected ? "rejected" : "accepted"}`);

    const allPassed = leakedRejected && unconfirmedRejected && forbiddenRejected && launchRes.ok && libraryRes.ok && settingsRes.ok && guardRes.ok;
    setVerifyResult({ message: allPassed ? "A06 bridge foundation: PASS" : `A06 bridge foundation: FAIL (${checks.join(", ")})`, state: allPassed ? "pass" : "error" });
    await refreshAll();
  }, [bridge, refreshAll]);

  const showFab = activeTab === "home";
  const browseLabel = "Home";
  const currentBookForReader = activeBook;

  const onCoverResolved = useCallback((key: string, url: string | null) => {
    setCoverUrls((prev) => ({ ...prev, [key]: url }));
  }, []);

  return (
    <div className={["app-shell", isActivelyReading ? "is-reading" : ""].filter(Boolean).join(" ")}>
      <div className="main-pane">
        {!isActivelyReading ? (
        <header className="topbar">
          <div className="topbar-left">
            <span className="topbar-brand-mark" aria-hidden="true">
              <LeafMark />
            </span>
            <div className="page-title-wrap">
              <p className="eyebrow">Leaf</p>
              <h1 className="page-title">{activeTab === "home" ? "Home" : "Settings"}</h1>
            </div>
          </div>
          <nav className="topbar-nav" aria-label="Main navigation">
            {(["home", "settings"] as Tab[]).map((tab) => (
              <button
                key={tab}
                type="button"
                className={["nav-item", activeTab === tab ? "active" : ""].filter(Boolean).join(" ")}
                aria-current={activeTab === tab ? "page" : undefined}
                onClick={() => goToTab(tab)}
                data-nav={tab}
              >
                <NavIcon name={tab} />
                <span className="nav-label">{tab === "home" ? "Home" : "Settings"}</span>
                {tab === "home" ? <span className="nav-badge">{counts.all}</span> : null}
              </button>
            ))}
          </nav>
          <div className="topbar-actions">
            {activeTab === "home" ? (
              <button type="button" className="btn-primary header-add-btn" onClick={(event) => { void onAddBook(event.currentTarget); }} disabled={isImporting} aria-busy={isImporting}>
                <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
                <span>{isImporting ? "Adding…" : "Add book"}</span>
              </button>
            ) : null}
          </div>
        </header>
        ) : null}

        <main className="content" id="main-content" tabIndex={-1} ref={mainContentRef}>
          {importBanner ? (
            <div className={["import-banner", importBanner.tone === "error" ? "is-error" : "is-info"].join(" ")} role="status" aria-live="polite">
              <div className="import-banner-lines">
                {importBanner.lines.map((line, index) => (
                  <p key={index} className="import-banner-line">{line}</p>
                ))}
              </div>
              <button type="button" className="btn-ghost import-banner-dismiss" onClick={dismissImportBanner} aria-label="Dismiss import message">Dismiss</button>
            </div>
          ) : null}

          {importNotice ? (
            <div className="inline-error" role="status" aria-live="polite">{importNotice}</div>
          ) : null}

          {!isActivelyReading && activeTab === "home" && !updateBannerDismissed
            && (updateStatus?.state === "ready" || updateStatus?.state === "permission_required") ? (
            <div className="update-banner" role="status" aria-live="polite" data-testid="home-update-banner">
              <div className="update-banner-copy">
                <p className="update-banner-title">
                  {updateStatus.latestVersion ? `Leaf ${updateStatus.latestVersion} is ready` : "An update is ready"}
                </p>
                <p className="update-banner-sub">
                  {updateStatus.state === "permission_required"
                    ? "Allow installs from Leaf in Android settings, then tap Install update."
                    : "Verified and ready to install in place."}
                </p>
              </div>
              <div className="update-banner-actions">
                <button
                  type="button"
                  className="btn-primary"
                  disabled={updateBusy}
                  onClick={() => { void onInstallUpdate(); }}
                >
                  Install update
                </button>
                <button
                  type="button"
                  className="btn-ghost"
                  aria-label="Dismiss update banner"
                  onClick={() => setUpdateBannerDismissed(true)}
                >
                  Later
                </button>
              </div>
            </div>
          ) : null}

          {!isActivelyReading && readerError ? (
            <div className="inline-error" role="status" aria-live="polite">{readerError}</div>
          ) : null}

          {isActivelyReading && activeSession && currentBookForReader ? (
            <div className="view-reader">
              <AndroidReaderView
                key={activeSession.sessionId}
                bridge={bridge}
                book={currentBookForReader}
                session={activeSession}
                settings={settings}
                browseLabel={browseLabel}
                adapterFactory={readerAdapterFactory}
                fonts={fonts}
                downloadingFontId={downloadingFontId}
                fontError={fontError}
                onDownloadFont={onDownloadFont}
                fontProvider={fontProvider}
                translationSnapshot={translationSnapshot}
                onTranslationSnapshot={setTranslationSnapshot}
                onChooseTranslationProvider={(provider) => updateTranslationSettings(() => bridge.chooseTranslationProvider(provider))}
                remoteLiveStatus={remoteLiveStatus}
                remoteBusy={remoteBusy}
                remoteError={remoteError}
                onRefreshRemoteStatus={refreshRemoteStatus}
                onLoadRemoteOllama={onLoadRemoteOllama}
                onUnloadRemoteOllama={onUnloadRemoteOllama}
                onRegisterReaderBackHandler={(handler) => { readerBackHandlerRef.current = handler; }}
                onBack={() => {
                  activeSessionRef.current = null;
                  setActiveSession(null);
                  setActiveBook(null);
                  setActiveTab("home");
                  void refreshLibrary();
                }}
                onSettingsChange={(next) => { setSettings(next); }}
                onProgressSaved={(bookId, overallProgress) => {
                  setBooks((prev) => prev.map((b) => (b.id === bookId ? { ...b, progress: Math.max(0, Math.min(1, overallProgress)) } : b)));
                  setActiveBook((prev) => (prev && prev.id === bookId ? { ...prev, progress: Math.max(0, Math.min(1, overallProgress)) } : prev));
                }}
                onSessionInvalidated={(_bookId, message) => {
                  setActiveSession(null);
                  activeSessionRef.current = null;
                  setActiveBook(null);
                  setImportNotice(message);
                  setActiveTab("home");
                  void refreshLibrary();
                }}
              />
            </div>
          ) : null}

          {!isActivelyReading && activeTab === "home" ? (
            <div className={["view-home", !isLoading && continueBook ? "has-hero" : ""].filter(Boolean).join(" ")}>
              {isLoading ? <p className="muted">Loading your library…</p> : null}

              {!isLoading && books.length === 0 ? (
                <section className="empty-shelf-card" aria-labelledby="home-empty-title">
                  <p className="empty-kicker">Your shelf</p>
                  <h2 id="home-empty-title" className="empty-title">A quiet place for your books</h2>
                  <p className="empty-copy">Add an EPUB you already have on this device. Leaf keeps the original file where it is and remembers your place locally.</p>
                  <button type="button" className="btn-primary" onClick={(event) => { void onAddBook(event.currentTarget); }} disabled={isImporting}>
                    <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
                    <span>{isImporting ? "Adding…" : "Add book"}</span>
                  </button>
                </section>
              ) : null}

              {!isLoading && continueBook ? (
                <section className="continue-card" aria-labelledby="continue-reading-title">
                  <div className="continue-cover-wrap">
                    <BookCover book={continueBook} coverUrls={coverUrls} onCoverResolved={onCoverResolved} className="continue-cover" />
                  </div>
                  <div className="continue-body">
                    <p className="continue-kicker">Continue reading</p>
                    <h2 id="continue-reading-title" className="continue-title">{continueBook.title}</h2>
                    <p className="continue-author">{continueBook.author}</p>
                    <div className="progress-row">
                      <div className="progress-track" aria-hidden="true">
                        <div className="progress-fill" style={{ width: `${formatProgressPercent(continueBook.progress)}%` }} />
                      </div>
                      <span className="progress-label">{formatProgressPercent(continueBook.progress)}%</span>
                    </div>
                    {availabilityLabel(continueBook.availability) ? (
                      <p className="availability-note">{availabilityLabel(continueBook.availability)}</p>
                    ) : null}
                  </div>
                  <div className="continue-actions">
                    <button type="button" className="btn-primary" onClick={() => { void openBook(continueBook); }}>Continue</button>
                  </div>
                </section>
              ) : null}

              {!isLoading && books.length > 0 ? (
                <section className="section library-section" aria-labelledby="library-section-title">
                  <div className="library-header-row">
                    <h2 id="library-section-title" className="section-title">Library</h2>
                    <p className="library-count" aria-live="polite">{counts.all} {counts.all === 1 ? "book" : "books"}</p>
                  </div>

                  <div className="chips" role="toolbar" aria-label="Library filters">
                    {FILTERS.map((item) => {
                      const count = item.id === "all" ? counts.all : item.id === "reading" ? counts.reading : item.id === "to_read" ? counts.to_read : counts.finished;
                      return (
                        <button
                          key={item.id}
                          type="button"
                          className={["chip", filter === item.id ? "active" : ""].filter(Boolean).join(" ")}
                          aria-pressed={filter === item.id}
                          onClick={() => setFilter(item.id)}
                        >
                          <span>{item.label}</span>
                          <span className="chip-count">{count}</span>
                        </button>
                      );
                    })}
                  </div>

                  {visibleBooks.length === 0 ? (
                    <section className="empty-filter-card" aria-labelledby="empty-filter-title">
                      <p className="empty-kicker">Filter</p>
                      <h3 id="empty-filter-title" className="empty-title">No books in {byFilterLabel(filter)}</h3>
                      <p className="empty-copy">Nothing matches this view right now. Your other books are still on the shelf.</p>
                      <button type="button" className="btn-secondary" onClick={() => setFilter("all")}>Show all books</button>
                    </section>
                  ) : (
                    <div className="book-grid library-grid">
                      {visibleBooks.map((book) => (
                        <BookCard
                          key={book.id}
                          book={book}
                          coverUrls={coverUrls}
                          onCoverResolved={onCoverResolved}
                          onOpen={(item) => { void openBook(item); }}
                          onMore={(item, trigger) => { detailsTriggerRef.current = trigger; setDetailsBookId(item.id); }}
                        />
                      ))}
                    </div>
                  )}
                </section>
              ) : null}
            </div>
          ) : null}

          {!isActivelyReading && activeTab === "settings" ? (
            <div className="view-settings">
              <div
                ref={settingsTabListRef}
                className="settings-tabs"
                role="tablist"
                aria-label="Settings sections"
                onKeyDown={(event) => {
                  const index = SETTINGS_SECTIONS.findIndex((item) => item.id === settingsSection);
                  let nextIndex: number | null = null;
                  if (event.key === "ArrowRight") nextIndex = (index + 1) % SETTINGS_SECTIONS.length;
                  else if (event.key === "ArrowLeft") nextIndex = (index - 1 + SETTINGS_SECTIONS.length) % SETTINGS_SECTIONS.length;
                  else if (event.key === "Home") nextIndex = 0;
                  else if (event.key === "End") nextIndex = SETTINGS_SECTIONS.length - 1;
                  if (nextIndex === null) return;
                  event.preventDefault();
                  const targetSection = SETTINGS_SECTIONS[nextIndex].id;
                  setSettingsSection(targetSection);
                  settingsTabListRef.current?.querySelector<HTMLButtonElement>(`#settings-tab-${targetSection}`)?.focus();
                }}
              >
                {SETTINGS_SECTIONS.map((section) => {
                  const active = settingsSection === section.id;
                  const showUpdateDot = section.id === "app"
                    && (updateStatus?.state === "ready" || updateStatus?.state === "permission_required");
                  return (
                    <button
                      key={section.id}
                      id={`settings-tab-${section.id}`}
                      type="button"
                      role="tab"
                      aria-selected={active}
                      aria-controls={`settings-panel-${section.id}`}
                      tabIndex={active ? 0 : -1}
                      data-settings-tab={section.id}
                      className={["settings-tab", active ? "active" : ""].filter(Boolean).join(" ")}
                      onClick={() => setSettingsSection(section.id)}
                    >
                      <SettingsSectionIcon section={section.id} />
                      <span className="settings-tab-label">
                        <span>{section.label}</span>
                        {showUpdateDot ? <span className="settings-tab-dot" aria-label="Update available" /> : null}
                      </span>
                    </button>
                  );
                })}
              </div>

              <div
                id={`settings-panel-${settingsSection}`}
                role="tabpanel"
                aria-labelledby={`settings-tab-${settingsSection}`}
                className="settings-section-stack"
              >
                {settingsSection === "reading" ? (() => {
                  const normalized = normalizeReaderSettings(settings);
                  const effectiveLayout = resolveEffectivePageLayout(normalized.mode, normalized.pageLayout, typeof window !== "undefined" ? window.innerWidth : 1024);
                  const installedFamilies = fonts.filter((font) => font.installed).map((font) => font.familyName);
                  const resolved = resolveEffectiveAppearance(normalized.appearance, typeof window !== "undefined" ? window.innerWidth : 1024, effectiveLayout, installedFamilies);
                  const systemDark = typeof window !== "undefined" && typeof window.matchMedia === "function" && window.matchMedia("(prefers-color-scheme: dark)").matches;
                  const previewColors = appearanceColors(resolved.appearance, systemDark);
                  const previewMargin = Math.min(55, Math.round(resolved.appearance.margin / 2));
                  const onChangeSettings = async (next: Settings) => {
                    setSettings(next);
                    const saved = await bridge.saveSettings(next);
                    if (saved.ok) setSettings(saved.value);
                  };
                  return (
                    <>
                      <section className="panel settings-panel" aria-labelledby="reading-layout-title">
                        <div className="panel-heading">
                          <h2 id="reading-layout-title" className="panel-title">Layout</h2>
                          <p className="panel-note">Default reading flow and page spread used when opening books.</p>
                        </div>

                        <div className="reader-settings-group" role="group" aria-label="Reading mode">
                          <p className="reader-settings-label">Reading mode</p>
                          <div className="segmented-row">
                            <button type="button" className={["segmented-btn", normalized.mode === "continuous" ? "active" : ""].join(" ")} aria-pressed={normalized.mode === "continuous"} onClick={() => { void onChangeSettings({ ...normalized, mode: "continuous" }); }}>Continuous scrolling</button>
                            <button type="button" className={["segmented-btn", normalized.mode === "paginated" ? "active" : ""].join(" ")} aria-pressed={normalized.mode === "paginated"} onClick={() => { void onChangeSettings({ ...normalized, mode: "paginated" }); }}>Page-by-page</button>
                          </div>
                        </div>

                        <div className="reader-settings-group" role="group" aria-label="Page layout">
                          <p className="reader-settings-label">Page layout</p>
                          <div className="segmented-row">
                            <button type="button" className={["segmented-btn", normalized.pageLayout === "single" ? "active" : ""].join(" ")} aria-pressed={normalized.pageLayout === "single"} onClick={() => { void onChangeSettings({ ...normalized, pageLayout: "single" }); }}>Single page</button>
                            <button type="button" className={["segmented-btn", normalized.pageLayout === "double" ? "active" : ""].join(" ")} aria-pressed={normalized.pageLayout === "double"} onClick={() => { void onChangeSettings({ ...normalized, pageLayout: "double" }); }}>Two pages</button>
                          </div>
                          {normalized.pageLayout === "double" && (typeof window !== "undefined" ? window.innerWidth : 1024) < 760 ? (
                            <p className="reader-settings-note">Two pages turns on automatically on wider screens or in landscape.</p>
                          ) : null}
                        </div>
                      </section>

                      <section className="panel settings-panel" aria-labelledby="reading-settings-title">
                        <div className="panel-heading">
                          <h2 id="reading-settings-title" className="panel-title">Appearance &amp; fonts</h2>
                          <p className="panel-note">Stored locally on this device and applied the next time you open a book.</p>
                        </div>

                        <div className="reader-settings-group" aria-label="Reading appearance preview">
                          <p className="reader-settings-label">Preview</p>
                          <div
                            className="type-preview"
                            style={{
                              background: previewColors.background,
                              color: previewColors.color,
                              padding: `${previewMargin}px`,
                              fontFamily: `"${resolved.appearance.fontFamily}", sans-serif`,
                              fontSize: `${resolved.appearance.fontSize}px`,
                              lineHeight: String(resolved.appearance.lineHeight),
                            }}
                          >
                            <p style={{ margin: 0, marginBottom: `${resolved.appearance.paragraphSpacing}em` }}>
                              Leaf keeps your reading place and appearance on this device.
                            </p>
                            <p style={{ margin: 0 }}>
                              This preview shows your font, spacing, and color choices.
                            </p>
                          </div>
                        </div>

                        <AndroidAppearancePanel
                          idPrefix="settings"
                          surface="settings"
                          appearance={normalized.appearance}
                          fonts={fonts}
                          downloadingFontId={downloadingFontId}
                          fontError={fontError}
                          marginClamped={resolved.marginClamped}
                          requestedMargin={normalized.appearance.margin}
                          onChangeAppearance={(appearance) => { void onChangeSettings({ ...normalized, appearance }); }}
                          onDownloadFont={onDownloadFont}
                        />

                        <p className="panel-note">Summary: {settingsSummary(settings ?? { ...normalized, appearance: { ...normalized.appearance, fontFamily: normalized.appearance.fontFamily || "Liberation Sans Reader" } })}</p>
                      </section>
                    </>
                  );
                })() : null}

                {settingsSection === "translation" ? (
                  <AndroidTranslationPanel
                    snapshot={translationSnapshot}
                    onSave={(provider, credentials) => updateTranslationSettings(() => bridge.saveTranslationAccount({ provider, ...credentials }))}
                    onRemove={(provider) => updateTranslationSettings(() => bridge.removeTranslationAccount(provider))}
                    onCheck={(provider) => updateTranslationSettings(() => bridge.checkTranslationProvider(provider))}
                    onChoose={(provider) => updateTranslationSettings(() => bridge.chooseTranslationProvider(provider))}
                    remoteLiveStatus={remoteLiveStatus}
                    remoteBusy={remoteBusy}
                    remoteError={remoteError}
                    onLoadRemoteOllama={onLoadRemoteOllama}
                    onUnloadRemoteOllama={onUnloadRemoteOllama}
                    error={translationSettingsError}
                    onReload={() => { void updateTranslationSettings(() => bridge.listTranslationProviders()); }}
                  />
                ) : null}

                {settingsSection === "sync" ? (
                  <AndroidConnectedDevicesPanel
                    bridge={bridge}
                    onSyncCompleted={handlePeerSyncCompleted}
                  />
                ) : null}

                {settingsSection === "app" ? (
                  <>
                    <section className="panel settings-panel" aria-labelledby="app-updates-title">
                      <div className="panel-heading update-panel-head">
                        <div>
                          <h2 id="app-updates-title" className="panel-title">App updates</h2>
                          <p className="panel-note">Verified signed updates from GitHub Releases keep your library, reading positions, and preferences.</p>
                        </div>
                        <span className="update-version-badge">
                          {updateStatus ? `Version ${updateStatus.version}` : "Android"}
                        </span>
                      </div>
                      <p className="update-status-copy" aria-live="polite">{formatUpdateStatusCopy(updateStatus)}</p>
                      {updateStatus?.releaseNotes && (updateStatus.state === "ready" || updateStatus.state === "downloading" || updateStatus.state === "permission_required") ? (
                        <p className="panel-note update-release-notes">{updateStatus.releaseNotes}</p>
                      ) : null}
                      <div className="update-panel-actions">
                        {(!updateStatus || updateStatus.state === "idle" || updateStatus.state === "current" || updateStatus.state === "error") ? (
                          <button
                            type="button"
                            className="btn-primary"
                            disabled={updateBusy}
                            onClick={() => { void onCheckUpdates(); }}
                          >
                            Check for updates
                          </button>
                        ) : null}
                        {(updateStatus?.state === "checking" || updateStatus?.state === "downloading") ? (
                          <button type="button" className="btn-primary" disabled aria-busy="true">
                            {updateStatus.state === "checking" ? "Checking…" : "Downloading…"}
                          </button>
                        ) : null}
                        {(updateStatus?.state === "ready" || updateStatus?.state === "permission_required" || updateStatus?.state === "installing") ? (
                          <button
                            type="button"
                            className="btn-primary"
                            disabled={updateBusy}
                            onClick={() => { void onInstallUpdate(); }}
                          >
                            Install update
                          </button>
                        ) : null}
                      </div>
                    </section>

                    <section className="panel settings-panel" aria-labelledby="diagnostics-title">
                      <div className="panel-heading diagnostics-heading">
                        <div>
                          <h2 id="diagnostics-title" className="panel-title">Host diagnostics</h2>
                          <p className="panel-note">For development checks. Kept out of the way.</p>
                        </div>
                        <button
                          type="button"
                          className="btn-secondary"
                          aria-expanded={diagnosticsOpen}
                          aria-controls="diagnostics-body"
                          onClick={() => setDiagnosticsOpen((value) => !value)}
                        >
                          {diagnosticsOpen ? "Hide" : "Show"}
                        </button>
                      </div>
                      {diagnosticsOpen ? (
                        <div id="diagnostics-body" className="diagnostics-body">
                          <dl className="status-grid">
                            <div className="status-item">
                              <dt>Cold launch</dt>
                              <dd id="launch-state">{launch ? `${launch.coldLaunchOpensLibrary ? "Library" : "Restore"} (${launch.hasSavedInstanceState ? "saved instance" : "cold launch"})` : "Pending"}</dd>
                            </div>
                            <div className="status-item">
                              <dt>Persisted books</dt>
                              <dd id="book-count">{launch ? String(launch.bookCount) : books.length ? String(books.length) : "0"}</dd>
                            </div>
                            <div className="status-item">
                              <dt>Active settings</dt>
                              <dd id="settings-state">{settingsSummary(settings)}</dd>
                            </div>
                            <div className="status-item">
                              <dt>Guard counters</dt>
                              <dd id="guard-state">{guard ? `nav ${guard.blockedNavigations}, res ${guard.blockedResources}, dl ${guard.blockedDownloads}` : "Pending"}</dd>
                            </div>
                          </dl>
                          <div className="diagnostics-actions">
                            <button id="verify-bridge" type="button" className="btn-secondary" onClick={() => { void onRunSelfCheck(); }}>Verify bridge &amp; store</button>
                            <p id="verify-result" className={["verify-result", verifyResult.state === "error" ? "is-error" : verifyResult.state === "pass" ? "is-pass" : ""].filter(Boolean).join(" ")} role="status" aria-live="polite" data-state={verifyResult.state === "error" ? "error" : "ok"}>
                              {verifyResult.message}
                            </p>
                          </div>
                        </div>
                      ) : null}
                    </section>
                  </>
                ) : null}
              </div>
            </div>
          ) : null}
        </main>
      </div>

      {!isActivelyReading ? (
      <nav className="bottom-nav" aria-label="Main navigation">
        {(["home", "settings"] as Tab[]).map((tab) => (
          <button
            key={tab}
            type="button"
            className={["nav-item", activeTab === tab ? "active" : ""].filter(Boolean).join(" ")}
            aria-current={activeTab === tab ? "page" : undefined}
            onClick={() => goToTab(tab)}
            data-nav={tab}
          >
            <NavIcon name={tab} />
            <span className="nav-label">{tab === "home" ? "Home" : "Settings"}</span>
          </button>
        ))}
      </nav>
      ) : null}

      {showFab && !isActivelyReading ? (
        <button type="button" className="fab-add" aria-label="Add book" onClick={(event) => { void onAddBook(event.currentTarget); }} disabled={isImporting} aria-busy={isImporting}>
          <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
        </button>
      ) : null}

      {confirmBook ? (
        <ModalShell
          title="Remove from Leaf?"
          labelledBy="remove-confirm-title"
          onClose={closeConfirmRemove}
          initialFocusRef={confirmCancelRef}
          dialogClassName="confirm-dialog"
        >
          <p className="confirm-copy">
            This removes <strong>{confirmBook.title}</strong> from Leaf, including its saved reading progress. The original EPUB file stays untouched in its folder.
          </p>
          <div className="modal-actions">
            <button ref={confirmCancelRef} type="button" className="btn-secondary" onClick={closeConfirmRemove} disabled={isRemoving}>Cancel</button>
            <button type="button" className="btn-danger" onClick={() => { void onConfirmRemove(); }} disabled={isRemoving}>Remove from Leaf</button>
          </div>
        </ModalShell>
      ) : activeImportPrompt?.kind === "conflict" ? (
        <ModalShell
          title={activeImportPrompt.item.outcome === "needs_package_conflict_choice" ? "Different file, same book" : "Replace this book?"}
          labelledBy="import-conflict-title"
          onClose={() => { void onCancelImportPrompt(); }}
          initialFocusRef={conflictCancelRef}
          dialogClassName="import-conflict-dialog"
        >
          <p className="confirm-copy">
            {activeImportPrompt.item.outcome === "needs_package_conflict_choice"
              ? "This EPUB looks like the same book as one already in your library, but it’s a different file."
              : "A different version of this file is already in your library."}
          </p>
          <dl className="import-conflict-details">
            <div>
              <dt>In your library</dt>
              <dd>{activeImportPrompt.item.existingTitle ?? "Existing book"}</dd>
            </div>
            <div>
              <dt>Selected file</dt>
              <dd>{activeImportPrompt.item.candidateTitle ?? "Selected EPUB"}</dd>
            </div>
          </dl>
          <p className="confirm-copy subtle">
            {activeImportPrompt.item.outcome === "needs_package_conflict_choice"
              ? "You can replace the existing entry, keep both as separate library entries, or cancel. The original files stay where they are."
              : "Replacing keeps one library entry for this file. The original EPUB stays where it is."}
          </p>
          <div className="modal-actions">
            <button ref={conflictCancelRef} type="button" className="btn-secondary" onClick={() => { void onCancelImportPrompt(); }} disabled={isResolvingPrompt}>Cancel</button>
            {activeImportPrompt.item.canAddSeparately ? (
              <button type="button" className="btn-secondary" onClick={() => { void onResolveConflict("add_separately"); }} disabled={isResolvingPrompt}>Add separately</button>
            ) : null}
            <button type="button" className="btn-primary" onClick={() => { void onResolveConflict("replace"); }} disabled={isResolvingPrompt}>Replace</button>
          </div>
        </ModalShell>
      ) : activeImportPrompt?.kind === "recover" ? (
        <ModalShell
          title="Choose the saved file"
          labelledBy="import-recover-title"
          onClose={() => { void onCancelImportPrompt(); }}
          initialFocusRef={recoverCancelRef}
          dialogClassName="import-recover-dialog"
        >
          <p className="confirm-copy">
            The sending app only shared temporary read access. To keep <strong>{activeImportPrompt.item.candidateTitle ?? "this book"}</strong> in Leaf, choose the saved EPUB file from your device.
          </p>
          <p className="confirm-copy subtle">
            Leaf keeps a reference to the original file. It does not copy the EPUB into the app.
          </p>
          {activeImportPrompt.recoveryError ? (
            <div className="inline-error" role="status" aria-live="polite">{activeImportPrompt.recoveryError}</div>
          ) : null}
          <div className="modal-actions">
            <button ref={recoverCancelRef} type="button" className="btn-secondary" onClick={() => { void onCancelImportPrompt(); }} disabled={isResolvingPrompt}>Cancel</button>
            <button type="button" className="btn-primary" onClick={() => { void onRecoverTemporaryGrant(); }} disabled={isResolvingPrompt}>Choose saved original</button>
          </div>
        </ModalShell>
      ) : detailsBook ? (
        <ModalShell
          title="Book details & actions"
          labelledBy="book-details-title"
          onClose={closeDetails}
          initialFocusRef={removeTriggerRef}
          dialogClassName="details-sheet"
        >
          <div className="details-layout">
            <div className="details-cover">
              <BookCover book={detailsBook} coverUrls={coverUrls} onCoverResolved={onCoverResolved} />
            </div>
            <div className="details-meta">
              <p className="details-book-title">{detailsBook.title}</p>
              <p className="details-book-author">{detailsBook.author}</p>
              <p className="details-reading-state">{readingStateLabel(getBookReadingState(detailsBook.progress), detailsBook.progress)}</p>
              <p className="details-availability">{availabilityMessage(detailsBook.availability)}</p>
            </div>
          </div>
          <div className="modal-actions">
            {detailsBook.availability === "readable" ? (
              <button
                type="button"
                className="btn-primary"
                onClick={() => { void onOpenFromDetails(detailsBook); }}
              >
                Open in Reader
              </button>
            ) : (
              <>
                <button
                  type="button"
                  className="btn-primary"
                  onClick={() => { void onRelinkBook(detailsBook); }}
                  disabled={isRelinking}
                  aria-busy={isRelinking}
                >
                  {isRelinking ? "Re-selecting…" : "Re-select file"}
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  onClick={() => { void onOpenFromDetails(detailsBook); }}
                  disabled
                  aria-disabled="true"
                >
                  Open in Reader
                </button>
              </>
            )}
            <button
              ref={removeTriggerRef}
              type="button"
              className="btn-secondary danger-btn"
              onClick={() => setConfirmRemoveBookId(detailsBook.id)}
              disabled={isRelinking}
            >
              Remove from Leaf
            </button>
            <button type="button" className="btn-ghost" onClick={closeDetails} disabled={isRelinking}>Close</button>
          </div>
          {detailsBook.availability !== "readable" ? (
            <p className="details-note">This book can't be opened right now. You can re-select the original file, or remove the Leaf entry. The original file stays untouched.</p>
          ) : null}
        </ModalShell>
      ) : null}
    </div>
  );
}
