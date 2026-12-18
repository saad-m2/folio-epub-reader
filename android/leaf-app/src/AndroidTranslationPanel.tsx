import { useEffect, useId, useRef, useState } from "react";
import type { FormEvent } from "react";
import type {
  AndroidPeerLiveStatus,
  TranslationFailureCode,
  TranslationProvider,
  TranslationProvidersSnapshot,
  TranslationServiceId,
} from "./bridge/android-bridge";

const CLOUD_PROVIDERS: readonly TranslationProvider[] = ["microsoft", "zpk", "lara", "traduck", "deepl"];

const PROVIDER_LABELS: Record<TranslationServiceId, string> = {
  microsoft: "Microsoft Translator",
  zpk: "ZPK",
  lara: "Lara Translate",
  traduck: "Traduck",
  deepl: "DeepL",
  remote_ollama: "Paired Laptop (Ollama)",
};

const REMOTE_OLLAMA_FAILURE_CODES = new Set<TranslationFailureCode>([
  "peer_offline",
  "peer_timeout",
  "model_unloaded",
  "model_missing",
  "model_out_of_memory",
  "model_unexpected_reload",
  "model_timeout",
  "model_load_failed",
]);

export function firstAvailableCloudProvider(snapshot: TranslationProvidersSnapshot | null): TranslationProvider | null {
  if (!snapshot) return null;
  for (const provider of CLOUD_PROVIDERS) {
    const account = snapshot.providers.find((item) => item.provider === provider);
    if (account?.configured && !account.credentialError && account.availability !== "exhausted") {
      return provider;
    }
  }
  for (const provider of CLOUD_PROVIDERS) {
    const account = snapshot.providers.find((item) => item.provider === provider);
    if (account?.configured && !account.credentialError) {
      return provider;
    }
  }
  return null;
}

type ProviderAccount = TranslationProvidersSnapshot["providers"][number];
type CredentialName = "primary" | "secondary";

interface CredentialField {
  name: CredentialName;
  label: string;
  secret: boolean;
  required: boolean;
  maxLength: number;
  autoComplete: string;
  placeholder?: string;
}

interface CredentialSpec {
  primary: CredentialField;
  secondary?: CredentialField;
  note: string;
}

type CredentialValues = Record<CredentialName, string>;

const CREDENTIAL_SPECS: Record<TranslationProvider, CredentialSpec> = {
  microsoft: {
    primary: { name: "primary", label: "API key", secret: true, required: true, maxLength: 512, autoComplete: "new-password" },
    secondary: {
      name: "secondary",
      label: "Resource region (optional)",
      secret: false,
      required: false,
      maxLength: 40,
      autoComplete: "off",
      placeholder: "e.g. westeurope",
    },
    note: "Use the F0 free tier. An availability check sends “Guten Tag.” and uses a little allowance.",
  },
  zpk: {
    primary: { name: "primary", label: "Application ID", secret: false, required: true, maxLength: 512, autoComplete: "off" },
    secondary: { name: "secondary", label: "API key", secret: true, required: true, maxLength: 512, autoComplete: "new-password" },
    note: "Keep the account unfunded. An availability check sends “Guten Tag.” and uses a little allowance.",
  },
  lara: {
    primary: { name: "primary", label: "Access key ID", secret: false, required: true, maxLength: 512, autoComplete: "off" },
    secondary: { name: "secondary", label: "Access key secret", secret: true, required: true, maxLength: 512, autoComplete: "new-password" },
    note: "Use Free / Lara Standard. An availability check sends “Guten Tag.” and uses a little allowance.",
  },
  traduck: {
    primary: { name: "primary", label: "API key", secret: true, required: true, maxLength: 512, autoComplete: "new-password" },
    note: "The free tier stops at quota. An availability check translates “Guten Tag.” and uses one request.",
  },
  deepl: {
    primary: { name: "primary", label: "API key", secret: true, required: true, maxLength: 512, autoComplete: "new-password" },
    note: "Use the API free cutoff. An availability check reads account usage without translating.",
  },
};

function emptyCredentials(): CredentialValues {
  return { primary: "", secondary: "" };
}

