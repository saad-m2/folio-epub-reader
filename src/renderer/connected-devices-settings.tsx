import React, { useCallback, useEffect, useState } from "react";
import type { PeerCompanionStatusView } from "../main/peer-companion";
import { Button } from "./ui";

type Result<T> = { ok: true; value: T } | { ok: false; error: { code: string } };

function formatShortEndpointId(id?: string): string {
  if (!id) return "Not initialized";
  return `${id.slice(0, 10)}…${id.slice(-8)}`;
}

function formatProgressPercent(progress: number): string {
  return `${Math.round(Math.max(0, Math.min(1, progress)) * 100)}%`;
}

export function ConnectedDevicesSettings(): React.ReactElement {
  const [status, setStatus] = useState<PeerCompanionStatusView | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const [relayDraft, setRelayDraft] = useState("");
  const [deviceNameDraft, setDeviceNameDraft] = useState("");

  const loadStatus = useCallback(async (syncDrafts = false): Promise<void> => {
    try {
      const result = (await window.readerApi.getPeerStatus()) as Result<PeerCompanionStatusView>;
      if (result.ok) {
        setStatus(result.value);
        if (syncDrafts) {
          setRelayDraft(result.value.settings.customRelayUrl ?? "");
          setDeviceNameDraft(result.value.settings.deviceName ?? "");
        }
      } else {
        setNotice("Connected Devices status could not be loaded.");
      }
    } catch {
      setNotice("Connected Devices status could not be loaded.");
    }
  }, []);

  useEffect(() => {
    void loadStatus(true);
  }, [loadStatus]);

  const pairingState = status?.pairing.state ?? "idle";
  useEffect(() => {
    if (pairingState !== "waiting_for_peer" && pairingState !== "awaiting_confirmation") return;
    const interval = window.setInterval(() => {
      void loadStatus(false);
    }, 1_000);
    return () => window.clearInterval(interval);
  }, [pairingState, loadStatus]);

  async function savePatch(patch: Record<string, unknown>): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      const result = (await window.readerApi.updatePeerSettings(patch)) as Result<PeerCompanionStatusView>;
      if (result.ok) {
        setStatus(result.value);
        setRelayDraft(result.value.settings.customRelayUrl ?? "");
        setDeviceNameDraft(result.value.settings.deviceName ?? "");
      } else if (result.error.code === "PEER_IDENTITY_UNREADABLE") {
        setNotice("This device's encrypted peer identity could not be read. Use Reset device identity below.");
        await loadStatus(false);
      } else if (result.error.code === "INVALID_REQUEST") {
        setNotice("Check your custom relay URL (must start with https://) or device name.");
      } else {
        setNotice("Could not update Connected Devices settings.");
      }
    } finally {
      setBusy(false);
    }
  }

  async function startPairing(): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      const result = (await window.readerApi.startPeerPairing()) as Result<PeerCompanionStatusView["pairing"]>;
      if (!result.ok) {
        setNotice("Could not start pairing.");
      }
      await loadStatus(false);
    } finally {
      setBusy(false);
    }
  }

  async function copyTicket(): Promise<void> {
    setNotice("");
    try {
      const result = (await window.readerApi.copyPairingTicket()) as Result<{ copied: boolean }>;
      setNotice(
        result.ok
          ? "Pairing ticket copied to clipboard (excluded from Windows clipboard history and cleared when pairing closes)."
          : "Could not copy pairing ticket.",
      );
    } catch {
      setNotice("Could not copy pairing ticket.");
    }
  }

  async function confirmPairing(accepted: boolean): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      await window.readerApi.confirmPeerPairing(accepted);
      await loadStatus(false);
    } finally {
      setBusy(false);
    }
  }

  async function cancelPairing(): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      await window.readerApi.cancelPeerPairing();
      await loadStatus(false);
    } finally {
      setBusy(false);
    }
  }

  async function unpair(endpointId: string): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      const result = (await window.readerApi.unpairPeer(endpointId)) as Result<PeerCompanionStatusView>;
      if (result.ok) setStatus(result.value);
      else setNotice("Could not unpair device.");
    } finally {
      setBusy(false);
    }
  }

  async function resetIdentity(): Promise<void> {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      const result = (await window.readerApi.resetPeerIdentity()) as Result<PeerCompanionStatusView>;
      if (result.ok) {
        setStatus(result.value);
        setNotice("Device identity reset. Re-pair your Android device to resume syncing.");
      } else {
        setNotice("Could not reset device identity.");
      }
    } finally {
      setBusy(false);
    }
  }

  if (!status) {
    return (
      <div className="card" style={{ maxWidth: 720 }}>
        <h2>Connected Devices</h2>
        <p className="muted">Loading peer companion status…</p>
      </div>
    );
  }

  const { settings, pairing, peers, pendingSync } = status;

  return (
    <div className="settings-grid">
      <section className="card" aria-labelledby="connected-devices-title">
        <h2 id="connected-devices-title">Connected Devices</h2>
        <p className="muted">
          Pair Windows Leaf with Android Leaf over an encrypted peer-to-peer Iroh connection.
          Desktop Leaf must remain open to host sync or remote Ollama translation.
        </p>

        {status.disabledByQualification && (
          <p className="small" role="status">
            Peer networking is automatically disabled during automated proof or offline qualification.
          </p>
        )}

        {status.identityError && (
          <div className="card" style={{ marginBottom: 16, borderColor: "var(--accent, #bfd3ab)" }} role="alert">
            <h3>Device identity unreadable</h3>
            <p className="small muted">
              The saved Windows-protected peer key could not be decrypted. Resetting generates a new
              cryptographic identity and clears previously paired devices.
            </p>
            <Button onClick={() => void resetIdentity()} disabled={busy}>
              Reset device identity
            </Button>
          </div>
        )}

        <div className="form-row">
          <span className="small">Connection status</span>
          <span className="badge">
            {status.running ? "Online (Iroh ready)" : "Idle (off)"}
          </span>
        </div>

        <div className="form-row">
          <span className="small">This device ID</span>
          <code className="small">{formatShortEndpointId(status.endpointId)}</code>
        </div>

        <div className="form-row">
          <label className="small" htmlFor="peer-toggle-sync">
            Enable library sync
          </label>
          <input
            id="peer-toggle-sync"
            type="checkbox"
            checked={settings.librarySyncEnabled}
            disabled={busy}
            onChange={(e) => void savePatch({ librarySyncEnabled: e.target.checked })}
          />
        </div>
        <p className="small muted" style={{ marginTop: -8, marginBottom: 12 }}>
          Reconciles reading positions and global reader settings across books already present in both
          libraries. Original EPUB files are never transferred or copied.
        </p>

        <div className="form-row">
          <label className="small" htmlFor="peer-toggle-creds">
            Sync cloud translation credentials
          </label>
          <input
            id="peer-toggle-creds"
            type="checkbox"
            checked={settings.credentialSyncEnabled}
            disabled={busy || !settings.librarySyncEnabled}
            onChange={(e) => void savePatch({ credentialSyncEnabled: e.target.checked })}
          />
        </div>
        <p className="small muted" style={{ marginTop: -8, marginBottom: 12 }}>
          Opt-in: credentials sync only when enabled on both paired devices. Turning this off or unpairing
          never deletes credentials already saved locally.
        </p>

        <div className="form-row">
          <label className="small" htmlFor="peer-toggle-ollama">
            Host remote Ollama translation
          </label>
          <input
            id="peer-toggle-ollama"
            type="checkbox"
            checked={settings.remoteOllamaEnabled}
            disabled={busy}
            onChange={(e) => void savePatch({ remoteOllamaEnabled: e.target.checked })}
          />
        </div>
        <p className="small muted" style={{ marginTop: -8, marginBottom: 12 }}>
          Allows your paired Android device to explicitly Load/Unload and stream selected-text German→English
          translation via loopback Ollama (127.0.0.1:11434) with a 25-minute idle VRAM timeout.
        </p>

        <div className="form-row">
          <label className="small" htmlFor="peer-toggle-anki">
            Host remote Anki card creation
          </label>
          <input
            id="peer-toggle-anki"
            type="checkbox"
            checked={Boolean(settings.remoteAnkiEnabled)}
            disabled={busy}
            onChange={(e) => void savePatch({ remoteAnkiEnabled: e.target.checked })}
          />
        </div>
        <p className="small muted" style={{ marginTop: -8, marginBottom: 12 }}>
          Allows your paired Android device to send words to Auto-Anki on this computer, where Codex CLI
          generates deck-specific cards and adds them to Anki Desktop via AnkiConnect.
        </p>

        <div className="form-row">
          <label className="small" htmlFor="peer-toggle-ac-sleep">
            Prevent idle sleep while plugged into AC power
          </label>
          <input
            id="peer-toggle-ac-sleep"
            type="checkbox"
            checked={settings.preventIdleSleepOnAc}
            disabled={busy}
            onChange={(e) => void savePatch({ preventIdleSleepOnAc: e.target.checked })}
          />
        </div>
        <p className="small muted" style={{ marginTop: -8, marginBottom: 12 }}>
          Active only when a peer is paired, hosting is enabled, and the laptop is on AC power (display still
          turns off). Closing the lid, pressing the power button, or explicit OS Sleep still takes the laptop offline.
          {status.powerBlockerActive ? " (Currently active)" : ""}
        </p>

        <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
          <label className="small" htmlFor="peer-device-name">
            Device name
          </label>
          <input
            id="peer-device-name"
            type="text"
            maxLength={80}
            value={deviceNameDraft}
            onChange={(e) => setDeviceNameDraft(e.target.value)}
            style={{ flex: 1, minWidth: 160 }}
          />
          <Button
            onClick={() => void savePatch({ deviceName: deviceNameDraft.trim() || "Windows Laptop" })}
            disabled={busy}
          >
            Save
          </Button>
        </div>

        <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
          <label className="small" htmlFor="peer-custom-relay">
            Custom relay URL (optional)
          </label>
          <input
            id="peer-custom-relay"
            type="url"
            placeholder="https://relay.example.com"
            value={relayDraft}
            onChange={(e) => setRelayDraft(e.target.value)}
            style={{ flex: 1, minWidth: 180 }}
          />
          <Button
            onClick={() => void savePatch({ customRelayUrl: relayDraft.trim() || null })}
            disabled={busy}
          >
            Apply
          </Button>
        </div>

        <p className="small muted" style={{ marginTop: 12 }}>
          Privacy notice: enabling peer connectivity publishes this device&apos;s cryptographic EndpointId and
          active relay hint to Pkarr/DNS discovery and exposes connection metadata (IP addresses, timestamps,
          byte counts — never plaintext payloads) to the configured relay (n0 public relays by default).
        </p>

        {notice && (
          <p className="small" role="status" style={{ marginTop: 8 }}>
            {notice}
          </p>
        )}
      </section>

      <aside className="card" aria-labelledby="pairing-and-peers-title">
        <h3 id="pairing-and-peers-title">Pair Android device</h3>
        {pairing.state === "idle" || pairing.state === "completed" || pairing.state === "failed" ? (
          <div>
            {pairing.state === "completed" && (
              <p className="small" role="status">
                Paired with {pairing.peerDeviceName}.
              </p>
            )}
            {pairing.state === "failed" && (
              <p className="small" role="alert">
                Pairing did not complete ({pairing.reason}).
              </p>
            )}
            <p className="small muted">
              Generate a 3-minute pairing QR code and ticket. Scan it with your Android camera or paste
              it in Android Leaf → Settings → Connected Devices, then verify the 6-digit code on both screens.
            </p>
            <Button onClick={() => void startPairing()} disabled={busy || status.disabledByQualification}>
              Pair device
            </Button>
          </div>
        ) : pairing.state === "waiting_for_peer" ? (
          <div>
            <div style={{ background: "#ffffff", padding: 12, borderRadius: 8, display: "inline-block", marginBottom: 12 }}>
              <img
                src={pairing.qrSvgDataUri}
                alt="Pairing QR code for Android Leaf"
                width={180}
                height={180}
                style={{ display: "block" }}
              />
            </div>
            <p className="small muted">
              Scan with Android&apos;s system QR scanner or copy the ticket and paste it into Android Leaf.
            </p>
            <div style={{ display: "flex", gap: 8, flexWrap: "wrap", marginTop: 8 }}>
              <Button onClick={() => void copyTicket()} disabled={busy}>
                Copy pairing ticket
              </Button>
              <Button onClick={() => void cancelPairing()} disabled={busy}>
                Cancel
              </Button>
            </div>
          </div>
        ) : (
          <div role="dialog" aria-label="Verify 6-digit pairing code">
            <p className="small">
              Verify that <strong>{pairing.peerDeviceName}</strong> ({pairing.peerPlatform}) shows the exact same 6-digit code:
            </p>
            <div
              style={{
                fontSize: "2rem",
                fontWeight: 700,
                letterSpacing: "0.25em",
                margin: "12px 0",
                fontFamily: "monospace",
              }}
              data-testid="pairing-sas-code"
            >
              {pairing.sas}
            </div>
            <div style={{ display: "flex", gap: 8 }}>
              <Button onClick={() => void confirmPairing(true)} disabled={busy}>
                Codes match
              </Button>
              <Button onClick={() => void confirmPairing(false)} disabled={busy}>
                Cancel
              </Button>
            </div>
          </div>
        )}

        <hr style={{ margin: "20px 0", opacity: 0.2 }} />
        <h3>Paired devices ({peers.length})</h3>
        {peers.length === 0 ? (
          <p className="small muted">No paired devices yet.</p>
        ) : (
          <ul style={{ listStyle: "none", padding: 0, margin: 0, display: "grid", gap: 10 }}>
            {peers.map((peer) => (
              <li
                key={peer.endpointId}
                style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: 8 }}
              >
                <div>
                  <div className="small">
                    <strong>{peer.deviceName}</strong> · {peer.platform}
                  </div>
                  <div className="small muted">
                    {formatShortEndpointId(peer.endpointId)}
                    {peer.lastSeenAt > 0 ? ` · Last seen ${new Date(peer.lastSeenAt).toLocaleString()}` : ""}
                  </div>
                </div>
                <Button onClick={() => void unpair(peer.endpointId)} disabled={busy}>
                  Unpair
                </Button>
              </li>
            ))}
          </ul>
        )}

        {pendingSync.clockSkewWarningMs !== null && (
          <p className="small" role="alert" style={{ marginTop: 12 }}>
            Clock skew detected ({Math.round(pendingSync.clockSkewWarningMs / 1000)}s difference). Automatic
            merges were paused until device clocks match within 60 seconds.
          </p>
        )}

        {pendingSync.freshImportPrompts.length > 0 && (
          <div className="peer-conflict-group">
            <h4>Saved progress from paired device</h4>
            {pendingSync.freshImportPrompts.map((item) => (
              <div key={item.bookId} className="peer-conflict-item">
                <p className="small">
                  Paired device has saved progress for <strong>{item.title}</strong> ({formatProgressPercent(item.remoteProgress)}).
                </p>
                <div className="peer-conflict-actions">
                  <Button
                    onClick={() => void window.readerApi.resolvePeerFreshImport(item.bookId, true).then(() => loadStatus(false))}
                  >
                    Apply {formatProgressPercent(item.remoteProgress)}
                  </Button>
                  <Button
                    onClick={() => void window.readerApi.resolvePeerFreshImport(item.bookId, false).then(() => loadStatus(false))}
                  >
                    Keep fresh at 0%
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}

        {pendingSync.legacyConflicts.length > 0 && (
          <div className="peer-conflict-group">
            <h4>First-sync position differences</h4>
            {pendingSync.legacyConflicts.map((item) => (
              <div key={item.bookId} className="peer-conflict-item">
                <p className="small">
                  <strong>{item.title}</strong>: Laptop {formatProgressPercent(item.localProgress)} vs Phone{" "}
                  {formatProgressPercent(item.remoteProgress)}
                </p>
                <div className="peer-conflict-actions">
                  <Button
                    onClick={() => void window.readerApi.resolvePeerLegacyConflict(item.bookId, "local").then(() => loadStatus(false))}
                  >
                    Keep Laptop
                  </Button>
                  <Button
                    onClick={() => void window.readerApi.resolvePeerLegacyConflict(item.bookId, "remote").then(() => loadStatus(false))}
                  >
                    Use Phone
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}

        {pendingSync.editionMatchCandidates.length > 0 && (
          <div className="peer-conflict-group">
            <h4>Possible edition matches</h4>
            {pendingSync.editionMatchCandidates.map((item) => (
              <div key={item.localBookId} className="peer-conflict-item">
                <p className="small">
                  <strong>{item.localTitle}</strong> ({formatProgressPercent(item.remoteProgress)} on paired device, different EPUB bytes).
                </p>
                <div className="peer-conflict-actions">
                  <Button
                    onClick={() => void window.readerApi.resolvePeerEditionCandidate(item.localBookId, true).then(() => loadStatus(false))}
                  >
                    Apply passage
                  </Button>
                  <Button
                    onClick={() => void window.readerApi.resolvePeerEditionCandidate(item.localBookId, false).then(() => loadStatus(false))}
                  >
                    Skip
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}
      </aside>
    </div>
  );
}
