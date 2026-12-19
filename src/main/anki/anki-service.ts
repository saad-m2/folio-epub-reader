import type {
  AnkiCardJob,
  AnkiDeckProfileSummary,
  AnkiHealthView,
  AnkiSettingsConfig,
  AnkiStatusView,
  OnboardAnkiDeckInput,
  SubmitAnkiWordInput,
  UpdateAnkiSettingsInput,
} from "../../shared/anki";
import { AnkiConnectClient, AnkiConnectError, validateLoopbackAnkiUrl, type AnkiClient } from "./anki-client";
import { CodexCliRunner, type CodexRunner } from "./codex-runner";
import {
  assertProfileId,
  ensureAnkiDirs,
  generateAnkiCard,
  listDeckProfiles,
  loadAnkiConfig,
  loadDeckProfile,
  normalizeCardInput,
  onboardAnkiDeck,
  resolveAnkiPaths,
  updateAnkiConfig,
  type AnkiWorkspacePaths,
} from "./deck-store";
import { deliverAnkiCard, ensureAnkiPlacement } from "./delivery";
import { AnkiJobQueue } from "./job-queue";

export type AnkiServiceErrorCode =
  | "NO_ACTIVE_DECK"
  | "UNKNOWN_PROFILE"
  | "IDEMPOTENCY_CONFLICT"
  | "ONBOARDING_BUSY"
  | "JOB_NOT_FOUND"
  | "RETRY_NOT_ALLOWED"
  | "ANKI_UNREACHABLE"
  | "CODEX_UNAVAILABLE"
  | "INVALID_REQUEST"
  | "SERVICE_ERROR";

export class AnkiServiceError extends Error {
  constructor(
    readonly code: AnkiServiceErrorCode,
    message: string,
  ) {
    super(message);
    this.name = "AnkiServiceError";
  }
}

export interface AnkiServiceOptions {
  dataDir?: string;
  createAnkiClient?: (config: AnkiSettingsConfig) => AnkiClient;
  createCodexRunner?: (config: AnkiSettingsConfig, paths: AnkiWorkspacePaths) => CodexRunner;
  startWorker?: boolean;
}

const UUID_LOWER_REGEX = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;

export class AnkiService {
  readonly paths: AnkiWorkspacePaths;
  private readonly queue: AnkiJobQueue;
  private readonly createAnkiClient: (config: AnkiSettingsConfig) => AnkiClient;
  private readonly createCodexRunner: (config: AnkiSettingsConfig, paths: AnkiWorkspacePaths) => CodexRunner;
  private workerController: AbortController | undefined;
  private workerPromise: Promise<void> | undefined;
  private wakeResolver: (() => void) | undefined;
  private onboarding = false;
  private disposed = false;

  constructor(options: AnkiServiceOptions = {}) {
    this.paths = resolveAnkiPaths(options.dataDir);
    ensureAnkiDirs(this.paths);
    this.queue = new AnkiJobQueue(this.paths.dbPath);
    this.createAnkiClient = options.createAnkiClient
      ?? ((config) => new AnkiConnectClient(config.ankiConnectUrl));
    this.createCodexRunner = options.createCodexRunner
      ?? ((config, paths) =>
        new CodexCliRunner({
          command: config.codexCommand,
          sandboxDir: paths.sandboxDir,
          tmpDir: paths.tmpDir,
          defaultModel: config.codexModel,
          defaultReasoningEffort: config.codexReasoningEffort,
          defaultTimeoutMs: config.codexTimeoutMs,
        }));
    if (options.startWorker !== false) {
      this.startWorker();
    }
  }

  private getConfig(): AnkiSettingsConfig {
    return loadAnkiConfig(this.paths);
  }

  private ankiClient(): AnkiClient {
    return this.createAnkiClient(this.getConfig());
  }

  private codexRunner(): CodexRunner {
    return this.createCodexRunner(this.getConfig(), this.paths);
  }

  startWorker(): void {
    if (this.disposed || this.workerController) return;
    const controller = new AbortController();
    this.workerController = controller;
    this.workerPromise = this.runWorkerLoop(controller.signal).finally(() => {
      if (this.workerController === controller) {
        this.workerController = undefined;
      }
    });
  }

  private wakeWorker(): void {
    const resolve = this.wakeResolver;
    this.wakeResolver = undefined;
    resolve?.();
  }

