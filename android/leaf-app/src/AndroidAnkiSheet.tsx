import { useCallback, useEffect, useRef, useState } from "react";
import { ankiJobStatusLabel, isActiveAnkiJob } from "../../../src/shared/anki";
import type {
  AndroidAnkiStatus,
  LeafAndroidBridge,
} from "./bridge/android-bridge";

export interface AndroidAnkiSheetProps {
  bridge: LeafAndroidBridge;
  initialWord: string;
  initialContext: string;
  onClose: () => void;
  dialogRef: React.RefObject<HTMLDivElement>;
}

export function AndroidAnkiSheet(props: AndroidAnkiSheetProps): JSX.Element {
  const { bridge, initialWord, initialContext, onClose, dialogRef } = props;
  const wordInputRef = useRef<HTMLInputElement | null>(null);
  const [word, setWord] = useState(initialWord);
  const [context, setContext] = useState(initialContext);
  const [notes, setNotes] = useState("");
  const [deckId, setDeckId] = useState("");
  const [status, setStatus] = useState<AndroidAnkiStatus | null>(null);
  const [loading, setLoading] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");

  useEffect(() => {
    setWord(initialWord);
    setContext(initialContext);
    setNotes("");
    setNotice("");
    setError("");
  }, [initialWord, initialContext]);

  const refreshStatus = useCallback(async (quiet = false): Promise<void> => {
    if (typeof bridge.getAnkiStatus !== "function") return;
    if (!quiet) setLoading(true);
    try {
      const res = await bridge.getAnkiStatus();
      if (res.ok) {
        setStatus(res.value);
        setDeckId((prev) => {
          if (prev && res.value.profiles.some((p) => p.id === prev)) return prev;
          return res.value.activeDeckId ?? res.value.profiles[0]?.id ?? "";
        });
      }
    } finally {
      if (!quiet) setLoading(false);
    }
  }, [bridge]);

  useEffect(() => {
    void refreshStatus(false);
  }, [refreshStatus]);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      wordInputRef.current?.focus();
    }, 0);
    return () => window.clearTimeout(timer);
  }, []);

  const hasActiveJobs = Boolean(status?.jobs.some((job) => isActiveAnkiJob(job.status)));
  useEffect(() => {
    if (!hasActiveJobs) return;
    const timer = window.setInterval(() => {
      void refreshStatus(true);
    }, 2_500);
    return () => window.clearInterval(timer);
  }, [hasActiveJobs, refreshStatus]);

  async function handleSubmit(event: React.FormEvent): Promise<void> {
    event.preventDefault();
    const trimmedWord = word.trim();
    if (!trimmedWord || submitting || typeof bridge.submitAnkiWord !== "function") return;
    setSubmitting(true);
    setNotice("");
    setError("");
    try {
      const res = await bridge.submitAnkiWord({
        word: trimmedWord,
        ...(context.trim() ? { context: context.trim() } : {}),
        ...(notes.trim() ? { notes: notes.trim() } : {}),
        ...(deckId ? { deckId } : {}),
        requestId: crypto.randomUUID(),
      });
      if (!res.ok) {
        setError("Could not send the word right now. Try again.");
        return;
      }
      if (res.value.ok) {
        setWord("");
        setContext("");
        setNotes("");
        setNotice(
          res.value.queuedLocally
            ? `Saved "${trimmedWord}" offline. It will send to Anki when your laptop is online.`
            : `Sent "${trimmedWord}" to Anki on your laptop.`,
        );
        await refreshStatus(true);
      } else {
        setError(
          res.value.errorMessage
            || (res.value.errorCode === "HOST_DISABLED"
              ? "Enable 'Host remote Anki card creation' in Windows Leaf → Settings → Connected Devices."
              : res.value.errorCode === "NO_ACTIVE_DECK"
                ? "Set up an Anki deck in Windows Leaf → Settings → Anki first."
                : "Could not add the word to Anki."),
        );
      }
    } finally {
      setSubmitting(false);
    }
  }

  async function handleRetry(jobId: string): Promise<void> {
    if (typeof bridge.retryAnkiJob !== "function") return;
    setError("");
    const res = await bridge.retryAnkiJob(jobId);
    if (res.ok && res.value.ok) {
      await refreshStatus(true);
    } else {
      setError(res.ok ? (res.value.errorMessage ?? "Could not retry that Anki card.") : "Laptop is offline.");
    }
  }

  async function handleDeletePending(id: string): Promise<void> {
    if (typeof bridge.deletePendingAnkiWord !== "function") return;
    const res = await bridge.deletePendingAnkiWord(id);
    if (res.ok) setStatus(res.value);
  }

  const connectionSummary = !status
    ? (loading ? "Checking laptop…" : "Ready")
    : !status.paired
      ? "Not paired with Windows Leaf yet — words will queue locally until you pair in Settings → Sync."
      : !status.online
        ? "Laptop offline — words added now will queue locally and send when connected."
        : status.hostDisabled
          ? "Remote Anki is off on your laptop. Enable it in Windows Leaf → Settings → Connected Devices."
          : status.profiles.length === 0
            ? "Connected to laptop, but no Anki deck is set up yet in Windows Leaf → Settings → Anki."
            : "Connected to laptop";

  return (
    <div
      className="reader-sheet reader-anki-sheet"
      role="dialog"
      aria-modal="true"
      aria-labelledby="reader-anki-title"
      id="reader-anki-sheet"
      ref={dialogRef}
      tabIndex={-1}
    >
      <div className="reader-sheet-handle" aria-hidden="true" />
      <div className="reader-sheet-header">
        <h3 id="reader-anki-title" className="reader-sheet-title">Add to Anki</h3>
        <button
          type="button"
          className="reader-icon-btn reader-sheet-close"
          aria-label="Close"
          onClick={onClose}
        >
          <svg className="ico" viewBox="0 0 24 24" aria-hidden="true">
            <path d="M6 6l12 12M18 6 6 18" />
          </svg>
        </button>
      </div>
      <div className="reader-sheet-body reader-anki-body">
        <div className="anki-status-row">
          <p className="anki-connection-note" role="status">{connectionSummary}</p>
          <button
            type="button"
            className="btn-ghost anki-refresh-btn"
            disabled={loading}
            onClick={() => { void refreshStatus(false); }}
          >
            {loading ? "Syncing…" : "Refresh"}
          </button>
        </div>

        <form className="anki-form" onSubmit={(event) => { void handleSubmit(event); }}>
          <label className="anki-input-group">
            <span>Word or phrase</span>
            <input
              ref={wordInputRef}
              type="text"
              maxLength={300}
              required
              autoComplete="off"
              placeholder="e.g. Vorschlag"
              value={word}
              onChange={(event) => setWord(event.target.value)}
            />
          </label>
          <label className="anki-input-group">
            <span>Sentence <small>(optional)</small></span>
            <textarea
              rows={2}
              maxLength={6000}
              placeholder="Optional sentence context"
              value={context}
              onChange={(event) => setContext(event.target.value)}
            />
          </label>
          <label className="anki-input-group">
            <span>Notes <small>(optional)</small></span>
            <input
              type="text"
              maxLength={2000}
              placeholder="e.g. include plural"
              value={notes}
              onChange={(event) => setNotes(event.target.value)}
            />
          </label>
          {status && status.profiles.length > 0 ? (
            <label className="anki-input-group">
              <span>Deck profile</span>
              <select value={deckId} onChange={(event) => setDeckId(event.target.value)}>
                {status.profiles.map((profile) => (
                  <option key={profile.id} value={profile.id}>
                    {profile.deckName} ({profile.targetDeckName})
                  </option>
                ))}
              </select>
            </label>
          ) : null}

          <button
            type="submit"
            className="btn-primary anki-submit-btn"
            disabled={submitting || !word.trim() || Boolean(status?.hostDisabled)}
          >
            {submitting ? "Adding…" : "Add to Anki"}
          </button>

          {notice ? <p className="anki-notice" role="status">{notice}</p> : null}
          {error ? <p className="anki-error" role="alert">{error}</p> : null}
        </form>

        {status && status.pending.length > 0 ? (
          <section className="anki-section" aria-label="Queued offline">
            <div className="anki-section-head">
              <h4>Queued offline ({status.pending.length})</h4>
            </div>
            <ul className="anki-list">
              {status.pending.map((item) => (
                <li key={item.id} className="anki-card-item">
                  <div className="anki-card-head">
                    <strong>{item.word}</strong>
                    <span className="anki-pill">Queued locally</span>
                  </div>
                  {item.lastError ? <p className="anki-error">{item.lastError}</p> : null}
                  <div className="anki-card-actions">
                    <button
                      type="button"
                      className="btn-secondary"
                      onClick={() => { void handleDeletePending(item.id); }}
                    >
                      Remove
                    </button>
                  </div>
                </li>
              ))}
            </ul>
          </section>
        ) : null}

        {status && status.jobs.length > 0 ? (
          <section className="anki-section" aria-label="Recent words">
            <div className="anki-section-head">
              <h4>Recent words</h4>
            </div>
            <ul className="anki-list">
              {status.jobs.slice(0, 10).map((job) => (
                <li key={job.id} className="anki-card-item">
                  <div className="anki-card-head">
                    <strong>{job.word}</strong>
                    <span className={`anki-pill anki-pill-${job.status}`}>
                      {ankiJobStatusLabel(job.status)}
                    </span>
                  </div>
                  {job.error ? <p className="anki-error">{job.error}</p> : null}
                  {job.generated ? (
                    <details className="anki-fields-details">
                      <summary>
                        {job.generated.lemma}
                        {job.generated.usedModel
                          ? ` · ${job.generated.usedModel}${job.generated.usedReasoningEffort ? ` (${job.generated.usedReasoningEffort})` : ""}`
                          : ""}
                      </summary>
                      <dl className="anki-fields-dl">
                        {Object.entries(job.generated.fields).map(([field, val]) => (
                          <div key={field} className="anki-field-pair">
                            <dt>{field}</dt>
                            <dd>{val || "—"}</dd>
                          </div>
                        ))}
                      </dl>
                    </details>
                  ) : null}
                  {job.status === "failed" ? (
                    <div className="anki-card-actions">
                      <button
                        type="button"
                        className="btn-secondary"
                        onClick={() => { void handleRetry(job.id); }}
                      >
                        Retry
                      </button>
                    </div>
                  ) : null}
                </li>
              ))}
            </ul>
          </section>
        ) : null}
      </div>
    </div>
  );
}
