import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  ALPN_PAIR,
  ALPN_RPC,
  encodeFramedJson,
  parsePairingTicket,
  PEER_LIMITS,
  PEER_PROTOCOL_VERSION,
  readFramedJsonFromStream,
} from "../src/shared/peer-protocol";
import { LibraryRepository } from "../src/main/library";
import { PeerIdentityManager } from "../src/main/peer-identity";
import { computeInitiatorProof } from "../src/main/peer-crypto";
import {
  isPeerDisabledByQualificationEnv,
  PeerCompanionHost,
  type IrohBiStreamLike,
  type IrohConnectionLike,
  type IrohEndpointLike,
  type IrohIncomingLike,
} from "../src/main/peer-companion";
import { LocalTranslationGateway, TRANSLATION_MODEL } from "../src/main/translation";
import { TranslationStore } from "../src/main/translation-store";
import { TranslationCoordinator } from "../src/main/translation-coordinator";
import { createCloudAdapters } from "../src/main/cloud-adapters";

const SENTINEL_SELECTION = "SENTINEL_GERMAN_SELECTION_9941";
const SENTINEL_OUTPUT = "SENTINEL_ENGLISH_OUTPUT_8821";
const SENTINEL_API_KEY = "SENTINEL_CLOUD_API_KEY_7731";

class MemoryPipe {
  private buffer: number[] = [];
  private closed = false;
  private waiters: Array<() => void> = [];
  private stopWaiters: Array<(code: number | null) => void> = [];
  private stopCode: number | null = null;

  write(bytes: number[]): void {
    this.buffer.push(...bytes);
    this.waiters.splice(0).forEach((w) => w());
  }
  finish(): void {
    this.closed = true;
    this.waiters.splice(0).forEach((w) => w());
  }
  stop(code: number): void {
    this.stopCode = code;
    this.closed = true;
    this.waiters.splice(0).forEach((w) => w());
    this.stopWaiters.splice(0).forEach((w) => w(code));
  }
  stopped(): Promise<number | null> {
    if (this.stopCode !== null) return Promise.resolve(this.stopCode);
    return new Promise((resolve) => this.stopWaiters.push(resolve));
  }
  async readExact(size: number): Promise<number[]> {
    while (this.buffer.length < size) {
      if (this.closed) throw new Error("EOF");
      await new Promise<void>((resolve) => this.waiters.push(resolve));
    }
    return this.buffer.splice(0, size);
  }
}

function makeBiPair(): { client: IrohBiStreamLike; server: IrohBiStreamLike } {
  const c2s = new MemoryPipe();
  const s2c = new MemoryPipe();
  return {
    client: {
      send: {
        writeAll: async (b) => c2s.write(b),
        finish: async () => c2s.finish(),
        reset: async (code) => c2s.stop(Number(code)),
        stopped: () => c2s.stopped(),
      },
      recv: {
        readExact: (n) => s2c.readExact(n),
        stop: async (code) => s2c.stop(Number(code)),
      },
    },
    server: {
      send: {
        writeAll: async (b) => s2c.write(b),
        finish: async () => s2c.finish(),
        reset: async (code) => s2c.stop(Number(code)),
        stopped: () => s2c.stopped(),
      },
      recv: {
        readExact: (n) => c2s.readExact(n),
        stop: async (code) => c2s.stop(Number(code)),
      },
    },
  };
}

class FakeEndpoint implements IrohEndpointLike {
  private closedFlag = false;
  private incomingQueue: IrohIncomingLike[] = [];
  private incomingWaiters: Array<(val: IrohIncomingLike | null) => void> = [];
  constructor(private readonly endpointId: string) {}
  id() { return { toString: () => this.endpointId }; }
  addr() { return { relayUrl: () => "https://use1-1.relay.n0.iroh.link./" }; }
  async online() {}
  isClosed() { return this.closedFlag; }

  pushIncoming(alpn: string, remoteEndpointId: string): { openClientBi: () => IrohBiStreamLike } {
    const streamQueue: IrohBiStreamLike[] = [];
    const streamWaiters: Array<(bi: IrohBiStreamLike) => void> = [];
    const conn: IrohConnectionLike = {
      alpn: () => Array.from(Buffer.from(alpn, "utf8")),
      remoteId: () => ({ toString: () => remoteEndpointId }),
      acceptBi: () => {
        const next = streamQueue.shift();
        if (next) return Promise.resolve(next);
        return new Promise<IrohBiStreamLike>((resolve) => streamWaiters.push(resolve));
      },
      openBi: () => Promise.reject(new Error("server does not openBi in this test")),
      close: () => {},
      closed: () => Promise.resolve("closed"),
    };
    const incoming: IrohIncomingLike = {
      accept: async () => ({
        alpn: async () => Array.from(Buffer.from(alpn, "utf8")),
        connect: async () => conn,
      }),
    };
    const waiter = this.incomingWaiters.shift();
    if (waiter) waiter(incoming);
    else this.incomingQueue.push(incoming);
    return {
      openClientBi: () => {
        const pair = makeBiPair();
        const w = streamWaiters.shift();
        if (w) w(pair.server);
        else streamQueue.push(pair.server);
        return pair.client;
      },
    };
  }

