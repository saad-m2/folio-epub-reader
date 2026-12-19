import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { randomUUID } from "node:crypto";
import { afterEach, describe, expect, it } from "vitest";
import { AnkiConnectError, validateLoopbackAnkiUrl, type AddNoteParams, type AnkiCardInfo, type AnkiClient, type AnkiNoteInfo } from "../src/main/anki/anki-client";
import { parseCodexRunMetadata, readCachedCodexModels, type CodexRunner } from "../src/main/anki/codex-runner";
import { AnkiService, AnkiServiceError } from "../src/main/anki/anki-service";

class FakeAnkiClient implements AnkiClient {
  reachable = true;
  profile = "Main";
  decks = new Set<string>(["German"]);
  models = new Map<string, string[]>([["Basic", ["Front", "Back"]]]);
  notes: AnkiNoteInfo[] = [
    {
      noteId: 101,
      modelName: "Basic",
      tags: [],
      fields: {
        Front: { value: "der Tisch", order: 0 },
        Back: { value: "the table; pl. die Tische", order: 1 },
      },
    },
  ];
  cards: AnkiCardInfo[] = [];
  nextNoteId = 200;
  nextCardId = 500;
  syncCount = 0;
  redirectNewCardsToParent = false;

  private ensureReachable(action: string): void {
    if (!this.reachable) {
      throw new AnkiConnectError("Cannot reach AnkiConnect", action, true);
    }
  }

  async version(): Promise<number> {
    this.ensureReachable("version");
    return 6;
  }
  async isReachable(): Promise<boolean> {
    return this.reachable;
  }
  async activeProfile(): Promise<string> {
    this.ensureReachable("getActiveProfile");
    return this.profile;
  }
  async deckNames(): Promise<string[]> {
    this.ensureReachable("deckNames");
    return [...this.decks];
  }
  async createDeck(deck: string): Promise<number> {
    this.ensureReachable("createDeck");
    this.decks.add(deck);
    return 1;
  }
  async modelNames(): Promise<string[]> {
    this.ensureReachable("modelNames");
    return [...this.models.keys()];
  }
  async modelFieldNames(modelName: string): Promise<string[]> {
    this.ensureReachable("modelFieldNames");
    return this.models.get(modelName) ?? [];
  }
  async modelTemplates(): Promise<Record<string, { Front: string; Back: string }>> {
    this.ensureReachable("modelTemplates");
    return { Card1: { Front: "{{Front}}", Back: "{{Back}}" } };
  }
  async findNotes(query: string): Promise<number[]> {
    this.ensureReachable("findNotes");
    if (query.startsWith("tag:")) {
      const tag = query.slice(4);
      return this.notes.filter((n) => n.tags.includes(tag)).map((n) => n.noteId);
    }
    return this.notes.map((n) => n.noteId);
  }
  async notesInfo(ids: number[]): Promise<AnkiNoteInfo[]> {
    this.ensureReachable("notesInfo");
    return this.notes.filter((n) => ids.includes(n.noteId));
  }
  async findCards(query: string): Promise<number[]> {
    this.ensureReachable("findCards");
    if (query.startsWith("nid:")) {
      const nid = Number(query.slice(4));
      return this.cards.filter((c) => c.note === nid).map((c) => c.cardId);
    }
    return this.cards.map((c) => c.cardId);
  }
  async cardsInfo(ids: number[]): Promise<AnkiCardInfo[]> {
    this.ensureReachable("cardsInfo");
    return this.cards.filter((c) => ids.includes(c.cardId));
  }
  async changeDeck(cardIds: number[], deck: string): Promise<void> {
    this.ensureReachable("changeDeck");
    for (const card of this.cards) {
      if (cardIds.includes(card.cardId)) card.deckName = deck;
    }
  }
  async addNote(params: AddNoteParams): Promise<number> {
    this.ensureReachable("addNote");
    const noteId = this.nextNoteId++;
    const fields = Object.fromEntries(
      Object.entries(params.fields).map(([k, v], order) => [k, { value: v, order }]),
    );
    this.notes.push({ noteId, modelName: params.modelName, tags: [...params.tags], fields });
    this.cards.push({
      cardId: this.nextCardId++,
      note: noteId,
      deckName: this.redirectNewCardsToParent ? "German" : params.deckName,
      queue: 0,
      type: 0,
      due: 1,
    });
    return noteId;
  }
  async sync(): Promise<void> {
    this.ensureReachable("sync");
    this.syncCount += 1;
  }
}

