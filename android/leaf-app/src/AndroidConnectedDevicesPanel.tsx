import { useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import type {
  AndroidPeerBookCatalog,
  AndroidPeerLiveStatus,
  AndroidPeerStatus,
  LeafAndroidBridge,
} from "./bridge/android-bridge";

export interface AndroidConnectedDevicesPanelProps {
  bridge: LeafAndroidBridge;
  onSyncCompleted?: () => void | Promise<void>;
}

function shortEndpointId(id?: string): string {
  if (!id) return "Not initialized";
  return `${id.slice(0, 10)}…${id.slice(-8)}`;
}

function pct(progress: number): string {
  return `${Math.round(Math.max(0, Math.min(1, progress)) * 100)}%`;
}

function formatFileSize(bytes?: number): string {
  if (bytes === undefined || bytes < 0) return "";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function liveStatusLabel(live?: AndroidPeerLiveStatus): string {
  if (!live || !live.online) return "Offline";
  return live.pathType === "direct" ? "Online · Direct" : "Online · Relayed";
}

function peerBookErrorMessage(code: string, deviceName: string): string {
  switch (code) {
    case "UNAUTHORIZED":
      return `Library sync is turned off on ${deviceName}. Enable Library Sync on that device and try again.`;
    case "PEER_OFFLINE":
    case "PEER_TIMEOUT":
      return `${deviceName} is offline or asleep. Make sure Leaf is open on ${deviceName} and try again.`;
    case "NOT_FOUND":
      return `That book is no longer available on ${deviceName}. Refresh the list to update.`;
    case "SOURCE_UNREADABLE":
      return `${deviceName} could not read the book file.`;
    case "SOURCE_CHANGED":
      return "The received file did not match its expected checksum. Try requesting it again.";
    case "QUOTA_EXCEEDED":
      return "This book exceeds Android Leaf's 64 MB EPUB size limit.";
    case "INVALID_EPUB":
    case "UNSUPPORTED_EPUB":
      return "The received file is not a supported EPUB.";
    default:
      return `Could not complete the request with ${deviceName}. Try again.`;
  }
}

export function AndroidConnectedDevicesPanel(props: AndroidConnectedDevicesPanelProps): JSX.Element {
  const { bridge, onSyncCompleted } = props;
  const headingId = `android-connected-devices-${useId().replace(/[^a-zA-Z0-9_-]/g, "")}`;
  const [status, setStatus] = useState<AndroidPeerStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [ticketInput, setTicketInput] = useState("");
  const [relayDraft, setRelayDraft] = useState("");
  const [deviceNameDraft, setDeviceNameDraft] = useState("");
  const [pairFormExpanded, setPairFormExpanded] = useState(false);
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const [selectedPeerId, setSelectedPeerId] = useState<string | null>(null);
  const [catalog, setCatalog] = useState<AndroidPeerBookCatalog | null>(null);
  const [catalogLoading, setCatalogLoading] = useState(false);
  const [catalogNotice, setCatalogNotice] = useState("");
  const [catalogError, setCatalogError] = useState("");
  const [catalogFilter, setCatalogFilter] = useState("");
  const [onlyMissing, setOnlyMissing] = useState(false);
  const [requestingHash, setRequestingHash] = useState<string | null>(null);

  const loadStatus = useCallback(async (syncDrafts = false): Promise<void> => {
    if (!bridge.getPeerStatus) return;
    const res = await bridge.getPeerStatus();
    if (res.ok) {
      setStatus(res.value);
      if (syncDrafts) {
        setRelayDraft(res.value.settings.customRelayUrl ?? "");
        setDeviceNameDraft(res.value.settings.deviceName ?? "");
      }
    }
  }, [bridge]);

  useEffect(() => {
    void loadStatus(true);
  }, [loadStatus]);

  const pairingState = status?.pairing.state ?? "idle";
  useEffect(() => {
    if (pairingState !== "connecting" && pairingState !== "waiting_for_peer" && pairingState !== "awaiting_confirmation") return;
    const timer = window.setInterval(() => {
      void loadStatus(false);
    }, 800);
    return () => window.clearInterval(timer);
  }, [pairingState, loadStatus]);

  const peerList = status?.peers ?? [];
  const effectiveSelectedPeerId = useMemo(() => {
    if (peerList.length === 0) return null;
    if (selectedPeerId && peerList.some((p) => p.endpointId === selectedPeerId)) return selectedPeerId;
    return peerList[0].endpointId;
  }, [peerList, selectedPeerId]);

  const selectedPeer = useMemo(
    () => peerList.find((p) => p.endpointId === effectiveSelectedPeerId) ?? null,
    [peerList, effectiveSelectedPeerId],
  );

  const loadCachedCatalog = useCallback(async (endpointId: string): Promise<void> => {
    if (!bridge.getPeerBookCatalog) return;
    const res = await bridge.getPeerBookCatalog(endpointId);
    if (res.ok) {
      setCatalog(res.value);
    }
  }, [bridge]);

  useEffect(() => {
    if (!effectiveSelectedPeerId) {
      setCatalog(null);
      return;
    }
    setCatalogNotice("");
    setCatalogError("");
    void loadCachedCatalog(effectiveSelectedPeerId);
  }, [effectiveSelectedPeerId, loadCachedCatalog]);

  const onSyncCompletedRef = useRef(onSyncCompleted);
  useEffect(() => {
    onSyncCompletedRef.current = onSyncCompleted;
  }, [onSyncCompleted]);

  const handledCompletedPairingRef = useRef<string | null>(null);
  const completedPeerId = status?.pairing.peerEndpointId ?? null;
  const completedPeerName = status?.pairing.peerDeviceName ?? null;
  useEffect(() => {
    if (pairingState !== "completed") {
      handledCompletedPairingRef.current = null;
      return;
    }
    const key = completedPeerId ?? "completed";
    if (handledCompletedPairingRef.current === key) return;
    handledCompletedPairingRef.current = key;
    const pairedName = completedPeerName || "laptop";
    setNotice(`Paired with ${pairedName}.`);
    void (async () => {
      await onSyncCompletedRef.current?.();
      if (bridge.queryPeerLiveStatus) {
        const live = await bridge.queryPeerLiveStatus();
        if (live.ok) {
          await loadStatus(false);
        }
      }
    })();
  }, [pairingState, completedPeerId, completedPeerName, bridge, loadStatus]);

  async function runAction(action: () => Promise<void>): Promise<void> {
    if (busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      await action();
    } finally {
      setBusy(false);
    }
  }

  async function savePatch(patch: {
    librarySyncEnabled?: boolean;
    credentialSyncEnabled?: boolean;
    customRelayUrl?: string | null;
    deviceName?: string;
  }): Promise<void> {
    if (!bridge.updatePeerSettings) return;
    await runAction(async () => {
      const res = await bridge.updatePeerSettings!(patch);
      if (res.ok) {
        setStatus(res.value);
        setRelayDraft(res.value.settings.customRelayUrl ?? "");
        setDeviceNameDraft(res.value.settings.deviceName ?? "");
      } else {
        setError("Could not update Connected Devices settings. Check the relay URL (must start with https://).");
      }
    });
  }

  async function startPairing(): Promise<void> {
    if (!bridge.startPeerPairing) return;
    const trimmed = ticketInput.trim();
    if (!trimmed) {
      setError("Paste the pairing ticket copied from Desktop Leaf first.");
      return;
    }
    await runAction(async () => {
      const res = await bridge.startPeerPairing!(trimmed);
      if (res.ok) {
        setStatus(res.value);
        setTicketInput("");
      } else {
        setError("Invalid pairing ticket. Check the ticket from Desktop Leaf and try again.");
      }
    });
  }

  async function confirmPairing(accepted: boolean): Promise<void> {
    if (!bridge.confirmPeerPairing) return;
    await runAction(async () => {
      const res = await bridge.confirmPeerPairing!(accepted);
      if (res.ok) {
        setStatus(res.value);
        if (accepted) {
          if (res.value.pairing.state === "completed") {
            const pairedName = res.value.pairing.peerDeviceName || res.value.peers[0]?.deviceName || "laptop";
            setNotice(`Paired with ${pairedName}.`);
          } else {
            setNotice("Waiting for confirmation on laptop…");
          }
          await onSyncCompleted?.();
        }
      }
    });
  }

  async function cancelPairing(): Promise<void> {
    if (!bridge.cancelPeerPairing) return;
    await runAction(async () => {
      const res = await bridge.cancelPeerPairing!();
      if (res.ok) setStatus(res.value);
    });
  }

  async function startHostingPairing(): Promise<void> {
    if (!bridge.startPeerHostingPairing) return;
    await runAction(async () => {
      const res = await bridge.startPeerHostingPairing!();
      if (res.ok) {
        setStatus(res.value);
        setNotice("Pairing ticket ready for 3 minutes. Paste it on your other Android device.");
      } else {
        setError("Could not start pairing session.");
      }
    });
  }

  async function copyHostedTicket(ticket: string): Promise<void> {
    try {
      if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
        await navigator.clipboard.writeText(ticket);
        setNotice("Pairing ticket copied.");
        return;
      }
    } catch {
      // Fallback below
    }
    setNotice("Select and copy the ticket text above.");
  }

  async function checkLiveStatus(endpointId?: string, deviceName?: string): Promise<void> {
    if (!bridge.queryPeerLiveStatus) return;
    await runAction(async () => {
      const res = await bridge.queryPeerLiveStatus!(endpointId);
      const label = deviceName || "Paired device";
      if (res.ok) {
        setNotice(
          res.value.online
            ? `${label} is online (${res.value.pathType === "direct" ? "direct" : "relayed"}).`
            : `${label} is offline or asleep. Leaf must be open on that device to sync.`,
        );
      } else {
        setError(`Could not reach ${label}.`);
      }
      await loadStatus(false);
    });
  }

  async function syncNow(allowClockSkewOverride = false, endpointId?: string, deviceName?: string): Promise<void> {
    if (!bridge.syncPeerNow) return;
    await runAction(async () => {
      const res = await bridge.syncPeerNow!({
        ...(endpointId ? { endpointId } : {}),
        allowClockSkewOverride,
      });
      const label = deviceName || "paired device";
      if (res.ok) {
        setStatus(res.value);
        const skipped = res.value.pendingSync.lastSyncSkippedCount;
        setNotice(
          res.value.pendingSync.clockSkewWarningMs !== null
            ? "Clock skew detected (>60s). Review the warning below before applying merges."
            : skipped > 0
              ? `Sync complete. ${skipped} book${skipped === 1 ? "" : "s"} on ${label} are not on this device — browse below to request them.`
              : "Sync complete.",
        );
        await onSyncCompleted?.();
        if (effectiveSelectedPeerId) {
          await loadCachedCatalog(effectiveSelectedPeerId);
        }
      } else if (res.error.code === "UNAUTHORIZED") {
        setError(`Library sync is turned off on ${label}. Enable 'Enable library sync' in Settings → Connected Devices on that device.`);
      } else if (res.error.code === "PEER_OFFLINE" || res.error.code === "PEER_TIMEOUT") {
        setError(`${label} is offline or asleep. Make sure Leaf is open on that device.`);
      } else {
        setError(`Could not sync with ${label}. Try again.`);
      }
    });
  }

  async function refreshRemoteCatalog(endpointId: string, deviceName: string): Promise<void> {
    if (catalogLoading || requestingHash || !bridge.refreshPeerBookCatalog) return;
    setCatalogLoading(true);
    setCatalogNotice("");
    setCatalogError("");
    try {
      const res = await bridge.refreshPeerBookCatalog(endpointId);
      if (res.ok) {
        setCatalog(res.value);
        setCatalogNotice(
          `Updated ${res.value.books.length} book${res.value.books.length === 1 ? "" : "s"} from ${res.value.deviceName}.`,
        );
        await loadStatus(false);
      } else {
        setCatalogError(peerBookErrorMessage(res.error.code, deviceName));
      }
    } finally {
      setCatalogLoading(false);
    }
  }

  async function requestBook(endpointId: string, contentHash: string, deviceName: string): Promise<void> {
    if (requestingHash || catalogLoading || !bridge.requestPeerBook) return;
    setRequestingHash(contentHash);
    setCatalogNotice("");
    setCatalogError("");
    try {
      const res = await bridge.requestPeerBook(endpointId, contentHash);
      if (res.ok) {
        setCatalogNotice(
          res.value.outcome === "already_present"
            ? `"${res.value.title}" is already in your library.`
            : `Downloaded "${res.value.title}" from ${deviceName} to your library.`,
        );
        await loadCachedCatalog(endpointId);
        await onSyncCompleted?.();
      } else {
        setCatalogError(peerBookErrorMessage(res.error.code, deviceName));
      }
    } finally {
      setRequestingHash(null);
    }
  }

  async function chooseReceivedFolder(): Promise<void> {
    if (!bridge.chooseReceivedBooksDir) return;
    await runAction(async () => {
      const res = await bridge.chooseReceivedBooksDir!();
      if (res.ok) {
        setStatus(res.value.status);
        if (!res.value.cancelled) {
          setNotice(`Received books will be saved to ${res.value.status.receivedBooksFolder ?? "selected folder"}.`);
        }
      } else {
        setError("Could not select folder for received books.");
      }
    });
  }

  async function resetReceivedFolder(): Promise<void> {
    if (!bridge.clearReceivedBooksDir) return;
    await runAction(async () => {
      const res = await bridge.clearReceivedBooksDir!();
      if (res.ok) {
        setStatus(res.value);
        setNotice("Reset received books folder to Documents/Books.");
      } else {
        setError("Could not reset received books folder.");
      }
    });
  }

  async function unpair(endpointId: string): Promise<void> {
    if (!bridge.unpairPeer) return;
    await runAction(async () => {
      const res = await bridge.unpairPeer!(endpointId);
      if (res.ok) {
        setStatus(res.value);
        setNotice("Device unpaired. Your local books and saved credentials remain untouched.");
        await onSyncCompleted?.();
      }
    });
  }

  async function resetIdentity(): Promise<void> {
    if (!bridge.resetPeerIdentity) return;
    await runAction(async () => {
      const res = await bridge.resetPeerIdentity!();
      if (res.ok) {
        setStatus(res.value);
        setNotice("Device identity reset. Re-pair with Desktop Leaf to sync.");
        await onSyncCompleted?.();
      } else {
        setError("Could not reset device identity.");
      }
    });
  }

  if (!bridge.getPeerStatus) {
    return <></>;
  }

  const settings = status?.settings;
  const peers = status?.peers ?? [];
  const pairing = status?.pairing;
  const pending = status?.pendingSync;

  return (
    <section className="panel settings-connected-panel" aria-labelledby={headingId} aria-busy={busy}>
      <div className="panel-heading">
        <h2 id={headingId} className="panel-title">Connected Devices</h2>
        <p className="panel-note">
          Sync reading positions, reader settings, and opt-in cloud credentials over encrypted Iroh peer-to-peer connections, browse books on your other paired devices, and explicitly request individual titles.
        </p>
      </div>

      {status?.identityError ? (
        <div className="android-translation-alert" role="alert">
          <p>
            This device&apos;s encrypted peer identity could not be read from Android Keystore.
            Resetting generates a fresh identity and clears paired devices.
          </p>
          <button type="button" className="btn-secondary" disabled={busy} onClick={() => void resetIdentity()}>
            Reset device identity
          </button>
        </div>
      ) : null}

      {notice ? <p className="android-translation-notice" role="status">{notice}</p> : null}
      {error ? <p className="android-translation-alert" role="alert">{error}</p> : null}

      {peers.length > 0 ? (
        <div className="android-translation-provider">
          <div className="android-translation-provider-head">
            <h3 className="android-translation-provider-title">Paired devices</h3>
            <span className="android-translation-badge">{liveStatusLabel(status?.liveStatus)}</span>
          </div>
          {peers.map((peer) => (
            <div key={peer.endpointId} className="peer-item">
              <div className="peer-item-meta">
                <p className="android-translation-note">
                  <strong>{peer.deviceName}</strong> · {peer.platform} ({shortEndpointId(peer.endpointId)})
                </p>
                {status?.liveStatus?.online && peer.platform === "windows" ? (
                  <p className="android-translation-note">
                    Remote Anki: {status.liveStatus.remoteAnkiCapable ? "Ready" : "Off on laptop"}
                  </p>
                ) : null}
              </div>
              <div className="android-translation-actions">
                <button type="button" className="btn-primary" disabled={busy} onClick={() => void syncNow(false, peer.endpointId, peer.deviceName)}>
                  Sync now
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || catalogLoading || requestingHash !== null}
                  onClick={() => {
                    setSelectedPeerId(peer.endpointId);
                    void refreshRemoteCatalog(peer.endpointId, peer.deviceName);
                  }}
                >
                  Books
                </button>
                <button type="button" className="btn-secondary" disabled={busy} onClick={() => void checkLiveStatus(peer.endpointId, peer.deviceName)}>
                  Check status
                </button>
                <button type="button" className="btn-ghost" disabled={busy} onClick={() => void unpair(peer.endpointId)}>
                  Unpair
                </button>
              </div>
            </div>
          ))}
        </div>
      ) : null}

      {peers.length > 0 && selectedPeer ? (
        <div className="android-translation-provider" aria-labelledby={`${headingId}-remote-books`}>
          <div className="android-translation-provider-head">
            <h3 id={`${headingId}-remote-books`} className="android-translation-provider-title">
              Books on other devices
            </h3>
            <button
              type="button"
              className="btn-secondary"
              disabled={catalogLoading || requestingHash !== null}
              onClick={() => void refreshRemoteCatalog(selectedPeer.endpointId, selectedPeer.deviceName)}
            >
              {catalogLoading ? "Refreshing…" : "Refresh list"}
            </button>
          </div>
          <p className="android-translation-note">
            Pick a paired device to see its library and request individual books to download onto this device.
          </p>

          {peers.length > 1 ? (
            <div className="peer-device-pills" role="tablist" aria-label="Paired devices">
              {peers.map((peer) => (
                <button
                  key={peer.endpointId}
                  type="button"
                  role="tab"
                  aria-selected={peer.endpointId === selectedPeer.endpointId}
                  className={`peer-device-pill${peer.endpointId === selectedPeer.endpointId ? " is-active" : ""}`}
                  onClick={() => setSelectedPeerId(peer.endpointId)}
                >
                  {peer.deviceName}
                </button>
              ))}
            </div>
          ) : null}

          <div className="peer-catalog-controls">
            <input
              type="search"
              className="select-input"
              placeholder={`Search books on ${selectedPeer.deviceName}…`}
              aria-label={`Search books on ${selectedPeer.deviceName}`}
              value={catalogFilter}
              onChange={(e) => setCatalogFilter(e.target.value)}
            />
            <label className="settings-toggle-row">
              <span>Only books not on this device</span>
              <input
                type="checkbox"
                checked={onlyMissing}
                onChange={(e) => setOnlyMissing(e.target.checked)}
              />
            </label>
          </div>

          {catalog?.lastSyncedAt ? (
            <p className="android-translation-note">
              {catalog.books.length} title{catalog.books.length === 1 ? "" : "s"} on{" "}
              <strong>{selectedPeer.deviceName}</strong> · Updated{" "}
              {new Date(catalog.lastSyncedAt).toLocaleString()}
            </p>
          ) : null}

          {catalogNotice ? <p className="android-translation-notice" role="status">{catalogNotice}</p> : null}
          {catalogError ? <p className="android-translation-alert" role="alert">{catalogError}</p> : null}

          {(() => {
            const query = catalogFilter.trim().toLowerCase();
            const visibleBooks = (catalog?.books ?? []).filter((b) => {
              if (onlyMissing && b.onThisDevice) return false;
              if (!query) return true;
              return b.title.toLowerCase().includes(query) || b.author.toLowerCase().includes(query);
            });
            if (!catalog || catalog.books.length === 0) {
              return (
                <p className="android-translation-note">
                  No book list cached for {selectedPeer.deviceName} yet. Open Leaf on{" "}
                  {selectedPeer.deviceName} and tap <strong>Refresh list</strong>.
                </p>
              );
            }
            if (visibleBooks.length === 0) {
              return (
                <p className="android-translation-note">
                  {onlyMissing
                    ? `All books from ${selectedPeer.deviceName} are already on this device.`
                    : "No matching books found."}
                </p>
              );
            }
            return (
              <div className="peer-catalog-list">
                {visibleBooks.map((book) => {
                  const sizeText = formatFileSize(book.fileSizeBytes);
                  const isDownloading = requestingHash === book.contentHash;
                  return (
                    <div key={book.contentHash} className="peer-catalog-row">
                      <div className="peer-catalog-meta">
                        <p className="peer-catalog-title">{book.title}</p>
                        <p className="android-translation-note">
                          {[
                            book.author || "Unknown author",
                            sizeText,
                            book.overallProgress > 0 ? `${pct(book.overallProgress)} read` : "",
                          ]
                            .filter(Boolean)
                            .join(" · ")}
                        </p>
                      </div>
                      <div className="peer-catalog-action">
                        {book.onThisDevice ? (
                          <span className="android-translation-badge">On this device</span>
                        ) : !book.available ? (
                          <span className="android-translation-badge">Unavailable</span>
                        ) : (
                          <button
                            type="button"
                            className="btn-primary"
                            disabled={requestingHash !== null || catalogLoading}
                            onClick={() => void requestBook(selectedPeer.endpointId, book.contentHash, selectedPeer.deviceName)}
                          >
                            {isDownloading ? "Downloading…" : "Request book"}
                          </button>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            );
          })()}
        </div>
      ) : null}

      <div className="android-translation-provider">
        <div className="settings-disclosure-head">
          <h3 className="android-translation-provider-title">
            {peers.length > 0 ? "Pair another device" : "Pair device"}
          </h3>
          {peers.length > 0 && pairing?.state !== "awaiting_confirmation" && pairing?.state !== "connecting" && pairing?.state !== "waiting_for_peer" ? (
            <button
              type="button"
              className="btn-ghost"
              aria-expanded={pairFormExpanded}
              onClick={() => setPairFormExpanded((v) => !v)}
            >
              {pairFormExpanded ? "Hide" : "Show"}
            </button>
          ) : null}
        </div>
        {pairing?.state === "waiting_for_peer" && pairing.ticket ? (
          <div className="settings-disclosure-body">
            <p className="android-translation-note">
              Copy this 3-minute pairing ticket and paste it into Leaf on your other Android device:
            </p>
            <textarea
              className="select-input peer-ticket-box"
              readOnly
              rows={3}
              value={pairing.ticket}
              aria-label="Pairing ticket for another device"
            />
            <div className="android-translation-actions">
              <button type="button" className="btn-primary" disabled={busy} onClick={() => void copyHostedTicket(pairing.ticket!)}>
                Copy ticket
              </button>
              <button type="button" className="btn-ghost" disabled={busy} onClick={() => void cancelPairing()}>
                Cancel
              </button>
            </div>
          </div>
        ) : pairing?.state === "awaiting_confirmation" ? (
          <div role="group" aria-label="Verify 6-digit pairing code" className="settings-disclosure-body">
            <p className="android-translation-note">
              Confirm that <strong>{pairing.peerDeviceName ?? "Desktop Leaf"}</strong> displays the exact same 6-digit code:
            </p>
            <p className="settings-sas-code" data-testid="android-pairing-sas">
              {pairing.sas}
            </p>
            <div className="android-translation-actions">
              <button type="button" className="btn-primary" disabled={busy} onClick={() => void confirmPairing(true)}>
                Codes match
              </button>
              <button type="button" className="btn-ghost" disabled={busy} onClick={() => void confirmPairing(false)}>
                Cancel
              </button>
            </div>
          </div>
        ) : pairing?.state === "connecting" ? (
          <div className="settings-disclosure-body">
            <p className="android-translation-note" role="status">Connecting to peer device…</p>
            <div className="android-translation-actions">
              <button type="button" className="btn-ghost" onClick={() => void cancelPairing()}>
                Cancel
              </button>
            </div>
          </div>
        ) : peers.length === 0 || pairFormExpanded ? (
          <div className="settings-disclosure-body">
            {pairing?.state === "failed" ? (
              <p className="android-translation-alert" role="alert">
                Pairing did not complete ({pairing.reason ?? "failed"}).
              </p>
            ) : null}
            <p className="android-translation-note">
              Paste a pairing ticket from Desktop Leaf (or another Android Leaf device), or generate a ticket below so another Android device can connect to this one:
            </p>
            <label className="android-translation-field">
              <span>Pairing ticket</span>
              <input
                type="text"
                className="select-input"
                placeholder="leaf-pair:v1:..."
                value={ticketInput}
                maxLength={420}
                autoComplete="off"
                spellCheck={false}
                autoCapitalize="none"
                onChange={(e) => setTicketInput(e.target.value)}
              />
            </label>
            <div className="android-translation-actions">
              <button type="button" className="btn-primary" disabled={busy} onClick={() => void startPairing()}>
                Pair device
              </button>
              {bridge.startPeerHostingPairing ? (
                <button type="button" className="btn-secondary" disabled={busy} onClick={() => void startHostingPairing()}>
                  Generate pairing ticket
                </button>
              ) : null}
            </div>
          </div>
        ) : null}
      </div>

      {settings ? (
        <div className="android-translation-provider">
          <h3 className="android-translation-provider-title">Sync preferences</h3>
          <label className="settings-toggle-row">
            <span>Enable library sync</span>
            <input
              type="checkbox"
              checked={settings.librarySyncEnabled}
              disabled={busy}
              onChange={(e) => void savePatch({ librarySyncEnabled: e.target.checked })}
            />
          </label>
          <label className="settings-toggle-row">
            <span>Sync cloud translation credentials (opt-in)</span>
            <input
              type="checkbox"
              checked={settings.credentialSyncEnabled}
              disabled={busy || !settings.librarySyncEnabled}
              onChange={(e) => void savePatch({ credentialSyncEnabled: e.target.checked })}
            />
          </label>
          <p className="android-translation-note">
            Credentials sync only when enabled on both paired devices. Turning this off or unpairing never deletes saved local credentials.
          </p>
          <label className="android-translation-field">
            <span>Device name</span>
            <input
              type="text"
              className="select-input"
              maxLength={80}
              value={deviceNameDraft}
              onChange={(e) => setDeviceNameDraft(e.target.value)}
            />
          </label>
          <div className="android-translation-field">
            <span>Received books folder</span>
            <p className="android-translation-note">
              <strong>{status?.receivedBooksFolder ?? "Documents/Books"}</strong>
            </p>
            <div className="android-translation-actions">
              {bridge.chooseReceivedBooksDir ? (
                <button type="button" className="btn-secondary" disabled={busy} onClick={() => void chooseReceivedFolder()}>
                  Choose folder…
                </button>
              ) : null}
              {status?.receivedBooksCustomFolder && bridge.clearReceivedBooksDir ? (
                <button type="button" className="btn-ghost" disabled={busy} onClick={() => void resetReceivedFolder()}>
                  Reset to default
                </button>
              ) : null}
            </div>
          </div>
          <div className="settings-disclosure-head">
            <span className="android-translation-note">Advanced relay &amp; privacy details</span>
            <button
              type="button"
              className="btn-ghost"
              aria-expanded={advancedOpen}
              onClick={() => setAdvancedOpen((v) => !v)}
            >
              {advancedOpen ? "Hide" : "Show"}
            </button>
          </div>
          {advancedOpen ? (
            <div className="settings-disclosure-body">
              <label className="android-translation-field">
                <span>Custom relay URL (optional)</span>
                <input
                  type="url"
                  className="select-input"
                  placeholder="https://relay.example.com"
                  value={relayDraft}
                  onChange={(e) => setRelayDraft(e.target.value)}
                />
              </label>
              <p className="android-translation-note">
                Privacy notice: peer connectivity publishes this device&apos;s cryptographic EndpointId and relay hint to Pkarr/DNS discovery and exposes connection metadata (IP addresses, timestamps, byte counts — never plaintext payloads) to the configured relay (n0 public relays by default).
              </p>
            </div>
          ) : null}
          <div className="android-translation-actions">
            <button
              type="button"
              className="btn-secondary"
              disabled={busy}
              onClick={() =>
                void savePatch({
                  deviceName: deviceNameDraft.trim() || "Android Phone",
                  customRelayUrl: relayDraft.trim() || null,
                })
              }
            >
              Save sync settings
            </button>
          </div>
        </div>
      ) : null}

      {pending?.clockSkewWarningMs !== null && pending?.clockSkewWarningMs !== undefined ? (
        <div className="android-translation-alert" role="alert">
          <p>
            Device clocks differ by {Math.round(pending.clockSkewWarningMs / 1000)}s (&gt;60s). Automatic merges were paused.
          </p>
          <button type="button" className="btn-secondary" disabled={busy} onClick={() => void syncNow(true)}>
            Override and merge anyway
          </button>
        </div>
      ) : null}

      {pending && pending.freshImportPrompts.length > 0 ? (
        <div className="android-translation-provider">
          <h3 className="android-translation-provider-title">Saved progress from laptop</h3>
          {pending.freshImportPrompts.map((item) => (
            <div key={item.bookId} className="peer-conflict-item">
              <p className="android-translation-note">
                Paired device has saved progress for <strong>{item.title}</strong> ({pct(item.remoteProgress)}).
              </p>
              <div className="android-translation-actions">
                <button
                  type="button"
                  className="btn-primary"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerFreshImport?.(item.bookId, true);
                    if (res?.ok) setStatus(res.value);
                    await onSyncCompleted?.();
                  })}
                >
                  Apply {pct(item.remoteProgress)}
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerFreshImport?.(item.bookId, false);
                    if (res?.ok) setStatus(res.value);
                    await onSyncCompleted?.();
                  })}
                >
                  Keep fresh at 0%
                </button>
              </div>
            </div>
          ))}
        </div>
      ) : null}

      {pending && pending.legacyConflicts.length > 0 ? (
        <div className="android-translation-provider">
          <h3 className="android-translation-provider-title">First-sync position differences</h3>
          {pending.legacyConflicts.map((item) => (
            <div key={item.bookId} className="peer-conflict-item">
              <p className="android-translation-note">
                <strong>{item.title}</strong>: Phone {pct(item.localProgress)} vs Laptop {pct(item.remoteProgress)}
              </p>
              <div className="android-translation-actions">
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerLegacyConflict?.(item.bookId, "local");
                    if (res?.ok) setStatus(res.value);
                    await onSyncCompleted?.();
                  })}
                >
                  Keep Phone
                </button>
                <button
                  type="button"
                  className="btn-primary"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerLegacyConflict?.(item.bookId, "remote");
                    if (res?.ok) setStatus(res.value);
                    await onSyncCompleted?.();
                  })}
                >
                  Use Laptop
                </button>
              </div>
            </div>
          ))}
        </div>
      ) : null}

      {pending && pending.editionMatchCandidates.length > 0 ? (
        <div className="android-translation-provider">
          <h3 className="android-translation-provider-title">Possible edition matches</h3>
          {pending.editionMatchCandidates.map((item) => (
            <div key={item.localBookId} className="peer-conflict-item">
              <p className="android-translation-note">
                <strong>{item.localTitle}</strong> ({pct(item.remoteProgress)} on laptop, different EPUB bytes).
              </p>
              <div className="android-translation-actions">
                <button
                  type="button"
                  className="btn-primary"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerEditionCandidate?.(item.localBookId, true);
                    if (res?.ok) setStatus(res.value);
                    await onSyncCompleted?.();
                  })}
                >
                  Apply passage
                </button>
                <button
                  type="button"
                  className="btn-ghost"
                  disabled={busy}
                  onClick={() => void runAction(async () => {
                    const res = await bridge.resolvePeerEditionCandidate?.(item.localBookId, false);
                    if (res?.ok) setStatus(res.value);
                  })}
                >
                  Skip
                </button>
              </div>
            </div>
          ))}
        </div>
      ) : null}
    </section>
  );
}