function safeIdPart(value: string): string {
  return value.replace(/[^a-zA-Z0-9_-]/g, "");
}

function providerAccount(snapshot: TranslationProvidersSnapshot | null, provider: TranslationProvider): ProviderAccount | undefined {
  return snapshot?.providers.find((item) => item.provider === provider);
}

function availabilityLabel(account: ProviderAccount | undefined): string {
  if (!account || !account.configured) return "Not connected";
  if (account.credentialError) return "Credentials need attention";
  if (account.availability === "exhausted") return "Allowance exhausted";
  if (account.availability === "available") return "Allowance available";
  return "Allowance not confirmed";
}

function availabilityState(account: ProviderAccount | undefined): string {
  if (!account || !account.configured) return "not-connected";
  if (account.credentialError) return "credential-error";
  return account.availability;
}

function formattedReset(account: ProviderAccount | undefined): string | null {
  if (!account?.configured || typeof account.resetAt !== "number" || !Number.isFinite(account.resetAt)) return null;
  const date = new Date(account.resetAt);
  if (Number.isNaN(date.getTime())) return null;
  return date.toLocaleString();
}

export function translationErrorMessage(code: TranslationFailureCode): string {
  switch (code) {
    case "exhausted":
      return "No connected cloud allowance is available. Check availability in Settings, or choose another connected provider.";
    case "rate_limited":
      return "The provider is temporarily limiting requests. Wait a moment, then retry or choose another provider in Settings.";
    case "authentication":
      return "The provider could not authorize this request. Replace or check your credentials in Settings.";
    case "network":
      return "The cloud provider could not be reached. Check your connection, then retry.";
    case "timeout":
      return "The cloud provider took too long to answer. Retry or choose another provider in Settings.";
    case "cancelled":
      return "This translation was cancelled or interrupted. Retry, or select the text again and press Translate.";
    case "invalid_output":
      return "The provider did not return usable text. Retry or choose another provider in Settings.";
    case "service_error":
      return "The provider responded in a way Leaf could not interpret. Retry, or run Check availability in Settings.";
    case "invalid_request":
      return "Check the provider credentials and the selection size, then try again.";
    case "storage":
      return "Saved credentials could not be protected or opened on this device. Check the provider settings and try again.";
    case "not_configured":
      return "No translation provider is configured. Connect a provider and choose it in Settings before translating.";
    case "peer_offline":
      return "Your paired laptop is offline or unreachable right now. Switch to a cloud provider or reconnect your laptop and retry.";
    case "peer_timeout":
      return "Your paired laptop took too long to respond. Retry or switch to a cloud provider.";
    case "model_unloaded":
      return "The local model on your paired laptop is not loaded. Tap Load on Laptop in Reader settings, or switch to a cloud provider.";
    case "model_missing":
      return "The translation model is not installed on your paired laptop. Install it in Ollama on Windows, or switch to a cloud provider.";
    case "model_out_of_memory":
      return "Your paired laptop ran out of memory for the local translation model. Close heavy apps on your laptop or switch to a cloud provider.";
    case "model_unexpected_reload":
      return "The local model on your paired laptop reloaded mid-translation, so partial output was discarded. Retry or switch to a cloud provider.";
    case "model_timeout":
      return "The local translation model on your paired laptop timed out. Retry or switch to a cloud provider.";
    case "model_load_failed":
      return "Your paired laptop could not load its local translation model. Check Ollama on Windows or switch to a cloud provider.";
    default:
      return "The translation request could not finish. Retry or check the provider in Settings.";
  }
}

export interface AndroidTranslationPanelProps {
  snapshot: TranslationProvidersSnapshot | null;
  onSave: (provider: TranslationProvider, credentials: { primary: string; secondary?: string }) => Promise<boolean>;
  onRemove: (provider: TranslationProvider) => Promise<boolean>;
  onCheck: (provider: TranslationProvider) => Promise<boolean>;
  onChoose: (provider: TranslationServiceId) => Promise<boolean>;
  remoteLiveStatus?: AndroidPeerLiveStatus | null;
  remoteBusy?: boolean;
  remoteError?: string | null;
  onLoadRemoteOllama?: () => Promise<void>;
  onUnloadRemoteOllama?: () => Promise<void>;
  /** Load or bridge error supplied by the parent settings screen. */
  error?: string | null;
  /** Reloads provider state after a parent-supplied error. */
  onReload?: () => void;
}