class FakeCodexRunner implements CodexRunner {
  calls: string[] = [];
  nextCard: { lemma: string; fields: Record<string, string>; tags: string[] } = {
    lemma: "Vorschlag",
    fields: {
      Front: "der Vorschlag",
      Back: "suggestion; pl. die Vorschläge<br>Haben Sie weitere Vorschläge?",
    },
    tags: ["noun"],
  };
  failNext = false;

  async checkAvailable() {
    return { available: true, version: "codex-cli 0.99.0" };
  }
  async runStructured<T>(options: { prompt: string; schemaPath: string }): Promise<T> {
    this.calls.push(options.prompt);
    if (this.failNext) {
      this.failNext = false;
      throw new Error("Simulated Codex failure");
    }
    const schema = JSON.parse(fs.readFileSync(options.schemaPath, "utf8")) as { properties: Record<string, unknown> };
    if ("guide" in schema.properties) {
      return {
        keyField: "Front",
        guide: "Put German headword with article on Front and English translation with plural on Back.",
      } as T;
    }
    return this.nextCard as T;
  }
}

const tempDirs: string[] = [];
const services: AnkiService[] = [];

function makeTempDir(): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "leaf-anki-test-"));
  tempDirs.push(dir);
  return dir;
}

afterEach(async () => {
  while (services.length) {
    await services.pop()!.dispose();
  }
  while (tempDirs.length) {
    fs.rmSync(tempDirs.pop()!, { recursive: true, force: true });
  }
});

