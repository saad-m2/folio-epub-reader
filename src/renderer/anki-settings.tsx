import React, { useCallback, useEffect, useMemo, useState } from "react";
import {
  ankiJobStatusLabel,
  CODEX_REASONING_EFFORT_FALLBACKS,
  isActiveAnkiJob,
  type AnkiCardJob,
  type AnkiHealthView,
  type AnkiStatusView,
} from "../shared/anki";
import { Button } from "./ui";

type Result<T> = { ok: true; value: T } | { ok: false; error: { code: string } };

export function ankiErrorMessage(code: string): string {
  switch (code) {
    case "ANKI_NO_ACTIVE_DECK":
      return "Set up or select an Anki deck first in Settings → Anki.";
    case "ANKI_UNKNOWN_PROFILE":
      return "The selected Anki deck profile was not found.";
    case "ANKI_UNREACHABLE":
      return "Cannot reach AnkiConnect. Open Anki Desktop with the AnkiConnect add-on (2055492159) installed.";
    case "ANKI_ONBOARDING_BUSY":
      return "A deck setup is already running. Wait for it to finish.";
    case "ANKI_IDEMPOTENCY_CONFLICT":
      return "That request ID was already used for another word.";
    case "ANKI_JOB_NOT_FOUND":
      return "That Anki job could not be found.";
    case "ANKI_RETRY_NOT_ALLOWED":
      return "Only failed Anki jobs can be retried.";
    case "ANKI_CODEX_UNAVAILABLE":
      return "Codex CLI is unavailable. Install Codex CLI and run `codex login` with ChatGPT.";
    case "INVALID_REQUEST":
      return "Check your input and try again.";
    default:
      return "The Anki operation could not be completed. Check Codex CLI and Anki Desktop, then try again.";
  }
}

