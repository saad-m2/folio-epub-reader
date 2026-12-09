import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type {
  AndroidGuardStats,
  AndroidLaunchState,
  AndroidLibraryBook,
  AndroidOpenSessionResponse,
  LeafAndroidBridge,
  LeafBridgePlugin,
  Settings,
} from "./bridge/android-bridge";
import { createLeafAndroidBridge } from "./bridge/android-bridge";
import {
  countBooksByFilter,
  filterBooks,
  formatProgressPercent,
  getBookReadingState,
  getContinueReadingBook,
  getFallbackCoverPalette,
  readingStateLabel,
  sortBooksByMostRecentlyOpened,
  type ReadingStateFilter,
} from "./library-state";

type Tab = "home" | "library" | "reader" | "settings";
type BrowseTab = "home" | "library";
type VerifyState = "idle" | "pass" | "error";
type VerifyResult = { message: string; state: VerifyState };

export interface LeafAppProps {
  bridge: LeafAndroidBridge;
  onRegisterBackHandler?: (handler: () => boolean) => void;
}

const FILTERS: Array<{ id: ReadingStateFilter; label: string }> = [
  { id: "all", label: "All" },
  { id: "reading", label: "Reading" },
  { id: "to_read", label: "To read" },
  { id: "finished", label: "Finished" },
];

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
      return "Leaf no longer has permission to read this file. The original EPUB stays untouched in its folder. Re-linking the file will connect in a later Android slice.";
    case "temporarily_unavailable":
      return "This book is temporarily unavailable (for example, its storage is offline). The original EPUB stays untouched in its folder.";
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
  const font = settings.appearance?.fontFamily ?? "Georgia";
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
    case "library":
      return (
        <svg {...common}>
          <path d="M4.5 6.5h10v13h-10z" />
          <path d="M8 4.5h10v13" />
          <path d="M7 9.5h5" />
        </svg>
      );
    case "reader":
      return (
        <svg {...common}>
          <path d="M5 5.5h9.5a2 2 0 0 1 2 2V20" />
          <path d="M5 5.5v12A2 2 0 0 0 7 19.5h9.5" />
          <path d="M8 9h5" />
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
}: {
  book: AndroidLibraryBook;
  onOpen: (book: AndroidLibraryBook) => void;
  onMore: (book: AndroidLibraryBook, trigger: HTMLButtonElement) => void;
}): JSX.Element {
  const pct = formatProgressPercent(book.progress);
  const state = getBookReadingState(book.progress);
  const status = readingStateLabel(state, book.progress);
  const availability = availabilityLabel(book.availability);
  return (
    <article className="book-card" data-book-id={book.id}>
      <button type="button" className="book-card-open" onClick={() => onOpen(book)} aria-label={`Open ${book.title}`}>
        <div className="book-cover-wrap">
          <FallbackCover title={book.title} author={book.author} />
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

export function LeafApp({ bridge, onRegisterBackHandler }: LeafAppProps): JSX.Element {
  const [activeTab, setActiveTab] = useState<Tab>("library");
  const [lastBrowseTab, setLastBrowseTab] = useState<BrowseTab>("library");
  const [books, setBooks] = useState<AndroidLibraryBook[]>([]);
  const [settings, setSettings] = useState<Settings | null>(null);
  const [fonts, setFonts] = useState<Array<{ fontId: string; familyName: string; sourceKind: string; installedAt: number }>>([]);
  const [launch, setLaunch] = useState<AndroidLaunchState | null>(null);
  const [guard, setGuard] = useState<AndroidGuardStats | null>(null);
  const [filter, setFilter] = useState<ReadingStateFilter>("all");
  const [detailsBookId, setDetailsBookId] = useState<string | null>(null);
  const [confirmRemoveBookId, setConfirmRemoveBookId] = useState<string | null>(null);
  const [showAddBook, setShowAddBook] = useState(false);
  const [activeSession, setActiveSession] = useState<AndroidOpenSessionResponse | null>(null);
  const [activeBook, setActiveBook] = useState<AndroidLibraryBook | null>(null);
  const [readerError, setReaderError] = useState<string | null>(null);
  const [isLoading, setIsLoading] = useState(true);
  const [isRemoving, setIsRemoving] = useState(false);
  const [diagnosticsOpen, setDiagnosticsOpen] = useState(false);
  const [verifyResult, setVerifyResult] = useState<VerifyResult>({ message: "Not run.", state: "idle" });

  const detailsTriggerRef = useRef<HTMLElement | null>(null);
  const addBookTriggerRef = useRef<HTMLElement | null>(null);
  const removeTriggerRef = useRef<HTMLButtonElement | null>(null);
  const confirmCancelRef = useRef<HTMLButtonElement | null>(null);
  const addBookCloseRef = useRef<HTMLButtonElement | null>(null);
  const mainContentRef = useRef<HTMLElement | null>(null);
  const activeSessionRef = useRef<AndroidOpenSessionResponse | null>(null);
  const openRequestSeqRef = useRef(0);
  const removingRef = useRef(false);
  const pendingFocusRestoreRef = useRef<"after_remove" | "details_trigger" | "add_book_trigger" | null>(null);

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

  const refreshAll = useCallback(async () => {
    const [launchRes, libraryRes, settingsRes, fontsRes, guardRes] = await Promise.all([
      bridge.getLaunchState(),
      bridge.listLibrary(),
      bridge.getSettings(),
      bridge.listFonts(),
      bridge.getGuardStats(),
    ]);
    if (launchRes.ok) setLaunch(launchRes.value);
    if (libraryRes.ok) setBooks(libraryRes.value);
    if (settingsRes.ok) setSettings(settingsRes.value);
    if (fontsRes.ok) setFonts(fontsRes.value);
    if (guardRes.ok) setGuard(guardRes.value);
    return { launchRes, libraryRes };
  }, [bridge]);

  useEffect(() => {
    let mounted = true;
    void (async () => {
      setIsLoading(true);
      await refreshAll();
      if (!mounted) return;
      // Cold launch always opens Library (A07 acceptance criterion).
      setActiveTab("library");
      setLastBrowseTab("library");
      setIsLoading(false);
    })();
    return () => {
      mounted = false;
    };
  }, [refreshAll]);

  const sortedBooks = useMemo(() => sortBooksByMostRecentlyOpened(books), [books]);
  const counts = useMemo(() => countBooksByFilter(books), [books]);
  const visibleBooks = useMemo(() => filterBooks(books, filter), [books, filter]);
  const continueBook = useMemo(() => getContinueReadingBook(books), [books]);
  const recentBooks = useMemo(() => sortedBooks.slice(0, 6), [sortedBooks]);
  const detailsBook = useMemo(() => (detailsBookId ? books.find((book) => book.id === detailsBookId) ?? null : null), [books, detailsBookId]);
  const confirmBook = useMemo(() => (confirmRemoveBookId ? books.find((book) => book.id === confirmRemoveBookId) ?? null : null), [books, confirmRemoveBookId]);

  const goToTab = useCallback((tab: Tab) => {
    setActiveTab(tab);
    if (tab === "home" || tab === "library") setLastBrowseTab(tab);
  }, []);

  const openBook = useCallback(async (book: AndroidLibraryBook) => {
    const seq = ++openRequestSeqRef.current;
    setReaderError(null);
    const previousSession = activeSessionRef.current;
    if (previousSession) {
      activeSessionRef.current = null;
      setActiveSession(null);
      await bridge.closeSession({ sessionId: previousSession.sessionId });
    }
    const result = await bridge.openSession({ bookId: book.id });
    if (seq !== openRequestSeqRef.current) {
      if (result.ok) {
        await bridge.closeSession({ sessionId: result.value.sessionId });
      }
      return;
    }
    if (!result.ok) {
      setActiveBook(book);
      activeSessionRef.current = null;
      setActiveSession(null);
      setReaderError(`Couldn't open "${book.title}" (${result.error.code}).`);
      setActiveTab("reader");
      return;
    }
    activeSessionRef.current = result.value;
    setActiveSession(result.value);
    setActiveBook(book);
    setActiveTab("reader");
    const libraryRes = await bridge.listLibrary();
    if (seq === openRequestSeqRef.current && libraryRes.ok) {
      setBooks(libraryRes.value);
    }
  }, [bridge]);

  const openAddBook = useCallback((trigger: HTMLElement | null) => {
    addBookTriggerRef.current = trigger;
    setShowAddBook(true);
  }, []);

  const closeAddBook = useCallback(() => {
    pendingFocusRestoreRef.current = "add_book_trigger";
    setShowAddBook(false);
  }, []);

  const closeDetails = useCallback(() => {
    pendingFocusRestoreRef.current = "details_trigger";
    setDetailsBookId(null);
  }, []);

  const closeConfirmRemove = useCallback(() => {
    setConfirmRemoveBookId(null);
  }, []);

  const handleBack = useCallback((): boolean => {
    if (confirmRemoveBookId) {
      closeConfirmRemove();
      return true;
    }
    if (detailsBookId) {
      closeDetails();
      return true;
    }
    if (showAddBook) {
      closeAddBook();
      return true;
    }
    if (activeTab === "reader") {
      setActiveTab(lastBrowseTab);
      return true;
    }
    if (activeTab === "home" || activeTab === "settings") {
      setActiveTab("library");
      setLastBrowseTab("library");
      return true;
    }
    return false;
  }, [activeTab, closeAddBook, closeConfirmRemove, closeDetails, confirmRemoveBookId, detailsBookId, lastBrowseTab, showAddBook]);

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
    if (confirmRemoveBookId || detailsBookId || showAddBook) {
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
    } else if (mode === "after_remove") {
      focusConnectedOrFallback(null);
    }
  }, [books, confirmRemoveBookId, detailsBookId, focusConnectedOrFallback, showAddBook]);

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
        if (libraryRes.ok) setBooks(libraryRes.value);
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

  const showFab = activeTab === "home" || activeTab === "library";
  const browseLabel = lastBrowseTab === "home" ? "Home" : "Library";
  const currentBookForReader = activeBook;

  return (
    <div className="app-shell">
      <aside className="side-rail" aria-label="Primary">
        <div className="brand" aria-label="Leaf">
          <LeafMark />
          <span className="brand-name">Leaf</span>
        </div>
        <div className="rail-label">Library</div>
        <nav className="rail-nav" aria-label="Main navigation">
          {(["home", "library", "reader", "settings"] as Tab[]).map((tab) => (
            <button
              key={tab}
              type="button"
              className={["nav-item", activeTab === tab ? "active" : ""].filter(Boolean).join(" ")}
              aria-current={activeTab === tab ? "page" : undefined}
              onClick={() => goToTab(tab)}
              data-nav={tab}
            >
              <NavIcon name={tab} />
              <span className="nav-label">{tab === "home" ? "Home" : tab === "library" ? "Library" : tab === "reader" ? "Reader" : "Settings"}</span>
              {tab === "library" ? <span className="nav-badge">{counts.all}</span> : null}
            </button>
          ))}
        </nav>
        <div className="rail-spacer" />
      </aside>

      <div className="main-pane">
        <header className="topbar">
          <div className="topbar-left">
            <div className="page-title-wrap">
              <p className="eyebrow">Leaf</p>
              <h1 className="page-title">{activeTab === "home" ? "Home" : activeTab === "library" ? "Library" : activeTab === "reader" ? "Reader" : "Settings"}</h1>
            </div>
          </div>
          <div className="topbar-actions">
            {(activeTab === "home" || activeTab === "library") ? (
              <button type="button" className="btn-primary header-add-btn" onClick={(event) => openAddBook(event.currentTarget)}>
                <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
                <span>Add book</span>
              </button>
            ) : null}
          </div>
        </header>

        <main className="content" id="main-content" tabIndex={-1} ref={mainContentRef}>
          {readerError && activeTab !== "reader" ? (
            <div className="inline-error" role="status" aria-live="polite">{readerError}</div>
          ) : null}

          {activeTab === "home" ? (
            <div className={["view-home", !isLoading && continueBook ? "has-hero" : ""].filter(Boolean).join(" ")}>
              {isLoading ? <p className="muted">Loading your library…</p> : null}

              {!isLoading && books.length === 0 ? (
                <section className="empty-shelf-card" aria-labelledby="home-empty-title">
                  <p className="empty-kicker">Your shelf</p>
                  <h2 id="home-empty-title" className="empty-title">A quiet place for your books</h2>
                  <p className="empty-copy">Add an EPUB you already have on this device. Leaf keeps the original file where it is and remembers your place locally.</p>
                  <button type="button" className="btn-primary" onClick={(event) => openAddBook(event.currentTarget)}>
                    <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
                    <span>Add book</span>
                  </button>
                </section>
              ) : null}

              {!isLoading && continueBook ? (
                <section className="continue-card" aria-labelledby="continue-reading-title">
                  <div className="continue-cover-wrap">
                    <FallbackCover title={continueBook.title} author={continueBook.author} className="continue-cover" />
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
                    <div className="continue-actions">
                      <button type="button" className="btn-primary" onClick={() => { void openBook(continueBook); }}>Continue</button>
                      <button type="button" className="btn-secondary" onClick={() => goToTab("library")}>View in library</button>
                    </div>
                  </div>
                </section>
              ) : null}

              {!isLoading && books.length > 0 ? (
                <section className="section" aria-labelledby="recent-books-title">
                  <div className="section-head">
                    <div>
                      <h2 id="recent-books-title" className="section-title">Recent books</h2>
                      <p className="section-sub">Picked up where you left them.</p>
                    </div>
                    <button type="button" className="link-btn" onClick={() => goToTab("library")}>View all in library</button>
                  </div>
                  <div className="book-grid home-grid">
                    {recentBooks.map((book) => (
                      <BookCard
                        key={book.id}
                        book={book}
                        onOpen={(item) => { void openBook(item); }}
                        onMore={(item, trigger) => { detailsTriggerRef.current = trigger; setDetailsBookId(item.id); }}
                      />
                    ))}
                  </div>
                </section>
              ) : null}
            </div>
          ) : null}

          {activeTab === "library" ? (
            <div className="view-library">
              <div className="library-header-row">
                <div>
                  <p className="library-count" aria-live="polite">{counts.all} {counts.all === 1 ? "book" : "books"}</p>
                  <p className="section-sub">Books you keep on this device. Originals stay where you chose them.</p>
                </div>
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

              {isLoading ? <p className="muted">Loading your library…</p> : null}

              {!isLoading && books.length === 0 ? (
                <section className="empty-shelf-card" aria-labelledby="library-empty-title">
                  <p className="empty-kicker">Empty shelf</p>
                  <h2 id="library-empty-title" className="empty-title">No books in Leaf yet</h2>
                  <p className="empty-copy">Add an EPUB from your device. Leaf will keep a local reading entry and leave the original file untouched in its folder.</p>
                  <button type="button" className="btn-primary" onClick={(event) => openAddBook(event.currentTarget)}>
                    <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
                    <span>Add book</span>
                  </button>
                </section>
              ) : null}

              {!isLoading && books.length > 0 && visibleBooks.length === 0 ? (
                <section className="empty-filter-card" aria-labelledby="empty-filter-title">
                  <p className="empty-kicker">Filter</p>
                  <h2 id="empty-filter-title" className="empty-title">No books in {byFilterLabel(filter)}</h2>
                  <p className="empty-copy">Nothing matches this view right now. Your other books are still on the shelf.</p>
                  <button type="button" className="btn-secondary" onClick={() => setFilter("all")}>Show all books</button>
                </section>
              ) : null}

              {!isLoading && visibleBooks.length > 0 ? (
                <div className="book-grid library-grid">
                  {visibleBooks.map((book) => (
                    <BookCard
                      key={book.id}
                      book={book}
                      onOpen={(item) => { void openBook(item); }}
                      onMore={(item, trigger) => { detailsTriggerRef.current = trigger; setDetailsBookId(item.id); }}
                    />
                  ))}
                </div>
              ) : null}
            </div>
          ) : null}
          {activeTab === "reader" ? (
            <div className="view-reader">
              {activeSession && currentBookForReader ? (
                <section className="reader-shell" aria-labelledby="reader-book-title">
                  <div className="reader-topbar">
                    <button type="button" className="btn-ghost reader-back-btn" onClick={() => goToTab(lastBrowseTab)}>
                      <svg className="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M15 5 8 12l7 7" /></svg>
                      <span>Back to {browseLabel}</span>
                    </button>
                    <div className="reader-book-meta">
                      <p className="reader-kicker">Reading</p>
                      <h2 id="reader-book-title" className="reader-book-title">{currentBookForReader.title}</h2>
                      <p className="reader-book-author">{currentBookForReader.author}</p>
                    </div>
                  </div>
                  {readerError ? <div className="inline-error" role="status" aria-live="polite">{readerError}</div> : null}
                  <div className="reader-surface">
                    <div className="reader-placeholder">
                      <p className="reader-placeholder-kicker">Reader surface</p>
                      <h3 className="reader-placeholder-title">EPUB rendering lands in A10</h3>
                      <p className="reader-placeholder-copy">
                        This session is open and ready. Leaf is keeping your place locally for this book.
                      </p>
                      <dl className="reader-session-meta">
                        <div>
                          <dt>Progress</dt>
                          <dd>{formatProgressPercent(activeSession.progress)}%</dd>
                        </div>
                        <div>
                          <dt>Availability</dt>
                          <dd>{availabilityLabel(currentBookForReader.availability) ?? "Readable"}</dd>
                        </div>
                        <div>
                          <dt>Session</dt>
                          <dd className="mono">{activeSession.sessionId.slice(0, 8)}</dd>
                        </div>
                      </dl>
                    </div>
                  </div>
                </section>
              ) : (
                <section className="reader-empty" aria-labelledby="reader-empty-title">
                  <p className="empty-kicker">Reader</p>
                  <h2 id="reader-empty-title" className="empty-title">No book open</h2>
                  <p className="empty-copy">Choose a book from your library to start reading. Leaf will open it here and keep your place on this device.</p>
                  {readerError ? <div className="inline-error" role="status" aria-live="polite">{readerError}</div> : null}
                  <div className="continue-actions">
                    <button type="button" className="btn-primary" onClick={() => goToTab("library")}>Back to Library</button>
                  </div>
                </section>
              )}
            </div>
          ) : null}

          {activeTab === "settings" ? (
            <div className="view-settings">
              <section className="panel settings-panel" aria-labelledby="reading-settings-title">
                <div className="panel-heading">
                  <h2 id="reading-settings-title" className="panel-title">Reading</h2>
                  <p className="panel-note">These settings are stored locally on this device.</p>
                </div>
                <dl className="settings-list">
                  <div className="settings-row">
                    <dt>Reading mode</dt>
                    <dd>{settings?.mode ?? "continuous"}</dd>
                  </div>
                  <div className="settings-row">
                    <dt>Page layout</dt>
                    <dd>{settings?.pageLayout ?? "single"}</dd>
                  </div>
                  <div className="settings-row">
                    <dt>Theme</dt>
                    <dd>{settings?.appearance?.theme ?? "system"}</dd>
                  </div>
                  <div className="settings-row">
                    <dt>Font</dt>
                    <dd>{(settings?.appearance?.fontFamily ?? "Georgia") + ` · ${settings?.appearance?.fontSize ?? 18}px`}</dd>
                  </div>
                  <div className="settings-row">
                    <dt>Registered fonts</dt>
                    <dd>{fonts.length}</dd>
                  </div>
                  <div className="settings-row">
                    <dt>Summary</dt>
                    <dd>{settingsSummary(settings)}</dd>
                  </div>
                </dl>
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
            </div>
          ) : null}
        </main>
      </div>

      <nav className="bottom-nav" aria-label="Main navigation">
        {(["home", "library", "reader", "settings"] as Tab[]).map((tab) => (
          <button
            key={tab}
            type="button"
            className={["nav-item", activeTab === tab ? "active" : ""].filter(Boolean).join(" ")}
            aria-current={activeTab === tab ? "page" : undefined}
            onClick={() => goToTab(tab)}
            data-nav={tab}
          >
            <NavIcon name={tab} />
            <span className="nav-label">{tab === "home" ? "Home" : tab === "library" ? "Library" : tab === "reader" ? "Reader" : "Settings"}</span>
          </button>
        ))}
      </nav>

      {showFab ? (
        <button type="button" className="fab-add" aria-label="Add book" onClick={(event) => openAddBook(event.currentTarget)}>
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
              <FallbackCover title={detailsBook.title} author={detailsBook.author} />
            </div>
            <div className="details-meta">
              <p className="details-book-title">{detailsBook.title}</p>
              <p className="details-book-author">{detailsBook.author}</p>
              <p className="details-reading-state">{readingStateLabel(getBookReadingState(detailsBook.progress), detailsBook.progress)}</p>
              <p className="details-availability">{availabilityMessage(detailsBook.availability)}</p>
            </div>
          </div>
          <div className="modal-actions">
            <button
              type="button"
              className="btn-primary"
              onClick={() => { void onOpenFromDetails(detailsBook); }}
              disabled={detailsBook.availability !== "readable"}
              aria-disabled={detailsBook.availability !== "readable"}
            >
              Open in Reader
            </button>
            <button
              ref={removeTriggerRef}
              type="button"
              className="btn-secondary danger-btn"
              onClick={() => setConfirmRemoveBookId(detailsBook.id)}
            >
              Remove from Leaf
            </button>
            <button type="button" className="btn-ghost" onClick={closeDetails}>Close</button>
          </div>
          {detailsBook.availability !== "readable" ? (
            <p className="details-note">This book can't be opened right now. You can still remove the Leaf entry; the original file stays untouched.</p>
          ) : null}
        </ModalShell>
      ) : showAddBook ? (
        <ModalShell
          title="Add a book"
          labelledBy="add-book-title"
          onClose={closeAddBook}
          initialFocusRef={addBookCloseRef}
          dialogClassName="add-book-dialog"
        >
          <p className="confirm-copy">
            Leaf will open Android’s document picker so you can choose an EPUB that’s already on this device. The original file stays in the folder you picked.
          </p>
          <p className="confirm-copy subtle">
            Android document-picker import (<code>ACTION_OPEN_DOCUMENT</code>) connects in the next slice (A08). No sample books are added here.
          </p>
          <div className="modal-actions">
            <button ref={addBookCloseRef} type="button" className="btn-primary" onClick={closeAddBook}>Close</button>
          </div>
        </ModalShell>
      ) : null}
    </div>
  );
}