  private waitForNextPoll(ms: number, signal: AbortSignal): Promise<void> {
    if (signal.aborted) return Promise.resolve();
    return new Promise((resolve) => {
      let settled = false;
      const done = () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        signal.removeEventListener("abort", done);
        if (this.wakeResolver === done) this.wakeResolver = undefined;
        resolve();
      };
      this.wakeResolver = done;
      const timer = setTimeout(done, ms);
      signal.addEventListener("abort", done, { once: true });
    });
  }

  private async runWorkerLoop(signal: AbortSignal): Promise<void> {
    while (!signal.aborted && !this.disposed) {
      let processed: AnkiCardJob | undefined;
      try {
        processed = await this.step();
      } catch {
        // Keep the worker alive on unexpected transient errors.
      }
      if (!processed && !signal.aborted && !this.disposed) {
        const pollMs = Math.max(500, this.getConfig().workerPollIntervalMs);
        await this.waitForNextPoll(pollMs, signal);
      }
    }
  }

  getStatus(jobLimit = 30): AnkiStatusView {
    const config = this.getConfig();
    const profiles = listDeckProfiles(this.paths);
    const activeDeckId = config.activeDeckId && profiles.some((p) => p.id === config.activeDeckId)
      ? config.activeDeckId
      : profiles[0]?.id ?? null;
    if (activeDeckId !== config.activeDeckId && activeDeckId !== null) {
      updateAnkiConfig(this.paths, { activeDeckId });
    }
    return {
      config: { ...config, activeDeckId },
      activeDeckId,
      profiles,
      jobs: this.queue.list(jobLimit),
      workerRunning: Boolean(this.workerController && !this.workerController.signal.aborted),
    };
  }

  async checkHealth(): Promise<AnkiHealthView> {
    const codex = await this.codexRunner().checkAvailable();
    const anki = this.ankiClient();
    try {
      const version = await anki.version();
      let activeProfile: string | undefined;
      try {
        activeProfile = await anki.activeProfile();
      } catch {
        // Anki may be at the profile chooser.
      }
      const decks = await anki.deckNames();
      return {
        codex,
        anki: {
          reachable: true,
          version,
          ...(activeProfile ? { activeProfile } : {}),
          decks: decks.sort((a, b) => a.localeCompare(b)),
        },
      };
    } catch (error) {
      return {
        codex,
        anki: {
          reachable: false,
          decks: [],
          error: error instanceof Error ? error.message : String(error),
        },
      };
    }
  }

  async listDecks(): Promise<string[]> {
    try {
      const decks = await this.ankiClient().deckNames();
      return decks.sort((a, b) => a.localeCompare(b));
    } catch (error) {
      throw new AnkiServiceError(
        "ANKI_UNREACHABLE",
        error instanceof Error ? error.message : "Cannot reach AnkiConnect",
      );
    }
  }

  async onboardDeck(input: OnboardAnkiDeckInput): Promise<AnkiDeckProfileSummary> {
    if (this.onboarding) {
      throw new AnkiServiceError("ONBOARDING_BUSY", "A deck is already being set up. Wait for it to finish.");
    }
    this.onboarding = true;
    try {
      const loaded = await onboardAnkiDeck(this.paths, this.ankiClient(), this.codexRunner(), input);
      return loaded.profile;
    } catch (error) {
      if (error instanceof AnkiServiceError) throw error;
      if (error instanceof AnkiConnectError && error.unreachable) {
        throw new AnkiServiceError("ANKI_UNREACHABLE", error.message);
      }
      throw new AnkiServiceError(
        "SERVICE_ERROR",
        error instanceof Error ? error.message : "Could not set up the Anki deck.",
      );
    } finally {
      this.onboarding = false;
    }
  }

  updateSettings(patch: UpdateAnkiSettingsInput): AnkiStatusView {
    const nextPatch: Partial<AnkiSettingsConfig> = {};
    if (patch.ankiConnectUrl !== undefined) {
      try {
        nextPatch.ankiConnectUrl = validateLoopbackAnkiUrl(patch.ankiConnectUrl);
      } catch (error) {
        throw new AnkiServiceError(
          "INVALID_REQUEST",
          error instanceof Error ? error.message : "Invalid AnkiConnect URL",
        );
      }
    }
    if (patch.codexCommand !== undefined) {
      const trimmed = patch.codexCommand.trim();
      if (!trimmed) throw new AnkiServiceError("INVALID_REQUEST", "Codex command cannot be empty");
      nextPatch.codexCommand = trimmed;
    }
    if (patch.codexModel !== undefined) {
      nextPatch.codexModel = patch.codexModel ? patch.codexModel.trim() : null;
    }
    if (patch.codexReasoningEffort !== undefined) {
      nextPatch.codexReasoningEffort = patch.codexReasoningEffort ? patch.codexReasoningEffort.trim() : null;
    }
    if (patch.autoSync !== undefined) {
      nextPatch.autoSync = patch.autoSync;
    }
    if (patch.activeDeckId !== undefined) {
      if (patch.activeDeckId === null) {
        nextPatch.activeDeckId = null;
      } else {
        const validId = assertProfileId(patch.activeDeckId);
        try {
          loadDeckProfile(this.paths, validId);
        } catch {
          throw new AnkiServiceError("UNKNOWN_PROFILE", `Unknown deck profile: ${validId}`);
        }
        nextPatch.activeDeckId = validId;
      }
    }
    updateAnkiConfig(this.paths, nextPatch);
    return this.getStatus();
  }

  submitWord(raw: SubmitAnkiWordInput): AnkiCardJob {
    const data = normalizeCardInput(raw);
    const requestId = raw.requestId?.toLowerCase();
    if (requestId !== undefined) {
      if (!UUID_LOWER_REGEX.test(requestId)) {
        throw new AnkiServiceError("INVALID_REQUEST", "Request ID must be a lowercase UUID");
      }
      const existing = this.queue.get(requestId);
      if (existing) {
        if (
          data.word !== existing.word
          || (data.deckId && data.deckId !== existing.deckId)
          || data.context !== existing.context
          || data.notes !== existing.notes
          || data.allowDuplicate !== existing.allowDuplicate
          || data.source !== existing.source
          || JSON.stringify(data.tags) !== JSON.stringify(existing.tags)
        ) {
          throw new AnkiServiceError("IDEMPOTENCY_CONFLICT", "Request ID already used for a different word");
        }
        return existing;
      }
    }

    const config = this.getConfig();
    const deckId = data.deckId ?? config.activeDeckId;
    if (!deckId) {
      throw new AnkiServiceError("NO_ACTIVE_DECK", "Set up or select an Anki deck in Settings first.");
    }
    let loaded;
    try {
      loaded = loadDeckProfile(this.paths, deckId);
    } catch {
      throw new AnkiServiceError("UNKNOWN_PROFILE", `Unknown deck profile: ${deckId}`);
    }
    const job = this.queue.enqueue(data, deckId, loaded.profile.targetDeckName, requestId, loaded.profile.ankiProfile);
    this.wakeWorker();
    return job;
  }

  listJobs(limit = 30): AnkiCardJob[] {
    return this.queue.list(limit);
  }

  getJob(id: string): AnkiCardJob | undefined {
    return this.queue.get(id);
  }

  retryJob(id: string, regenerate = false): AnkiCardJob {
    const existing = this.queue.get(id);
    if (!existing) {
      throw new AnkiServiceError("JOB_NOT_FOUND", "Anki job not found.");
    }
    if (existing.status !== "failed") {
      throw new AnkiServiceError("RETRY_NOT_ALLOWED", "Only failed Anki jobs can be retried.");
    }
    const retried = this.queue.retry(id, regenerate);
    this.wakeWorker();
    return retried;
  }

  private async checkCollection(anki: AnkiClient, job: AnkiCardJob): Promise<void> {
    if (job.ankiProfile && (await anki.activeProfile()) !== job.ankiProfile) {
      throw new AnkiConnectError("Switch Anki to profile " + job.ankiProfile, "getActiveProfile", true);
    }
  }

  async step(): Promise<AnkiCardJob | undefined> {
    const config = this.getConfig();
    const job = this.queue.claim();
    if (!job) return undefined;

    const anki = this.ankiClient();
    const codex = this.codexRunner();
    const heartbeat = setInterval(() => {
      try {
        this.queue.renew(job.id);
      } catch {
        // Ignore if closing.
      }
    }, 15_000);

    try {
      if (!job.ankiNoteId) {
        const deck = loadDeckProfile(this.paths, job.deckId);
        if (deck.profile.targetDeckName !== job.targetDeckName) {
          throw new Error("Queued destination has changed");
        }
        if (!job.generated) {
          job.status = "generating";
          this.queue.save(job);
          job.generated = await generateAnkiCard(codex, deck, {
            word: job.word,
            context: job.context,
            notes: job.notes,
            source: job.source,
            deckId: job.deckId,
            tags: job.tags,
            allowDuplicate: job.allowDuplicate,
          });
        }
        job.status = "ready_for_anki";
        this.queue.save(job);
        await this.checkCollection(anki, job);
        const result = await deliverAnkiCard(anki, deck.profile, job);
        job.ankiNoteId = result.noteId;
        if (result.duplicate) job.status = "duplicate";
      }
      if (job.status !== "duplicate") {
        if (!job.placementChecked) {
          job.status = "placing";
          this.queue.save(job);
          await this.checkCollection(anki, job);
          await ensureAnkiPlacement(anki, job.ankiNoteId!, job.targetDeckName!);
          job.placementChecked = true;
        }
        if (config.autoSync) {
          job.status = "syncing";
          this.queue.save(job);
          await this.checkCollection(anki, job);
          await anki.sync();
        }
        job.status = "completed";
      }
    } catch (err) {
      job.error = (err instanceof Error ? err.message : String(err)).slice(0, 1_000);
      if (err instanceof AnkiConnectError && err.unreachable) {
        job.retryAt = Date.now() + config.ankiRetryIntervalMs;
      } else {
        job.status = "failed";
      }
    } finally {
      clearInterval(heartbeat);
      try {
        this.queue.save(job, true);
      } catch {
        // Ignore lease loss during shutdown.
      }
    }
    return job;
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    this.workerController?.abort();
    this.wakeWorker();
    if (this.workerPromise) {
      await Promise.race([this.workerPromise, new Promise((resolve) => setTimeout(resolve, 2_000))]);
    }
    this.queue.close();
  }
}