  async acceptNext(): Promise<IrohIncomingLike | null> {
    if (this.closedFlag) return null;
    const next = this.incomingQueue.shift();
    if (next) return next;
    return new Promise((resolve) => this.incomingWaiters.push(resolve));
  }
  async close(): Promise<void> {
    this.closedFlag = true;
    this.incomingWaiters.splice(0).forEach((w) => w(null));
  }
}

function xorCipher(input: Buffer): Buffer {
  const out = Buffer.alloc(input.length);
  for (let i = 0; i < input.length; i += 1) out[i] = input[i] ^ 0xa5;
  return out;
}

describe("E08 synthetic sentinel privacy audit and qualification env isolation", () => {
  const tempDirs: string[] = [];

  afterEach(() => {
    vi.restoreAllMocks();
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it("never persists or logs selection text, translation output, plaintext cloud credentials, or pairing secrets", async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "leaf-e08-sentinel-"));
    tempDirs.push(dir);
    const dbPath = path.join(dir, "library.sqlite");

    const consoleLines: string[] = [];
    for (const method of ["log", "info", "warn", "error", "debug"] as const) {
      vi.spyOn(console, method).mockImplementation((...args: unknown[]) => {
        consoleLines.push(args.map((a) => String(a)).join(" "));
      });
    }

    const repo = new LibraryRepository(dbPath);
    const encryption = {
      isEncryptionAvailable: () => true,
      encryptString: (v: string) => xorCipher(Buffer.from(v, "utf8")),
      decryptString: (b: Buffer) => xorCipher(b).toString("utf8"),
    };
    const identityManager = new PeerIdentityManager(repo, encryption);
    const store = new TranslationStore(repo, encryption);
    let host: PeerCompanionHost | undefined;
    try {
      store.saveConfiguration({ provider: "deepl", apiKey: SENTINEL_API_KEY });

    let loaded = false;
    const ollamaFetcher = vi.fn(async (url: string | URL | Request, init?: RequestInit) => {
      const target = String(url);
      if (target.endsWith("/api/tags")) {
        return new Response(JSON.stringify({ models: [{ name: TRANSLATION_MODEL }] }), { status: 200 });
      }
      if (target.endsWith("/api/ps")) {
        return new Response(
          JSON.stringify({
            models: loaded
              ? [{ name: TRANSLATION_MODEL, expires_at: new Date(Date.now() + 25 * 60_000).toISOString() }]
              : [],
          }),
          { status: 200 },
        );
      }
      if (target.endsWith("/api/generate")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { prompt?: string; stream?: boolean; keep_alive?: unknown };
        if (body.keep_alive === 0) {
          loaded = false;
          return new Response(JSON.stringify({ done: true }), { status: 200 });
        }
        if (!body.prompt) {
          loaded = true;
          return new Response(JSON.stringify({ done: true }), { status: 200 });
        }
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            const enc = new TextEncoder();
            controller.enqueue(enc.encode(`${JSON.stringify({ response: `${SENTINEL_OUTPUT} `, done: false })}\n`));
            controller.enqueue(enc.encode(`${JSON.stringify({ response: "done.", done: true, load_duration: 500 })}\n`));
            controller.close();
          },
        });
        return new Response(stream, { status: 200, headers: { "Content-Type": "application/x-ndjson" } });
      }
      return new Response("not found", { status: 404 });
    }) as unknown as typeof fetch;

    const gateway = new LocalTranslationGateway({ fetcher: ollamaFetcher });
    const coordinator = new TranslationCoordinator(store, createCloudAdapters(), gateway);

    const DESKTOP_ID = "a".repeat(64);
    const ANDROID_ID = "b".repeat(64);
    let endpoint!: FakeEndpoint;

    host = new PeerCompanionHost({
      repository: repo,
      identityManager,
      getTranslationGateway: () => gateway,
      getTranslationStore: () => store,
      getTranslationCoordinator: () => coordinator,
      getFontManager: () => undefined,
      endpointFactory: async () => {
        endpoint = new FakeEndpoint(DESKTOP_ID);
        return endpoint;
      },
    });

    await host.updateSettings({
      librarySyncEnabled: true,
      credentialSyncEnabled: true,
      remoteOllamaEnabled: true,
    });

    // Pair with Android
    const pairView = await host.startPairingSession();
    if (pairView.state !== "waiting_for_peer") throw new Error("Expected waiting_for_peer");
    const ticket = parsePairingTicket(pairView.ticket)!;
    const pairingTokenBase64Url = pairView.ticket.split(":")[3];

      const pairConn = endpoint.pushIncoming(ALPN_PAIR, ANDROID_ID);
      const pairBi = pairConn.openClientBi();
      const proof = computeInitiatorProof(ticket.pairingSecretBytes, ANDROID_ID, DESKTOP_ID);
      await pairBi.send.writeAll(
        Array.from(
          encodeFramedJson(
            {
              protocolVersion: PEER_PROTOCOL_VERSION,
              type: "pair_init",
              deviceId: "11111111-1111-4111-8111-111111111111",
              deviceName: "Sentinel Phone",
              platform: "android",
              initiatorProof: proof,
            },
            PEER_LIMITS.maxControlFrameBytes,
          ),
        ),
      );
      await readFramedJsonFromStream((n) => pairBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);
      await vi.waitFor(() => expect(host!.getStatusView().pairing.state).toBe("awaiting_confirmation"));
      host.confirmPairing(true);
      await pairBi.send.writeAll(
        Array.from(
          encodeFramedJson(
            { protocolVersion: PEER_PROTOCOL_VERSION, type: "pair_confirm", accepted: true },
            PEER_LIMITS.maxControlFrameBytes,
          ),
        ),
      );
      await pairBi.send.finish();
      await readFramedJsonFromStream((n) => pairBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);
      await vi.waitFor(() => expect(host!.getStatusView().peers).toHaveLength(1));

      // Run remote ollama_load_request + streaming ollama_translate_request with synthetic sentinels
      const rpcConn = endpoint.pushIncoming(ALPN_RPC, ANDROID_ID);
      const loadBi = rpcConn.openClientBi();
      await loadBi.send.writeAll(
        Array.from(
          encodeFramedJson(
            {
              protocolVersion: PEER_PROTOCOL_VERSION,
              type: "ollama_load_request",
              requestId: "11111111-1111-4111-8111-111111111112",
            },
            PEER_LIMITS.maxControlFrameBytes,
          ),
        ),
      );
      await loadBi.send.finish();
      await readFramedJsonFromStream((n) => loadBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);

      const trBi = rpcConn.openClientBi();
      await trBi.send.writeAll(
        Array.from(
          encodeFramedJson(
            {
              protocolVersion: PEER_PROTOCOL_VERSION,
              type: "ollama_translate_request",
              requestId: "22222222-2222-4222-8222-222222222222",
              text: SENTINEL_SELECTION,
            },
            PEER_LIMITS.maxControlFrameBytes,
          ),
        ),
      );
      await trBi.send.finish();
      const frames: Array<Record<string, unknown>> = [];
      while (true) {
        const f = (await readFramedJsonFromStream((n) => trBi.recv.readExact(n), PEER_LIMITS.maxDeltaFrameBytes)) as Record<string, unknown>;
        frames.push(f);
        if (f.type === "ollama_translate_done" || f.type === "ollama_translate_error") break;
      }
      expect(frames.at(-1)).toMatchObject({ type: "ollama_translate_done" });

      const statusJson = JSON.stringify(host.getStatusView());
      await host.dispose();
      host = undefined;
      repo.close();

      // Scan SQLite DB bytes (including WAL/SHM if any exist), status view JSON, and console logs.
      const dbFiles = fs.readdirSync(dir).map((name) => fs.readFileSync(path.join(dir, name)).toString("latin1"));
      const allPersisted = dbFiles.join("\n");
      const allConsole = consoleLines.join("\n");

      for (const secret of [SENTINEL_SELECTION, SENTINEL_OUTPUT, SENTINEL_API_KEY, pairingTokenBase64Url]) {
        expect(allPersisted).not.toContain(secret);
        expect(statusJson).not.toContain(secret);
        expect(allConsole).not.toContain(secret);
      }
    } finally {
      if (host) await host.dispose();
      try { repo.close(); } catch { /* already closed */ }
    }
  });

  it("keeps Iroh peer networking disabled in qualification/offline env unless explicitly opted in", () => {
    expect(isPeerDisabledByQualificationEnv({})).toBe(false);
    expect(isPeerDisabledByQualificationEnv({ E01_AUTOMATED_PROOF: "1" })).toBe(true);
    expect(isPeerDisabledByQualificationEnv({ E06_RELEASE_TEST: "1" })).toBe(true);
    expect(isPeerDisabledByQualificationEnv({ E06_OFFLINE_TEST: "1" })).toBe(true);
    expect(isPeerDisabledByQualificationEnv({ E06_OFFLINE_TEST: "1", E08_ENABLE_PEER_IN_TEST: "1" })).toBe(false);
  });
});
