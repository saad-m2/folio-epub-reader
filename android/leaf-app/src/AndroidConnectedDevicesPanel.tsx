import { useCallback, useEffect, useId, useRef, useState } from "react";
import type {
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

function liveStatusLabel(live?: AndroidPeerLiveStatus): string {
  if (!live || !live.online) return "Offline";
  return live.pathType === "direct" ? "Online · Direct" : "Online · Relayed";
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
    if (pairingState !== "connecting" && pairingState !== "awaiting_confirmation") return;
    const timer = window.setInterval(() => {
      void loadStatus(false);
    }, 800);
    return () => window.clearInterval(timer);
  }, [pairingState, loadStatus]);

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

  async function checkLiveStatus(): Promise<void> {
    if (!bridge.queryPeerLiveStatus) return;
    await runAction(async () => {
      const res = await bridge.queryPeerLiveStatus!();
      if (res.ok) {
        setNotice(
          res.value.online
            ? `Laptop is online (${res.value.pathType === "direct" ? "direct" : "relayed"}).`
            : "Paired laptop is offline or asleep. Desktop Leaf must be open to sync.",
        );
      } else {
        setError("Could not reach paired laptop.");
      }
      await loadStatus(false);
    });
  }

  async function syncNow(allowClockSkewOverride = false): Promise<void> {
    if (!bridge.syncPeerNow) return;
    await runAction(async () => {
      const res = await bridge.syncPeerNow!({ allowClockSkewOverride });
      if (res.ok) {
        setStatus(res.value);
        const skipped = res.value.pendingSync.lastSyncSkippedCount;
        setNotice(
          res.value.pendingSync.clockSkewWarningMs !== null
            ? "Clock skew detected (>60s). Review the warning below before applying merges."
            : skipped > 0
              ? `Sync complete. Skipped ${skipped} book${skipped === 1 ? "" : "s"} not in this library.`
              : "Sync complete.",
        );
        await onSyncCompleted?.();
      } else if (res.error.code === "UNAUTHORIZED") {
        setError("Library sync is turned off on your laptop. Enable 'Enable library sync' in Windows Leaf → Settings → Connected Devices.");
      } else if (res.error.code === "PEER_OFFLINE" || res.error.code === "PEER_TIMEOUT") {
        setError("Paired laptop is offline or asleep. Make sure Desktop Leaf is open.");
      } else {
        setError("Could not sync with paired laptop. Try again.");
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
    <section className="panel" aria-labelledby={headingId} aria-busy={busy}>
      <div className="panel-heading">
        <h2 id={headingId} className="panel-title">Connected Devices</h2>
        <p className="panel-note">
          Sync reading positions, reader settings, and opt-in cloud credentials with Windows Desktop Leaf over encrypted Iroh peer-to-peer connections, or use your laptop&apos;s Ollama model for translation. Original EPUB files are never copied.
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
        <div className="android-translation-provider" style={{ marginBottom: 12 }}>
          <div className="android-translation-provider-head">
            <h3 className="android-translation-provider-title">Paired laptop</h3>
            <span className="android-translation-badge">{liveStatusLabel(status?.liveStatus)}</span>
          </div>
          {peers.map((peer) => (
            <div key={peer.endpointId} style={{ marginTop: 8 }}>
              <p className="android-translation-note">
                <strong>{peer.deviceName}</strong> ({shortEndpointId(peer.endpointId)})
              </p>
              {status?.liveStatus?.online ? (
                <p className="android-translation-note">
                  Remote Anki: {status.liveStatus.remoteAnkiCapable ? "Ready" : "Off on laptop"}
                </p>
              ) : null}
              <div className="android-translation-actions">
                <button type="button" className="btn-primary" disabled={busy} onClick={() => void syncNow(false)}>
                  Sync now
                </button>
                <button type="button" className="btn-secondary" disabled={busy} onClick={() => void checkLiveStatus()}>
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

      <div className="android-translation-provider" style={{ marginBottom: 12 }}>
        <div className="settings-disclosure-head">
          <h3 className="android-translation-provider-title">
            {peers.length > 0 ? "Pair another laptop" : "Pair laptop"}
          </h3>
          {peers.length > 0 && pairing?.state !== "awaiting_confirmation" && pairing?.state !== "connecting" ? (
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
        {pairing?.state === "awaiting_confirmation" ? (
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
            <p className="android-translation-note" role="status">Connecting to Desktop Leaf…</p>
            <button type="button" className="btn-ghost" onClick={() => void cancelPairing()}>
              Cancel
            </button>
          </div>
        ) : peers.length === 0 || pairFormExpanded ? (
          <div className="settings-disclosure-body">
            {pairing?.state === "failed" ? (
              <p className="android-translation-alert" role="alert">
                Pairing did not complete ({pairing.reason ?? "failed"}).
              </p>
            ) : null}
            <p className="android-translation-note">
              In Desktop Leaf → Settings → Connected Devices, press Pair device, scan the QR code with your phone&apos;s camera (or copy the ticket), and paste it here:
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
                Pair laptop
              </button>
            </div>
          </div>
        ) : null}
      </div>

      {settings ? (
        <div className="android-translation-provider" style={{ marginBottom: 12 }}>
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
          <label className="android-translation-field" style={{ marginTop: 10 }}>
            <span>Device name</span>
            <input
              type="text"
              className="select-input"
              maxLength={80}
              value={deviceNameDraft}
              onChange={(e) => setDeviceNameDraft(e.target.value)}
            />
          </label>
          <div className="settings-disclosure-head" style={{ marginTop: 10 }}>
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
          <div className="android-translation-actions" style={{ marginTop: 10 }}>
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
        <div className="android-translation-provider" style={{ marginTop: 8 }}>
          <h3 className="android-translation-provider-title">Saved progress from laptop</h3>
          {pending.freshImportPrompts.map((item) => (
            <div key={item.bookId} style={{ marginTop: 8 }}>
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
        <div className="android-translation-provider" style={{ marginTop: 8 }}>
          <h3 className="android-translation-provider-title">First-sync position differences</h3>
          {pending.legacyConflicts.map((item) => (
            <div key={item.bookId} style={{ marginTop: 8 }}>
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
        <div className="android-translation-provider" style={{ marginTop: 8 }}>
          <h3 className="android-translation-provider-title">Possible edition matches</h3>
          {pending.editionMatchCandidates.map((item) => (
            <div key={item.localBookId} style={{ marginTop: 8 }}>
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