export function AnkiSettings(): React.ReactElement {
  const [status, setStatus] = useState<AnkiStatusView | null>(null);
  const [health, setHealth] = useState<AnkiHealthView | null>(null);
  const [checkingHealth, setCheckingHealth] = useState(false);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");

  // Settings drafts
  const [ankiUrlDraft, setAnkiUrlDraft] = useState("http://127.0.0.1:8765");
  const [codexModelDraft, setCodexModelDraft] = useState("");
  const [codexReasoningDraft, setCodexReasoningDraft] = useState("");
  const [autoSyncDraft, setAutoSyncDraft] = useState(true);

  // Onboarding form
  const [deckName, setDeckName] = useState("");
  const [instructions, setInstructions] = useState("");
  const [profileId, setProfileId] = useState("");
  const [modelName, setModelName] = useState("");
  const [shareSamples, setShareSamples] = useState(true);
  const [onboarding, setOnboarding] = useState(false);

  const loadStatus = useCallback(async (syncDrafts = false): Promise<void> => {
    try {
      const result = (await window.readerApi.getAnkiStatus()) as Result<AnkiStatusView>;
      if (result.ok) {
        setStatus(result.value);
        if (syncDrafts) {
          setAnkiUrlDraft(result.value.config.ankiConnectUrl);
          setCodexModelDraft(result.value.config.codexModel ?? "");
          setCodexReasoningDraft(result.value.config.codexReasoningEffort ?? "");
          setAutoSyncDraft(result.value.config.autoSync);
        }
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } catch {
      setError("Could not load Anki status.");
    }
  }, []);

  const checkHealth = useCallback(async (): Promise<void> => {
    setCheckingHealth(true);
    setError("");
    try {
      const result = (await window.readerApi.checkAnkiHealth()) as Result<AnkiHealthView>;
      if (result.ok) {
        setHealth(result.value);
        if (!deckName && result.value.anki.decks.length > 0) {
          setDeckName(result.value.anki.decks[0]);
        }
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } catch {
      setError("Could not check Codex CLI and AnkiConnect.");
    } finally {
      setCheckingHealth(false);
    }
  }, [deckName]);

  useEffect(() => {
    void loadStatus(true);
    void checkHealth();
  }, [loadStatus, checkHealth]);

  const hasActiveJobs = Boolean(status?.jobs.some((job) => isActiveAnkiJob(job.status)));
  useEffect(() => {
    if (!hasActiveJobs) return;
    const timer = window.setInterval(() => void loadStatus(false), 2_000);
    const availableModels = health?.codex.availableModels ?? [];
  const selectedModelMeta = useMemo(
    () => availableModels.find((m) => m.slug === codexModelDraft.trim()),
    [availableModels, codexModelDraft],
  );
  const reasoningOptions = useMemo(() => {
    const base = selectedModelMeta?.supportedReasoningLevels && selectedModelMeta.supportedReasoningLevels.length > 0
      ? selectedModelMeta.supportedReasoningLevels
      : [...CODEX_REASONING_EFFORT_FALLBACKS];
    const current = codexReasoningDraft.trim();
    if (current && !base.includes(current)) {
      return [...base, current];
    }
    return base;
  }, [selectedModelMeta, codexReasoningDraft]);

  return () => window.clearInterval(timer);
  }, [hasActiveJobs, loadStatus]);

  async function selectActiveDeck(nextDeckId: string): Promise<void> {
    if (busy || !nextDeckId) return;
    setBusy(true);
    setNotice("");
    setError("");
    try {
      const result = (await window.readerApi.updateAnkiSettings({ activeDeckId: nextDeckId })) as Result<AnkiStatusView>;
      if (result.ok) {
        setStatus(result.value);
        setNotice("Active Anki deck updated.");
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } finally {
      setBusy(false);
    }
  }

  async function savePreferences(event: React.FormEvent): Promise<void> {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setNotice("");
    setError("");
    try {
      const result = (await window.readerApi.updateAnkiSettings({
        ankiConnectUrl: ankiUrlDraft.trim(),
        codexModel: codexModelDraft.trim() || null,
        codexReasoningEffort: codexReasoningDraft.trim() || null,
        autoSync: autoSyncDraft,
      })) as Result<AnkiStatusView>;
      if (result.ok) {
        setStatus(result.value);
        setAnkiUrlDraft(result.value.config.ankiConnectUrl);
        setCodexModelDraft(result.value.config.codexModel ?? "");
        setCodexReasoningDraft(result.value.config.codexReasoningEffort ?? "");
        setAutoSyncDraft(result.value.config.autoSync);
        setNotice("Anki settings saved.");
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } finally {
      setBusy(false);
    }
  }

  async function handleOnboard(event: React.FormEvent): Promise<void> {
    event.preventDefault();
    if (onboarding || !deckName.trim()) return;
    setOnboarding(true);
    setNotice("");
    setError("");
    try {
      const result = (await window.readerApi.onboardAnkiDeck({
        deckName: deckName.trim(),
        ...(instructions.trim() ? { instructions: instructions.trim() } : {}),
        ...(profileId.trim() ? { profileId: profileId.trim().toLowerCase() } : {}),
        ...(modelName.trim() ? { modelName: modelName.trim() } : {}),
        samples: shareSamples,
      })) as Result<{ id: string; deckName: string; targetDeckName: string }>;
      if (result.ok) {
        setInstructions("");
        setProfileId("");
        setModelName("");
        setNotice(`Deck profile "${result.value.id}" created for ${result.value.targetDeckName}.`);
        await loadStatus(false);
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } catch {
      setError("Could not set up the Anki deck. Make sure Anki Desktop and Codex CLI are ready.");
    } finally {
      setOnboarding(false);
    }
  }

  async function handleRetry(jobId: string): Promise<void> {
    setError("");
    try {
      const result = (await window.readerApi.retryAnkiJob(jobId)) as Result<AnkiCardJob>;
      if (result.ok) {
        await loadStatus(false);
      } else {
        setError(ankiErrorMessage(result.error.code));
      }
    } catch {
      setError("Could not retry the Anki job.");
    }
  }

  const availableModels = health?.codex.availableModels ?? [];
  const selectedModelMeta = useMemo(
    () => availableModels.find((m) => m.slug === codexModelDraft.trim()),
    [availableModels, codexModelDraft],
  );
  const reasoningOptions = useMemo(() => {
    const base = selectedModelMeta?.supportedReasoningLevels && selectedModelMeta.supportedReasoningLevels.length > 0
      ? selectedModelMeta.supportedReasoningLevels
      : [...CODEX_REASONING_EFFORT_FALLBACKS];
    const current = codexReasoningDraft.trim();
    if (current && !base.includes(current)) {
      return [...base, current];
    }
    return base;
  }, [selectedModelMeta, codexReasoningDraft]);

  return (
    <div className="settings-grid">
      <section className="card" aria-labelledby="anki-connection-title">
        <h2 id="anki-connection-title">Anki card creation</h2>
        <p className="muted">
          Select words while reading or open Anki from the reader toolbar to generate deck-specific cards
          with your local Codex CLI and send them to Anki Desktop through AnkiConnect.
        </p>

        <div className="form-row">
          <span className="small">Codex CLI</span>
          <span className="badge">
            {checkingHealth && !health
              ? "Checking…"
              : health?.codex.available
                ? `Ready (${health.codex.version ?? "ChatGPT"})`
                : "Needs setup"}
          </span>
        </div>
        {health && !health.codex.available && health.codex.error && (
          <p className="small muted" style={{ marginTop: -6, marginBottom: 10 }}>{health.codex.error}</p>
        )}

        <div className="form-row">
          <span className="small">Configured model</span>
          <span className="badge" data-testid="anki-active-model">
            {status?.config.codexModel ?? "Default Codex model"}
          </span>
        </div>

        <div className="form-row">
          <span className="small">Reasoning effort</span>
          <span className="badge" data-testid="anki-active-reasoning">
            {status?.config.codexReasoningEffort ?? "Model default"}
          </span>
        </div>

        <div className="form-row">
          <span className="small">AnkiConnect</span>
          <span className="badge">
            {checkingHealth && !health
              ? "Checking…"
              : health?.anki.reachable
                ? `Connected${health.anki.activeProfile ? ` (${health.anki.activeProfile})` : ""}`
                : "Not reachable"}
          </span>
        </div>
        {health && !health.anki.reachable && health.anki.error && (
          <p className="small muted" style={{ marginTop: -6, marginBottom: 10 }}>{health.anki.error}</p>
        )}

        <div style={{ marginTop: 12 }}>
          <Button onClick={() => void checkHealth()} disabled={checkingHealth}>
            {checkingHealth ? "Checking…" : "Check connection"}
          </Button>
        </div>

        <form onSubmit={(event) => void savePreferences(event)} style={{ marginTop: 20 }}>
          <h3>Preferences</h3>
          <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
            <label className="small" htmlFor="anki-connect-url">AnkiConnect URL</label>
            <input
              id="anki-connect-url"
              type="url"
              value={ankiUrlDraft}
              onChange={(e) => setAnkiUrlDraft(e.target.value)}
              placeholder="http://127.0.0.1:8765"
              style={{ flex: 1, minWidth: 180 }}
            />
          </div>
          <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
            <label className="small" htmlFor="anki-codex-model">Codex model</label>
            <input
              id="anki-codex-model"
              type="text"
              list="anki-codex-models-list"
              value={codexModelDraft}
              onChange={(e) => setCodexModelDraft(e.target.value)}
              placeholder="Default Codex model"
              style={{ flex: 1, minWidth: 180 }}
            />
            <datalist id="anki-codex-models-list">
              {availableModels.map((m) => (
                <option key={m.slug} value={m.slug}>
                  {m.displayName ? `${m.displayName} (${m.slug})` : m.slug}
                </option>
              ))}
            </datalist>
          </div>
          {availableModels.length > 0 && (
            <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
              <label className="small" htmlFor="anki-codex-model-preset">Available models</label>
              <select
                id="anki-codex-model-preset"
                className="reader-provider-picker"
                value={availableModels.some((m) => m.slug === codexModelDraft.trim()) ? codexModelDraft.trim() : ""}
                onChange={(e) => setCodexModelDraft(e.target.value)}
                style={{ flex: 1 }}
              >
                <option value="">Default Codex model (or custom above)</option>
                {availableModels.map((m) => (
                  <option key={m.slug} value={m.slug}>
                    {m.slug}{m.defaultReasoningLevel ? ` (default: ${m.defaultReasoningLevel})` : ""}
                  </option>
                ))}
              </select>
            </div>
          )}
          <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
            <label className="small" htmlFor="anki-codex-reasoning">Reasoning effort</label>
            <select
              id="anki-codex-reasoning"
              className="reader-provider-picker"
              value={codexReasoningDraft}
              onChange={(e) => setCodexReasoningDraft(e.target.value)}
              style={{ flex: 1 }}
            >
              <option value="">
                Model default{selectedModelMeta?.defaultReasoningLevel ? ` (${selectedModelMeta.defaultReasoningLevel})` : ""}
              </option>
              {reasoningOptions.map((level) => (
                <option key={level} value={level}>
                  {level}
                </option>
              ))}
            </select>
          </div>
          <div className="form-row">
            <label className="small" htmlFor="anki-auto-sync">Request AnkiWeb sync after adding</label>
            <input
              id="anki-auto-sync"
              type="checkbox"
              checked={autoSyncDraft}
              onChange={(e) => setAutoSyncDraft(e.target.checked)}
            />
          </div>
          <Button type="submit" disabled={busy}>
            Save preferences
          </Button>
        </form>

        {notice && <p className="small" role="status" style={{ marginTop: 12 }}>{notice}</p>}
        {error && <p className="small" role="alert" style={{ marginTop: 12 }}>{error}</p>}
      </section>

      <section className="card" aria-labelledby="anki-decks-title">
        <h2 id="anki-decks-title">Deck profiles</h2>
        {status && status.profiles.length > 0 ? (
          <>
            <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
              <label className="small" htmlFor="anki-active-deck">Active deck</label>
              <select
                id="anki-active-deck"
                className="reader-provider-picker"
                value={status.activeDeckId ?? ""}
                disabled={busy}
                onChange={(e) => void selectActiveDeck(e.target.value)}
                style={{ flex: 1 }}
              >
                {status.profiles.map((profile) => (
                  <option key={profile.id} value={profile.id}>
                    {profile.deckName} → {profile.targetDeckName} ({profile.modelName})
                  </option>
                ))}
              </select>
            </div>
            <p className="small muted" style={{ marginTop: 6 }}>
              New cards are added to the target subdeck (default <code>00_Added</code>) with duplicate checks across the parent deck.
            </p>
          </>
        ) : (
          <p className="small muted">
            No deck profile set up yet. Open Anki Desktop and set up a deck below.
          </p>
        )}

        <form onSubmit={(event) => void handleOnboard(event)} style={{ marginTop: 20 }}>
          <h3>Set up a deck</h3>
          <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
            <label className="small" htmlFor="anki-onboard-deck">Anki deck</label>
            {health && health.anki.decks.length > 0 ? (
              <select
                id="anki-onboard-deck"
                className="reader-provider-picker"
                value={deckName}
                onChange={(e) => setDeckName(e.target.value)}
                required
                style={{ flex: 1 }}
              >
                {health.anki.decks.map((name) => (
                  <option key={name} value={name}>{name}</option>
                ))}
              </select>
            ) : (
              <input
                id="anki-onboard-deck"
                type="text"
                value={deckName}
                onChange={(e) => setDeckName(e.target.value)}
                placeholder="e.g. German"
                required
                style={{ flex: 1 }}
              />
            )}
          </div>
          <div style={{ marginTop: 10 }}>
            <label className="small" htmlFor="anki-onboard-instructions" style={{ display: "block", marginBottom: 4 }}>
              Card instructions (optional)
            </label>
            <textarea
              id="anki-onboard-instructions"
              rows={3}
              maxLength={2000}
              value={instructions}
              onChange={(e) => setInstructions(e.target.value)}
              placeholder="e.g. German on the front with the article. English, plural, and a natural B1 example on the back."
              style={{ width: "100%" }}
            />
          </div>
          <details style={{ margin: "12px 0" }}>
            <summary className="small muted">Profile options</summary>
            <div className="form-row" style={{ gap: 8, alignItems: "center", marginTop: 10 }}>
              <label className="small" htmlFor="anki-onboard-id">Profile ID</label>
              <input
                id="anki-onboard-id"
                type="text"
                value={profileId}
                onChange={(e) => setProfileId(e.target.value)}
                placeholder="Generated from deck name"
                style={{ flex: 1 }}
              />
            </div>
            <div className="form-row" style={{ gap: 8, alignItems: "center" }}>
              <label className="small" htmlFor="anki-onboard-model">Note type</label>
              <input
                id="anki-onboard-model"
                type="text"
                value={modelName}
                onChange={(e) => setModelName(e.target.value)}
                placeholder="Detect from existing notes"
                style={{ flex: 1 }}
              />
            </div>
          </details>
          <div className="form-row">
            <label className="small" htmlFor="anki-onboard-samples">
              Share up to 4 example notes with Codex
            </label>
            <input
              id="anki-onboard-samples"
              type="checkbox"
              checked={shareSamples}
              onChange={(e) => setShareSamples(e.target.checked)}
            />
          </div>
          <Button type="submit" appearance="primary" disabled={onboarding || !deckName.trim()}>
            {onboarding ? "Creating profile with Codex…" : "Create deck profile"}
          </Button>
        </form>
      </section>

      <section className="card" aria-labelledby="anki-recent-title" style={{ gridColumn: "1 / -1" }}>
        <div className="form-row" style={{ paddingTop: 0 }}>
          <h2 id="anki-recent-title" style={{ margin: 0 }}>Recent Anki words</h2>
          <Button onClick={() => void loadStatus(false)}>Refresh</Button>
        </div>
        {status && status.jobs.length > 0 ? (
          <ul className="anki-job-list">
            {status.jobs.slice(0, 15).map((job) => (
              <li key={job.id} className="anki-job-item">
                <div className="anki-job-head">
                  <strong>{job.word}</strong>
                  <span className={`badge anki-status-${job.status}`}>
                    {ankiJobStatusLabel(job.status)}
                  </span>
                </div>
                <div className="small muted">
                  {[
                    job.targetDeckName ?? job.deckId,
                    job.source,
                    job.generated?.usedModel
                      ? `${job.generated.usedModel}${job.generated.usedReasoningEffort ? ` (${job.generated.usedReasoningEffort})` : ""}`
                      : "",
                  ]
                    .filter(Boolean)
                    .join(" · ")}
                </div>
                {job.error && <p className="small" role="alert">{job.error}</p>}
                {job.generated && (
                  <details>
                    <summary className="small muted">Generated fields ({job.generated.lemma})</summary>
                    <dl className="anki-fields-preview">
                      {Object.entries(job.generated.fields).map(([field, val]) => (
                        <React.Fragment key={field}>
                          <dt>{field}</dt>
                          <dd>{val || "—"}</dd>
                        </React.Fragment>
                      ))}
                    </dl>
                  </details>
                )}
                {job.status === "failed" && (
                  <div style={{ marginTop: 6 }}>
                    <Button onClick={() => void handleRetry(job.id)}>Retry</Button>
                  </div>
                )}
              </li>
            ))}
          </ul>
        ) : (
          <p className="small muted">No words submitted yet.</p>
        )}
      </section>
    </div>
  );
}