interface PendingOperation {
  provider: TranslationProvider;
  operation: "save" | "remove" | "check";
}

export function AndroidTranslationProviderSelect(props: {
  snapshot: TranslationProvidersSnapshot | null;
  onChoose: (provider: TranslationServiceId) => Promise<boolean>;
  remoteLiveStatus?: AndroidPeerLiveStatus | null;
  remoteBusy?: boolean;
  remoteError?: string | null;
  onLoadRemoteOllama?: () => Promise<void>;
  onUnloadRemoteOllama?: () => Promise<void>;
}): JSX.Element {
  const { snapshot, onChoose, remoteLiveStatus = null, remoteBusy = false, remoteError = null, onLoadRemoteOllama, onUnloadRemoteOllama } = props;
  const baseId = safeIdPart(useId());
  const selectId = `android-translation-service-${baseId}`;
  const mounted = useRef(true);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState("");
  const [notice, setNotice] = useState("");
  const current = snapshot?.current ?? null;
  const remoteAvailable = Boolean(snapshot?.remoteOllamaAvailable);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  useEffect(() => {
    setFailure("");
    setNotice("");
  }, [current]);

  async function choose(next: TranslationServiceId): Promise<void> {
    if (busy || !snapshot || next === current) return;
    setBusy(true);
    setFailure("");
    setNotice("");
    try {
      const ok = await onChoose(next);
      if (!mounted.current) return;
      if (ok) setNotice(`${PROVIDER_LABELS[next]} selected. This provider is used only after you press Translate.`);
      else setFailure(`Could not select ${PROVIDER_LABELS[next]}. Try again.`);
    } catch {
      if (mounted.current) setFailure(`Could not select ${PROVIDER_LABELS[next]}. Try again.`);
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  const remoteLoaded = remoteLiveStatus?.ollamaState === "loaded";
  const remoteOnline = Boolean(remoteLiveStatus?.online);

  return (
    <div className="android-translation-select">
      <label className="android-translation-select-label" htmlFor={selectId}>
        Translation service
      </label>
      <select
        id={selectId}
        className="select-input"
        value={current ?? ""}
        disabled={!snapshot || busy}
        onChange={(event) => {
          const next = event.target.value as TranslationServiceId;
          if (next) void choose(next);
        }}
      >
        {!snapshot ? <option value="">Loading providers…</option> : null}
        {snapshot && !current ? <option value="">Choose a provider</option> : null}
        {CLOUD_PROVIDERS.map((provider) => {
          const account = providerAccount(snapshot, provider);
          const disabled = !account?.configured || Boolean(account.credentialError);
          const suffix = !account?.configured
            ? " (not connected)"
            : account.credentialError
              ? " (credentials need attention)"
              : account.availability === "exhausted"
                ? " (allowance exhausted)"
                : "";
          return (
            <option key={provider} value={provider} disabled={disabled}>
              {PROVIDER_LABELS[provider]}{suffix}
            </option>
          );
        })}
        <option value="remote_ollama" disabled={!remoteAvailable}>
          {PROVIDER_LABELS.remote_ollama}{!remoteAvailable ? " (pair laptop first)" : ""}
        </option>
      </select>
      {current === "remote_ollama" ? (
        <div className="android-remote-ollama-controls" data-testid="remote-ollama-controls">
          <p className="android-translation-note">
            {remoteLiveStatus
              ? remoteOnline
                ? remoteLiveStatus.ollamaState === "unavailable"
                  ? `Laptop online (${remoteLiveStatus.pathType === "direct" ? "Direct" : "Relayed"}) · Ollama isn't running on your laptop`
                  : remoteLiveStatus.ollamaState === "missing"
                    ? `Laptop online (${remoteLiveStatus.pathType === "direct" ? "Direct" : "Relayed"}) · Translation model not installed in Ollama`
                    : `Laptop online (${remoteLiveStatus.pathType === "direct" ? "Direct" : "Relayed"}) · Model ${remoteLoaded ? "loaded" : "not loaded"}`
                : "Laptop offline · Paired Laptop (Ollama) never falls back to cloud providers automatically."
              : "Paired Laptop (Ollama) uses your laptop's local model and never falls back to cloud providers automatically."}
          </p>
          {remoteError ? <p className="android-translation-alert" role="alert">{remoteError}</p> : null}
          {(!remoteLoaded && onLoadRemoteOllama) || (remoteLoaded && onUnloadRemoteOllama) ? (
            <div className="android-translation-actions">
              {!remoteLoaded && onLoadRemoteOllama ? (
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || remoteBusy || !remoteAvailable}
                  onClick={() => { void onLoadRemoteOllama(); }}
                >
                  {remoteBusy ? "Loading…" : "Load on Laptop"}
                </button>
              ) : null}
              {remoteLoaded && onUnloadRemoteOllama ? (
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || remoteBusy}
                  onClick={() => { void onUnloadRemoteOllama(); }}
                >
                  {remoteBusy ? "Unloading…" : "Unload on Laptop"}
                </button>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}
      {busy ? <p className="android-translation-note" role="status">Selecting translation service…</p> : null}
      {notice ? <p className="android-translation-notice" role="status">{notice}</p> : null}
      {failure ? <p className="android-translation-alert" role="alert">{failure}</p> : null}
    </div>
  );
}

export function AndroidTranslationPanel(props: AndroidTranslationPanelProps): JSX.Element {
  const {
    snapshot,
    onSave,
    onRemove,
    onCheck,
    onChoose,
    remoteLiveStatus = null,
    remoteBusy = false,
    remoteError = null,
    onLoadRemoteOllama,
    onUnloadRemoteOllama,
    error = null,
    onReload,
  } = props;
  const baseId = safeIdPart(useId());
  const headingId = `android-translation-heading-${baseId}`;
  const mounted = useRef(true);
  const lock = useRef(false);
  const toggleButtons = useRef<Partial<Record<TranslationProvider, HTMLButtonElement | null>>>({});
  const restoreFocus = useRef<TranslationProvider | null>(null);
  const [editing, setEditing] = useState<TranslationProvider | null>(null);
  const [removeCandidate, setRemoveCandidate] = useState<TranslationProvider | null>(null);
  const [credentials, setCredentials] = useState<CredentialValues>(emptyCredentials);
  const [pending, setPending] = useState<PendingOperation | null>(null);
  const [failure, setFailure] = useState("");
  const [notice, setNotice] = useState("");
  const busy = pending !== null;

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  useEffect(() => {
    if (busy || editing || !restoreFocus.current) return;
    const provider = restoreFocus.current;
    restoreFocus.current = null;
    toggleButtons.current[provider]?.focus();
  }, [busy, editing]);

  function formId(provider: TranslationProvider): string {
    return `android-translation-form-${baseId}-${provider}`;
  }

  function closeForm(provider: TranslationProvider): void {
    setCredentials(emptyCredentials());
    setEditing(null);
    setFailure("");
    restoreFocus.current = provider;
  }

  function toggleForm(provider: TranslationProvider): void {
    setRemoveCandidate(null);
    if (editing === provider) {
      closeForm(provider);
      return;
    }
    setEditing(provider);
    setCredentials(emptyCredentials());
    setFailure("");
    setNotice("");
  }

  async function run(
    provider: TranslationProvider,
    operation: PendingOperation["operation"],
    action: () => Promise<boolean>,
    successMessage: string,
    failureMessage: string,
  ): Promise<boolean> {
    if (lock.current) return false;
    lock.current = true;
    setPending({ provider, operation });
    setFailure("");
    setNotice("");
    try {
      const ok = await action();
      if (!mounted.current) return false;
      if (ok) setNotice(successMessage);
      else setFailure(failureMessage);
      return ok;
    } catch {
      if (mounted.current) setFailure(failureMessage);
      return false;
    } finally {
      lock.current = false;
      if (mounted.current) setPending(null);
    }
  }

  function submit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    const provider = editing;
    if (!provider || lock.current) return;
    const spec = CREDENTIAL_SPECS[provider];
    const primary = credentials.primary.trim();
    const secondary = credentials.secondary.trim();
    if (!primary || (spec.secondary?.required && !secondary)) {
      const labels = [spec.primary.label, ...(spec.secondary?.required ? [spec.secondary.label] : [])];
      setFailure(`Enter ${labels.join(" and ").toLowerCase()} before saving.`);
      return;
    }
    const payload: { primary: string; secondary?: string } = secondary ? { primary, secondary } : { primary };
    // New secrets are write-only. Clear the fields even if saving fails.
    setCredentials(emptyCredentials());
    void run(
      provider,
      "save",
      () => onSave(provider, payload),
      `${PROVIDER_LABELS[provider]} account saved. Your current provider selection is unchanged.`,
      `Could not save ${PROVIDER_LABELS[provider]} credentials. Check the fields and try again.`,
    ).then((ok) => {
      if (ok && mounted.current) {
        restoreFocus.current = provider;
        setEditing(null);
      }
    });
  }

  function remove(provider: TranslationProvider): void {
    setRemoveCandidate(null);
    if (editing === provider) closeForm(provider);
    void run(
      provider,
      "remove",
      () => onRemove(provider),
      `${PROVIDER_LABELS[provider]} account removed from this device.`,
      `Could not remove ${PROVIDER_LABELS[provider]}. Try again.`,
    );
  }

  function check(provider: TranslationProvider): void {
    void run(
      provider,
      "check",
      () => onCheck(provider),
      `Availability check finished for ${PROVIDER_LABELS[provider]}. Your current provider is unchanged.`,
      `Could not check ${PROVIDER_LABELS[provider]} availability. Try again.`,
    );
  }

  return (
    <section className="panel android-translation-panel" aria-labelledby={headingId} aria-busy={busy}>
      <div className="panel-heading">
        <h2 id={headingId} className="panel-title">Cloud translation</h2>
        <p className="panel-note">
          Select German text in a book and tap Translate to see the English result.
        </p>
      </div>

      <p className="android-translation-copy">
        Leaf sends selected text to your current service. If its allowance runs out, Leaf can switch to a connected account, following Microsoft → ZPK → Lara → Traduck → DeepL.
      </p>
      <p className="android-translation-copy">
        Use accounts with provider-enforced free cutoffs. Paid accounts can incur charges.
      </p>

      <AndroidTranslationProviderSelect
        snapshot={snapshot}
        onChoose={onChoose}
        remoteLiveStatus={remoteLiveStatus}
        remoteBusy={remoteBusy}
        remoteError={remoteError}
        onLoadRemoteOllama={onLoadRemoteOllama}
        onUnloadRemoteOllama={onUnloadRemoteOllama}
      />

      {!snapshot ? <p className="android-translation-note" role="status">Reading translation settings…</p> : null}
      {error || failure ? (
        <div className="android-translation-alert" role="alert">
          <p>{error || failure}</p>
          {error && onReload ? (
            <button type="button" className="btn-secondary" disabled={busy} onClick={onReload}>Try again</button>
          ) : null}
        </div>
      ) : null}
      {notice ? <p className="android-translation-notice" role="status">{notice}</p> : null}

      <div className="android-translation-provider-list">
        {CLOUD_PROVIDERS.map((provider) => {
          const account = providerAccount(snapshot, provider);
          const spec = CREDENTIAL_SPECS[provider];
          const current = snapshot?.current === provider;
          const isEditing = editing === provider;
          const providerBusy = pending?.provider === provider;
          const status = !snapshot ? "Loading provider status…" : availabilityLabel(account);
          const reset = formattedReset(account);
          const disabled = !snapshot || busy;
          return (
            <article
              key={provider}
              className="android-translation-provider"
              data-provider={provider}
              data-state={availabilityState(account)}
              aria-labelledby={`${baseId}-title-${provider}`}
              aria-busy={providerBusy}
            >
              <div className="android-translation-provider-head">
                <h3 id={`${baseId}-title-${provider}`} className="android-translation-provider-title">
                  {PROVIDER_LABELS[provider]}
                </h3>
                {current ? <span className="android-translation-badge">Current</span> : null}
              </div>
              <p className="android-translation-status" data-state={availabilityState(account)}>
                {status}
                {reset ? <span className="android-translation-reset"> · Provider-reported reset: {reset}</span> : null}
              </p>
              {account?.configured && account.credentialError ? (
                <p className="android-translation-note">Remove this account and connect it again to reset its saved credentials.</p>
              ) : null}
              <p className="android-translation-note">{spec.note}</p>
              <div className="android-translation-actions">
                <button
                  ref={(node) => { toggleButtons.current[provider] = node; }}
                  type="button"
                  className="btn-secondary"
                  disabled={disabled}
                  aria-expanded={isEditing}
                  aria-controls={isEditing ? formId(provider) : undefined}
                  onClick={() => toggleForm(provider)}
                >
                  {isEditing ? "Cancel" : account?.configured ? "Replace credentials" : "Connect"}
                  <span className="sr-only"> {PROVIDER_LABELS[provider]}</span>
                </button>
                {account?.configured ? (
                  <button
                    type="button"
                    className="btn-secondary"
                    disabled={disabled}
                    onClick={() => check(provider)}
                  >
                    Check availability
                    <span className="sr-only"> for {PROVIDER_LABELS[provider]}</span>
                  </button>
                ) : null}
                {account?.configured ? (
                  <button
                    type="button"
                    className="btn-ghost"
                    disabled={disabled}
                    aria-expanded={removeCandidate === provider}
                    onClick={() => setRemoveCandidate(provider)}
                  >
                    Remove account
                    <span className="sr-only"> {PROVIDER_LABELS[provider]}</span>
                  </button>
                ) : null}
              </div>
              {removeCandidate === provider ? (
                <div className="android-translation-provider" role="group" aria-label={`Remove ${PROVIDER_LABELS[provider]} account`}>
                  <p className="android-translation-note">Remove the saved credentials and allowance status from this device?</p>
                  <div className="android-translation-actions">
                    <button type="button" className="btn-secondary" disabled={busy} onClick={() => remove(provider)}>Confirm removal</button>
                    <button type="button" className="btn-ghost" onClick={() => setRemoveCandidate(null)}>Cancel removal</button>
                  </div>
                </div>
              ) : null}
              {providerBusy ? (
                <p className="android-translation-note" role="status">
                  {pending.operation === "save"
                    ? "Saving credentials…"
                    : pending.operation === "check"
                      ? "Checking availability…"
                      : "Removing account…"}
                </p>
              ) : null}
              {isEditing ? (
                <form
                  id={formId(provider)}
                  className="android-translation-form"
                  onSubmit={submit}
                  autoComplete="off"
                  aria-labelledby={`${baseId}-title-${provider}`}
                >
                  <fieldset disabled={busy}>
                    <legend className="sr-only">{PROVIDER_LABELS[provider]} credentials</legend>
                    {[spec.primary, ...(spec.secondary ? [spec.secondary] : [])].map((field) => (
                      <label key={field.name} className="android-translation-field" htmlFor={`${formId(provider)}-${field.name}`}>
                        <span>{field.label}</span>
                        <input
                          id={`${formId(provider)}-${field.name}`}
                          name={field.name}
                          className="select-input"
                          type={field.secret ? "password" : "text"}
                          value={credentials[field.name]}
                          required={field.required}
                          maxLength={field.maxLength}
                          autoComplete={field.autoComplete}
                          spellCheck={false}
                          autoCapitalize="none"
                          placeholder={field.placeholder}
                          onChange={(event) =>
                            setCredentials((current) => ({ ...current, [field.name]: event.target.value }))
                          }
                        />
                      </label>
                    ))}
                    <p className="android-translation-note">
                      Credentials are encrypted with Android Keystore. Choose the service separately after saving.
                    </p>
                    <div className="android-translation-form-actions">
                      <button type="submit" className="btn-primary" disabled={busy}>Save account</button>
                      <button
                        type="button"
                        className="btn-secondary"
                        disabled={busy}
                        onClick={() => closeForm(provider)}
                      >
                        Cancel
                      </button>
                    </div>
                  </fieldset>
                </form>
              ) : null}
            </article>
          );
        })}
      </div>

    </section>
  );
}

export type AndroidTranslationResultState =
  | { kind: "loading"; provider: TranslationServiceId | null }
  | { kind: "streaming"; provider: TranslationServiceId; text: string }
  | { kind: "success"; text: string; provider: TranslationServiceId; fallback: boolean }
  | { kind: "error"; code: TranslationFailureCode; failedProvider?: TranslationServiceId | null };

export interface AndroidTranslationResultProps {
  state: AndroidTranslationResultState;
  onClose: () => void;
  onRetry: () => void;
  onCopy: (text: string) => Promise<boolean>;
  fallbackCloudProvider?: TranslationProvider | null;
  onSwitchToCloud?: (provider: TranslationProvider) => Promise<boolean>;
}

type CopyState = "idle" | "copied" | "failed";

export function AndroidTranslationResult(props: AndroidTranslationResultProps): JSX.Element {
  const { state, onClose, onRetry, onCopy, fallbackCloudProvider = null, onSwitchToCloud } = props;
  const baseId = safeIdPart(useId());
  const titleId = `android-translation-result-title-${baseId}`;
  const bodyId = `android-translation-result-body-${baseId}`;
  const mounted = useRef(true);
  const latestText = useRef("");
  const [expanded, setExpanded] = useState(false);
  const [copyState, setCopyState] = useState<CopyState>("idle");
  const [switchingCloud, setSwitchingCloud] = useState(false);
  const [switchedCloudNotice, setSwitchedCloudNotice] = useState<string | null>(null);
  const swipeStart = useRef<{ pointerId: number; x: number; y: number } | null>(null);
  const successText = state.kind === "success" ? state.text : "";
  latestText.current = successText;

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  useEffect(() => {
    setExpanded(false);
    setCopyState("idle");
    setSwitchingCloud(false);
    setSwitchedCloudNotice(null);
  }, [state.kind, successText]);

  async function copy(): Promise<void> {
    if (state.kind !== "success") return;
    const copying = state.text;
    setCopyState("idle");
    try {
      const ok = await onCopy(copying);
      if (mounted.current && latestText.current === copying) setCopyState(ok ? "copied" : "failed");
    } catch {
      if (mounted.current && latestText.current === copying) setCopyState("failed");
    }
  }

  async function switchToCloud(): Promise<void> {
    if (!onSwitchToCloud || !fallbackCloudProvider || switchingCloud) return;
    setSwitchingCloud(true);
    setSwitchedCloudNotice(null);
    try {
      const ok = await onSwitchToCloud(fallbackCloudProvider);
      if (mounted.current) {
        setSwitchedCloudNotice(
          ok
            ? `Switched to ${PROVIDER_LABELS[fallbackCloudProvider]}. Press Retry to translate.`
            : `Could not switch to ${PROVIDER_LABELS[fallbackCloudProvider]}.`,
        );
      }
    } finally {
      if (mounted.current) setSwitchingCloud(false);
    }
  }

  const showCloudSwitchButton = state.kind === "error"
    && Boolean(onSwitchToCloud)
    && Boolean(fallbackCloudProvider)
    && !switchedCloudNotice
    && (REMOTE_OLLAMA_FAILURE_CODES.has(state.code) || state.failedProvider === "remote_ollama");

  const announcement = state.kind === "loading"
    ? state.provider
      ? `Translating with ${PROVIDER_LABELS[state.provider]}.`
      : "Preparing translation."
    : state.kind === "streaming"
      ? `Receiving translation from ${PROVIDER_LABELS[state.provider]}.`
      : state.kind === "success"
        ? state.fallback
          ? `Translation ready from ${PROVIDER_LABELS[state.provider]} after switching providers.`
          : `Translation ready from ${PROVIDER_LABELS[state.provider]}.`
        : `Translation failed. ${translationErrorMessage(state.code)}`;

  return (
    <section
      className="android-translation-result"
      data-expanded={expanded ? "true" : "false"}
      aria-labelledby={titleId}
      aria-busy={state.kind === "loading" || state.kind === "streaming"}
      onKeyDown={(event) => {
        if (event.key === "Escape") {
          event.stopPropagation();
          onClose();
        }
      }}
    >
      <div className="android-translation-swipe" aria-hidden="true"
        onPointerDown={(event) => {
          if (!event.isPrimary) return;
          swipeStart.current = { pointerId: event.pointerId, x: event.clientX, y: event.clientY };
          event.currentTarget.setPointerCapture(event.pointerId);
        }}
        onPointerCancel={() => { swipeStart.current = null; }}
        onPointerUp={(event) => {
          const start = swipeStart.current;
          swipeStart.current = null;
          if (start?.pointerId !== event.pointerId) return;
          const distance = event.clientY - start.y;
          if (distance > 42 && distance > Math.abs(event.clientX - start.x)) onClose();
        }}>
        <span className="android-translation-result-handle" />
      </div>
      <p className="sr-only" role="status" aria-atomic="true">{announcement}</p>
      <div className="android-translation-result-head">
        <div>
          <h2 id={titleId} className="android-translation-result-title">German → English</h2>
        </div>
        <div className="android-translation-result-head-actions">
          {(state.kind === "success" || state.kind === "streaming") && state.text ? (
            <button
              type="button"
              className="btn-ghost"
              aria-expanded={expanded}
              aria-controls={bodyId}
              onClick={() => setExpanded((value) => !value)}
            >
              {expanded ? "Collapse" : "Expand"}
            </button>
          ) : null}
          <button type="button" className="btn-ghost" onClick={onClose}>Dismiss</button>
        </div>
      </div>

      <div id={bodyId} className="android-translation-result-body">
        {state.kind === "loading" ? (
          <div className="android-translation-loading">
            <span className="android-translation-spinner" aria-hidden="true" />
            <p>{state.provider ? `Translating with ${PROVIDER_LABELS[state.provider]}…` : "Preparing translation…"}</p>
          </div>
        ) : null}

        {state.kind === "streaming" ? (
          <>
            <p className="android-translation-text" data-streaming="true">{state.text}</p>
            <p className="android-translation-attribution">
              Streaming from {PROVIDER_LABELS[state.provider]}… (provisional until complete)
            </p>
          </>
        ) : null}

        {state.kind === "success" ? (
          <>
            <p className="android-translation-text">{state.text}</p>
            <p className="android-translation-attribution">
              {state.fallback
                ? `Translated by ${PROVIDER_LABELS[state.provider]} after switching providers because the previous allowance was exhausted.`
                : `Translated by ${PROVIDER_LABELS[state.provider]}.`}
            </p>
          </>
        ) : null}

        {state.kind === "error" ? (
          <>
            <p className="android-translation-error">{translationErrorMessage(state.code)}</p>
            {switchedCloudNotice ? (
              <p className="android-translation-notice" role="status">{switchedCloudNotice}</p>
            ) : null}
          </>
        ) : null}
      </div>

      {state.kind === "streaming" ? (
        <div className="android-translation-result-actions">
          <button type="button" className="btn-primary" disabled>Copy</button>
          <p className="android-translation-copy-status" role="status">Waiting for completion…</p>
        </div>
      ) : null}

      {state.kind === "success" ? (
        <div className="android-translation-result-actions">
          <button type="button" className="btn-primary" onClick={() => void copy()}>Copy</button>
          <p className="android-translation-copy-status" role="status">
            {copyState === "copied" ? "Translation copied to the clipboard." : null}
            {copyState === "failed" ? "Could not copy. Select the text and copy it manually." : null}
          </p>
        </div>
      ) : null}

      {state.kind === "error" ? (
        <div className="android-translation-result-actions">
          <button type="button" className="btn-primary" onClick={onRetry}>Retry</button>
          {showCloudSwitchButton && fallbackCloudProvider ? (
            <button
              type="button"
              className="btn-secondary"
              disabled={switchingCloud}
              onClick={() => { void switchToCloud(); }}
            >
              {switchingCloud ? "Switching…" : `Switch to ${PROVIDER_LABELS[fallbackCloudProvider]}`}
            </button>
          ) : null}
        </div>
      ) : null}
    </section>
  );
}