describe("Embedded Auto-Anki service", () => {
  it("enforces loopback-only AnkiConnect URLs", () => {
    expect(validateLoopbackAnkiUrl("http://127.0.0.1:8765/")).toBe("http://127.0.0.1:8765");
    expect(validateLoopbackAnkiUrl("http://localhost:8765")).toBe("http://localhost:8765");
    expect(() => validateLoopbackAnkiUrl("https://example.com")).toThrow();
    expect(() => validateLoopbackAnkiUrl("http://192.168.1.5:8765")).toThrow();
    expect(() => validateLoopbackAnkiUrl("http://user:pass@127.0.0.1:8765")).toThrow();
  });

  it("onboards a deck, generates a card, fixes template redirects into 00_Added, and syncs", async () => {
    const anki = new FakeAnkiClient();
    anki.redirectNewCardsToParent = true;
    const codex = new FakeCodexRunner();
    const service = new AnkiService({
      dataDir: makeTempDir(),
      createAnkiClient: () => anki,
      createCodexRunner: () => codex,
      startWorker: false,
    });
    services.push(service);

    const health = await service.checkHealth();
    expect(health.codex.available).toBe(true);
    expect(health.anki.reachable).toBe(true);
    expect(health.anki.decks).toEqual(["German"]);

    const profile = await service.onboardDeck({
      deckName: "German",
      instructions: "Include article and plural.",
      samples: true,
    });
    expect(profile.id).toBe("german");
    expect(profile.targetDeckName).toBe("German::00_Added");

    const requestId = randomUUID();
    const submitted = service.submitWord({
      word: "Vorschläge",
      context: "Haben Sie weitere Vorschläge?",
      source: "Leaf Desktop",
      requestId,
    });
    expect(submitted.status).toBe("queued");

    // Idempotent resubmission returns the exact same job.
    const same = service.submitWord({
      word: "Vorschläge",
      context: "Haben Sie weitere Vorschläge?",
      source: "Leaf Desktop",
      requestId,
    });
    expect(same.id).toBe(submitted.id);

    // Different word with same requestId is rejected.
    expect(() =>
      service.submitWord({ word: "anders", source: "Leaf Desktop", requestId }),
    ).toThrow(AnkiServiceError);

    const processed = await service.step();
    expect(processed?.status).toBe("completed");
    expect(processed?.ankiNoteId).toBe(200);
    expect(processed?.placementChecked).toBe(true);
    expect(anki.decks.has("German::00_Added")).toBe(true);
    expect(anki.cards[0].deckName).toBe("German::00_Added");
    expect(anki.syncCount).toBe(1);
  });

  it("detects duplicates, schedules retries when Anki is offline, and supports manual retry after Codex errors", async () => {
    const anki = new FakeAnkiClient();
    const codex = new FakeCodexRunner();
    const service = new AnkiService({
      dataDir: makeTempDir(),
      createAnkiClient: () => anki,
      createCodexRunner: () => codex,
      startWorker: false,
    });
    services.push(service);

    await service.onboardDeck({ deckName: "German" });

    // Duplicate against existing "der Tisch" note
    codex.nextCard = {
      lemma: "Tisch",
      fields: { Front: "der Tisch", Back: "the table" },
      tags: ["noun"],
    };
    service.submitWord({ word: "Tisch" });
    const dup = await service.step();
    expect(dup?.status).toBe("duplicate");
    expect(dup?.ankiNoteId).toBe(101);

    // Failed Codex generation can be retried cleanly
    codex.failNext = true;
    codex.nextCard = {
      lemma: "Fenster",
      fields: { Front: "das Fenster", Back: "the window" },
      tags: ["noun"],
    };
    const job = service.submitWord({ word: "Fenster" });
    const failed = await service.step();
    expect(failed?.status).toBe("failed");
    expect(failed?.error).toContain("Simulated Codex failure");

    // Retry while Anki is temporarily unreachable keeps generated card and schedules retryAt
    anki.reachable = false;
    service.retryJob(job.id);
    const waiting = await service.step();
    expect(waiting?.status).toBe("ready_for_anki");
    expect(waiting?.generated?.lemma).toBe("Fenster");
    expect(waiting?.retryAt).toBeGreaterThan(Date.now());
  });

  it("persists codexModel and codexReasoningEffort, parses run metadata, and reads cached Codex models", async () => {
    const dir = makeTempDir();
    const anki = new FakeAnkiClient();
    const observedConfigs: Array<{ model: string | null; reasoning: string | null }> = [];
    const codex: CodexRunner = {
      async checkAvailable() {
        return { available: true, version: "codex-cli 0.179.0" };
      },
      async runStructured<T>(options: { prompt: string; onMetadata?: (meta: { model?: string; reasoningEffort?: string }) => void }): Promise<T> {
        options.onMetadata?.({ model: "gpt-6.3-astra", reasoningEffort: "high" });
        if (options.prompt.includes("Write a reusable Markdown guide")) {
          return { keyField: "Front", guide: "# German guide" } as T;
        }
        return {
          lemma: "spät dran sein",
          fields: { Front: "spät dran sein", Back: "to be running late" },
          tags: ["phrase"],
        } as T;
      },
    };
    const service = new AnkiService({
      dataDir: dir,
      createAnkiClient: () => anki,
      createCodexRunner: (cfg) => {
        observedConfigs.push({ model: cfg.codexModel, reasoning: cfg.codexReasoningEffort });
        return codex;
      },
      startWorker: false,
    });
    services.push(service);

    const updated = service.updateSettings({
      codexModel: "gpt-6.3-astra",
      codexReasoningEffort: "high",
    });
    expect(updated.config.codexModel).toBe("gpt-6.3-astra");
    expect(updated.config.codexReasoningEffort).toBe("high");

    await service.onboardDeck({ deckName: "German" });
    service.submitWord({ word: "spät dran sein", context: "running late" });
    const done = await service.step();
    expect(done?.status).toBe("completed");
    expect(done?.generated?.usedModel).toBe("gpt-6.3-astra");
    expect(done?.generated?.usedReasoningEffort).toBe("high");
    expect(observedConfigs.at(-1)).toEqual({ model: "gpt-6.3-astra", reasoning: "high" });

    // Metadata parser extracts model and reasoning effort from Codex CLI stderr
    expect(parseCodexRunMetadata("OpenAI Codex\nmodel: gpt-6.3-astra\nreasoning effort: high\n")).toEqual({
      model: "gpt-6.3-astra",
      reasoningEffort: "high",
    });

    // Cached models parser reads list-visible slugs and reasoning levels
    const fakeCache = path.join(dir, "models_cache.json");
    fs.writeFileSync(
      fakeCache,
      JSON.stringify({
        models: [
          {
            slug: "gpt-6.3-astra",
            display_name: "GPT-6.3-Astra",
            visibility: "list",
            default_reasoning_level: "low",
            supported_reasoning_levels: [{ effort: "low" }, { effort: "high" }],
          },
          {
            slug: "hidden-internal",
            visibility: "hide",
          },
        ],
      }),
      "utf8",
    );
    expect(readCachedCodexModels(fakeCache)).toEqual([
      {
        slug: "gpt-6.3-astra",
        displayName: "GPT-6.3-Astra",
        defaultReasoningLevel: "low",
        supportedReasoningLevels: ["low", "high"],
      },
    ]);
  });
});
