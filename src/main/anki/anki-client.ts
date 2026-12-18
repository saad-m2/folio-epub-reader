export class AnkiConnectError extends Error {
  readonly unreachable: boolean;
  readonly action: string;

  constructor(message: string, action: string, unreachable = false) {
    super(message);
    this.name = "AnkiConnectError";
    this.action = action;
    this.unreachable = unreachable;
  }
}

export interface AnkiNoteInfo {
  noteId: number;
  modelName: string;
  tags: string[];
  fields: Record<string, { value: string; order: number }>;
  cards?: number[];
}

export interface AnkiCardInfo {
  cardId: number;
  note: number;
  deckName: string;
  queue: number;
  type: number;
  due: number;
}

export interface AnkiModelTemplate {
  Front: string;
  Back: string;
}

export interface AddNoteParams {
  deckName: string;
  modelName: string;
  fields: Record<string, string>;
  tags: string[];
  allowDuplicate?: boolean;
  duplicateScope?: "deck" | "collection";
  duplicateScopeDeckName?: string;
}

export interface AnkiClient {
  version(): Promise<number>;
  isReachable(): Promise<boolean>;
  activeProfile(): Promise<string>;
  deckNames(): Promise<string[]>;
  createDeck(deck: string): Promise<number>;
  modelNames(): Promise<string[]>;
  modelFieldNames(modelName: string): Promise<string[]>;
  modelTemplates(modelName: string): Promise<Record<string, AnkiModelTemplate>>;
  findNotes(query: string): Promise<number[]>;
  notesInfo(notes: number[]): Promise<AnkiNoteInfo[]>;
  findCards(query: string): Promise<number[]>;
  cardsInfo(cards: number[]): Promise<AnkiCardInfo[]>;
  changeDeck(cards: number[], deck: string): Promise<void>;
  addNote(params: AddNoteParams): Promise<number>;
  sync(): Promise<void>;
}

interface AnkiConnectResponse<T> {
  result: T;
  error: string | null;
}

export function escapeAnkiQueryValue(value: string): string {
  return value.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
}

export function validateLoopbackAnkiUrl(rawUrl: string): string {
  let parsed: URL;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new Error("AnkiConnect URL must be a valid http://127.0.0.1:<port> URL");
  }
  if (parsed.protocol !== "http:") {
    throw new Error("AnkiConnect URL must use http:// on loopback");
  }
  if (parsed.hostname !== "127.0.0.1" && parsed.hostname !== "localhost" && parsed.hostname !== "[::1]") {
    throw new Error("AnkiConnect URL must point to localhost or 127.0.0.1");
  }
  if (parsed.username || parsed.password) {
    throw new Error("AnkiConnect URL must not contain credentials");
  }
  return parsed.toString().replace(/\/$/, "");
}

export class AnkiConnectClient implements AnkiClient {
  readonly url: string;
  readonly timeoutMs: number;
  readonly key: string | undefined;

  constructor(url = "http://127.0.0.1:8765", timeoutMs = 8_000, key = process.env.ANKI_CONNECT_KEY) {
    this.url = validateLoopbackAnkiUrl(url);
    this.timeoutMs = timeoutMs;
    this.key = key;
  }

  async invoke<T>(action: string, params?: Record<string, unknown>, version = 6): Promise<T> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), action === "sync" ? 120_000 : this.timeoutMs);

    try {
      const response = await fetch(this.url, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action, version, params, ...(this.key ? { key: this.key } : {}) }),
        redirect: "error",
        signal: controller.signal,
      });

      if (!response.ok) {
        throw new AnkiConnectError(
          `AnkiConnect HTTP ${response.status} for action "${action}"`,
          action,
          response.status >= 500,
        );
      }

      const payload = (await response.json()) as AnkiConnectResponse<T>;
      if (!payload || typeof payload !== "object" || !("result" in payload) || !("error" in payload)) {
        throw new AnkiConnectError("Invalid AnkiConnect response", action);
      }
      if (payload.error) {
        throw new AnkiConnectError(`AnkiConnect error in "${action}": ${payload.error}`, action, false);
      }
      return payload.result;
    } catch (err) {
      if (err instanceof AnkiConnectError) throw err;
      const message = err instanceof Error ? err.message : String(err);
      throw new AnkiConnectError(
        `Cannot reach AnkiConnect at ${this.url} (is Anki Desktop open with AnkiConnect installed?): ${message}`,
        action,
        true,
      );
    } finally {
      clearTimeout(timer);
    }
  }

  async version(): Promise<number> {
    return this.invoke<number>("version");
  }

  async isReachable(): Promise<boolean> {
    try {
      await this.version();
      return true;
    } catch {
      return false;
    }
  }

  async activeProfile(): Promise<string> {
    const name = await this.invoke<string | null>("getActiveProfile");
    if (!name) throw new AnkiConnectError("Open an Anki profile to continue", "getActiveProfile", true);
    return name;
  }

  async deckNames(): Promise<string[]> {
    return this.invoke<string[]>("deckNames");
  }

  async createDeck(deck: string): Promise<number> {
    return this.invoke<number>("createDeck", { deck });
  }

  async modelNames(): Promise<string[]> {
    return this.invoke<string[]>("modelNames");
  }

  async modelFieldNames(modelName: string): Promise<string[]> {
    return this.invoke<string[]>("modelFieldNames", { modelName });
  }

  async modelTemplates(modelName: string): Promise<Record<string, AnkiModelTemplate>> {
    return this.invoke<Record<string, AnkiModelTemplate>>("modelTemplates", { modelName });
  }

  async findNotes(query: string): Promise<number[]> {
    return this.invoke<number[]>("findNotes", { query });
  }

  async notesInfo(notes: number[]): Promise<AnkiNoteInfo[]> {
    if (notes.length === 0) return [];
    return this.invoke<AnkiNoteInfo[]>("notesInfo", { notes });
  }

  async findCards(query: string): Promise<number[]> {
    return this.invoke<number[]>("findCards", { query });
  }

  async cardsInfo(cards: number[]): Promise<AnkiCardInfo[]> {
    if (cards.length === 0) return [];
    return this.invoke<AnkiCardInfo[]>("cardsInfo", { cards });
  }

  async changeDeck(cards: number[], deck: string): Promise<void> {
    await this.invoke("changeDeck", { cards, deck });
  }

  async addNote(params: AddNoteParams): Promise<number> {
    const options: Record<string, unknown> = {
      allowDuplicate: Boolean(params.allowDuplicate),
    };
    if (params.duplicateScope) {
      options.duplicateScope = params.duplicateScope;
    }
    if (params.duplicateScopeDeckName) {
      options.duplicateScopeOptions = {
        deckName: params.duplicateScopeDeckName,
        checkChildren: true,
        checkAllModels: false,
      };
    }

    const noteId = await this.invoke<number | null>("addNote", {
      note: {
        deckName: params.deckName,
        modelName: params.modelName,
        fields: params.fields,
        tags: params.tags,
        options,
      },
    });

    if (noteId === null || noteId === undefined) {
      throw new AnkiConnectError(
        `AnkiConnect returned null noteId when adding note to "${params.deckName}"`,
        "addNote",
        false,
      );
    }
    return noteId;
  }

  async sync(): Promise<void> {
    await this.invoke("sync");
  }
}
