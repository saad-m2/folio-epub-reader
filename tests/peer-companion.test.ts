import { createHash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import JSZip from "jszip";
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
import { computeInitiatorProof, computeResponderProof, derivePairingSas } from "../src/main/peer-crypto";
import {
  PeerCompanionHost,
  type IrohBiStreamLike,
  type IrohConnectionLike,
  type IrohEndpointLike,
  type IrohIncomingLike,
  type PeerPowerAdapter,
} from "../src/main/peer-companion";
import { LocalTranslationGateway, TRANSLATION_MODEL } from "../src/main/translation";
import { TranslationStore } from "../src/main/translation-store";
import { TranslationCoordinator } from "../src/main/translation-coordinator";
import { createCloudAdapters } from "../src/main/cloud-adapters";

class MemoryPipe {
  private buffer: number[] = [];
  private closed = false;
  private stopCode: number | null = null;
  private waiters: Array<() => void> = [];
  private stopWaiters: Array<(code: number | null) => void> = [];

  write(bytes: number[]): void {
    this.buffer.push(...bytes);
    const pending = this.waiters.splice(0);
    pending.forEach((w) => w());
  }

  finish(): void {
    this.closed = true;
    const pending = this.waiters.splice(0);
    pending.forEach((w) => w());
  }

  stop(code: number): void {
    this.stopCode = code;
    this.closed = true;
    const pending = this.waiters.splice(0);
    pending.forEach((w) => w());
    const sWaiters = this.stopWaiters.splice(0);
    sWaiters.forEach((w) => w(code));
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
  constructor(private readonly endpointId: string, private readonly relay: string | null = "https://use1-1.relay.n0.iroh.link./") {}

  id() { return { toString: () => this.endpointId }; }
  addr() { return { relayUrl: () => this.relay }; }
  async online() { /* immediate */ }
  isClosed() { return this.closedFlag; }
  connectHandler?: (endpointId: string, relayUrlHint: string | null, alpn: number[]) => Promise<IrohConnectionLike>;

  async connectToPeer(endpointId: string, relayUrlHint: string | null, alpn: number[]): Promise<IrohConnectionLike> {
    if (!this.connectHandler) throw new Error("No outbound peer configured");
    return this.connectHandler(endpointId, relayUrlHint, alpn);
  }

  pushIncoming(alpn: string, remoteEndpointId: string): { openClientBi: () => IrohBiStreamLike; closedCodes: bigint[] } {
    const streamQueue: IrohBiStreamLike[] = [];
    const streamWaiters: Array<(bi: IrohBiStreamLike) => void> = [];
    const closedCodes: bigint[] = [];
    let connClosed = false;
    const conn: IrohConnectionLike = {
      alpn: () => Array.from(Buffer.from(alpn, "utf8")),
      remoteId: () => ({ toString: () => remoteEndpointId }),
      acceptBi: () => {
        const next = streamQueue.shift();
        if (next) return Promise.resolve(next);
        if (connClosed) return Promise.reject(new Error("closed"));
        return new Promise((resolve) => streamWaiters.push(resolve));
      },
      openBi: () => Promise.reject(new Error("server does not openBi in this test")),
      close: (code) => {
        connClosed = true;
        closedCodes.push(code);
      },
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
      closedCodes,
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
    const waiters = this.incomingWaiters.splice(0);
    waiters.forEach((w) => w(null));
  }
}

const DESKTOP_ID = "a".repeat(64);
const ANDROID_ID = "b".repeat(64);
const UNKNOWN_ID = "f".repeat(64);

const cleanupHosts: PeerCompanionHost[] = [];
const cleanupRepos: LibraryRepository[] = [];

afterEach(async () => {
  for (const h of cleanupHosts.splice(0)) await h.dispose();
  for (const r of cleanupRepos.splice(0)) r.close();
});

function createTestHost(options: { onBattery?: boolean; ollamaFetcher?: typeof fetch } = {}) {
  const repo = new LibraryRepository(":memory:");
  cleanupRepos.push(repo);
  const encryption = {
    isEncryptionAvailable: () => true,
    encryptString: (v: string) => Buffer.from(`enc:${v}`, "utf8"),
    decryptString: (b: Buffer) => b.toString("utf8").slice(4),
  };
  const identityManager = new PeerIdentityManager(repo, encryption);
  const store = new TranslationStore(repo, encryption);
  const gateway = new LocalTranslationGateway({ fetcher: options.ollamaFetcher });
  const coordinator = new TranslationCoordinator(store, createCloudAdapters(), gateway);

  let onBattery = options.onBattery ?? false;
  let blockerCounter = 1;
  const activeBlockers = new Set<number>();
  const batteryListeners = new Set<() => void>();
  const powerAdapter: PeerPowerAdapter = {
    isOnBatteryPower: () => onBattery,
    startPreventAppSuspension: () => {
      const id = blockerCounter++;
      activeBlockers.add(id);
      return id;
    },
    stopBlocker: (id) => { activeBlockers.delete(id); },
    onBatteryChange: (listener) => {
      batteryListeners.add(listener);
      return () => batteryListeners.delete(listener);
    },
  };

  let lastEndpoint: FakeEndpoint | undefined;
  const host = new PeerCompanionHost({
    repository: repo,
    identityManager,
    getTranslationGateway: () => gateway,
    getTranslationStore: () => store,
    getTranslationCoordinator: () => coordinator,
    getFontManager: () => undefined,
    powerAdapter,
    endpointFactory: async () => {
      lastEndpoint = new FakeEndpoint(DESKTOP_ID);
      return lastEndpoint;
    },
  });
  cleanupHosts.push(host);

  return {
    host,
    repo,
    gateway,
    getEndpoint: () => lastEndpoint!,
    activeBlockers,
    setBattery: (val: boolean) => {
      onBattery = val;
      batteryListeners.forEach((fn) => fn());
    },
  };
}

describe("PeerCompanionHost", () => {
  it("completes mutual HMAC + 6-digit SAS pairing, rejects unknown RPC peers with 401, and enforces AC-only powerSaveBlocker", async () => {
    const ctx = createTestHost({ onBattery: false });
    await ctx.host.updateSettings({ librarySyncEnabled: true, preventIdleSleepOnAc: true });
    // No paired peers yet -> power blocker MUST NOT be active
    expect(ctx.activeBlockers.size).toBe(0);

    // Unknown EndpointId on leaf-rpc/v1 is immediately closed with 401 before reading any bytes
    const unknownConn = ctx.getEndpoint().pushIncoming(ALPN_RPC, UNKNOWN_ID);
    await vi.waitFor(() => expect(unknownConn.closedCodes).toContain(401n));

    // Start pairing session
    const pairView = await ctx.host.startPairingSession();
    expect(pairView.state).toBe("waiting_for_peer");
    if (pairView.state !== "waiting_for_peer") throw new Error("Expected waiting_for_peer");
    const parsedTicket = parsePairingTicket(pairView.ticket)!;
    expect(parsedTicket.desktopEndpointId).toBe(DESKTOP_ID);

    // Android connects on leaf-pair/v1 with valid initiatorProof
    const pairConn = ctx.getEndpoint().pushIncoming(ALPN_PAIR, ANDROID_ID);
    const bi = pairConn.openClientBi();
    const initProof = computeInitiatorProof(parsedTicket.pairingSecretBytes, ANDROID_ID, DESKTOP_ID);
    await bi.send.writeAll(Array.from(encodeFramedJson({
      type: "pair_init",
      protocolVersion: PEER_PROTOCOL_VERSION,
      deviceId: "33333333-3333-4333-8333-333333333333",
      deviceName: "Pixel 9",
      platform: "android",
      initiatorProof: initProof,
    }, PEER_LIMITS.maxControlFrameBytes)));

    const challenge = await readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
    expect(challenge.type).toBe("pair_challenge");
    expect(challenge.responderProof).toBe(computeResponderProof(parsedTicket.pairingSecretBytes, DESKTOP_ID, ANDROID_ID));

    const expectedSas = derivePairingSas(parsedTicket.pairingSecretBytes, ANDROID_ID, DESKTOP_ID);
    await vi.waitFor(() => expect(ctx.host.getStatusView().pairing.state).toBe("awaiting_confirmation"));
    const awaiting = ctx.host.getStatusView().pairing;
    expect(awaiting.state === "awaiting_confirmation" && awaiting.sas).toBe(expectedSas);

    // Both sides confirm SAS match
    ctx.host.confirmPairing(true);
    await bi.send.writeAll(Array.from(encodeFramedJson({
      type: "pair_confirm",
      protocolVersion: PEER_PROTOCOL_VERSION,
      accepted: true,
    }, PEER_LIMITS.maxControlFrameBytes)));
    await bi.send.finish();

    const serverConfirm = await readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
    expect(serverConfirm).toMatchObject({ type: "pair_confirm", accepted: true });

    await vi.waitFor(() => expect(ctx.host.getStatusView().peers).toHaveLength(1));
    expect(ctx.host.getStatusView().peers[0].endpointId).toBe(ANDROID_ID);

    // Now that peer is paired + hosting enabled + AC power -> powerSaveBlocker is active
    expect(ctx.activeBlockers.size).toBe(1);

    // Switching to battery releases blocker immediately
    ctx.setBattery(true);
    expect(ctx.activeBlockers.size).toBe(0);
    ctx.setBattery(false);
    expect(ctx.activeBlockers.size).toBe(1);

    // Unpairing closes peer and releases blocker
    await ctx.host.unpairPeer(ANDROID_ID);
    expect(ctx.host.getStatusView().peers).toHaveLength(0);
    expect(ctx.activeBlockers.size).toBe(0);
  });

  it("streams remote Ollama translation deltas and aborts loopback immediately on QUIC stream stop", async () => {
    const encoder = new TextEncoder();
    let loaded = false;
    let aborted = false;

    const fetcher = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const pathname = new URL(String(input)).pathname;
      const body = init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : undefined;
      if (pathname === "/api/tags") return Response.json({ models: [{ name: TRANSLATION_MODEL }] });
      if (pathname === "/api/ps") return Response.json({ models: loaded ? [{ name: TRANSLATION_MODEL }] : [] });
      if (pathname === "/api/generate") {
        if (body?.prompt === "") {
          loaded = true;
          return Response.json({ done: true });
        }
        if (body?.prompt === "Cancel me") {
          return new Promise<Response>((_resolve, reject) => {
            init?.signal?.addEventListener("abort", () => {
              aborted = true;
              reject(new DOMException("aborted", "AbortError"));
            }, { once: true });
          });
        }
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(encoder.encode('{"response":"Hello ","done":false}\n'));
            controller.enqueue(encoder.encode('{"response":"world","done":false}\n'));
            controller.enqueue(encoder.encode('{"response":"","done":true,"load_duration":500}\n'));
            controller.close();
          },
        });
        return new Response(stream, { status: 200 });
      }
      return new Response("", { status: 404 });
    }) as typeof fetch;

    const ctx = createTestHost({ ollamaFetcher: fetcher });
    ctx.repo.upsertPairedPeer({
      endpointId: ANDROID_ID,
      deviceId: "33333333-3333-4333-8333-333333333333",
      deviceName: "Pixel 9",
      platform: "android",
      pairedAt: 1_000,
      lastSeenAt: 1_000,
      credentialSyncEnabled: false,
    });
    await ctx.host.updateSettings({ remoteOllamaEnabled: true });

    const rpcConn = ctx.getEndpoint().pushIncoming(ALPN_RPC, ANDROID_ID);

    // 1. Remote Load
    const loadBi = rpcConn.openClientBi();
    await loadBi.send.writeAll(Array.from(encodeFramedJson({
      type: "ollama_load_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "44444444-4444-4444-8444-444444444444",
    }, PEER_LIMITS.maxControlFrameBytes)));
    await loadBi.send.finish();
    const loadResp = await readFramedJsonFromStream((n) => loadBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
    expect(loadResp).toMatchObject({ type: "ollama_status_response", ok: true, status: { state: "loaded", pinOwner: "remote" } });

    // 2. Remote Streaming Translate
    const trBi = rpcConn.openClientBi();
    await trBi.send.writeAll(Array.from(encodeFramedJson({
      type: "ollama_translate_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "55555555-5555-4555-8555-555555555555",
      text: "Hallo Welt",
    }, PEER_LIMITS.maxControlFrameBytes)));
    await trBi.send.finish();

    const frames: Array<Record<string, unknown>> = [];
    while (true) {
      const frame = await readFramedJsonFromStream((n) => trBi.recv.readExact(n), PEER_LIMITS.maxDeltaFrameBytes) as Record<string, unknown>;
      frames.push(frame);
      if (frame.type === "ollama_translate_done" || frame.type === "ollama_translate_error") break;
    }
    expect(frames).toEqual([
      { type: "ollama_translate_delta", protocolVersion: 1, requestId: "55555555-5555-4555-8555-555555555555", seq: 0, delta: "Hello " },
      { type: "ollama_translate_delta", protocolVersion: 1, requestId: "55555555-5555-4555-8555-555555555555", seq: 1, delta: "world" },
      { type: "ollama_translate_done", protocolVersion: 1, requestId: "55555555-5555-4555-8555-555555555555", totalChars: 11 },
    ]);

    // 3. Immediate remote-cancel detection via QUIC recv.stop()
    const cancelBi = rpcConn.openClientBi();
    await cancelBi.send.writeAll(Array.from(encodeFramedJson({
      type: "ollama_translate_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "66666666-6666-4666-8666-666666666666",
      text: "Cancel me",
    }, PEER_LIMITS.maxControlFrameBytes)));
    await vi.waitFor(() => expect(vi.mocked(fetcher).mock.calls.some(([, init]) => String(init?.body ?? "").includes("Cancel me"))).toBe(true));
    await cancelBi.recv.stop(1n);
    await vi.waitFor(() => expect(aborted).toBe(true));
  });

  it("serves book catalog and streams verified EPUB bytes to a paired peer, and requests books from a peer", async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "leaf-peer-books-"));
    const sourceDir = path.join(tmpDir, "source");
    const receivedDir = path.join(tmpDir, "received");
    fs.mkdirSync(sourceDir, { recursive: true });
    fs.mkdirSync(receivedDir, { recursive: true });

    async function makeMinimalEpub(title: string, author: string, pkgId: string): Promise<{ bytes: Buffer; sha256: string }> {
      const zip = new JSZip();
      zip.file("mimetype", "application/epub+zip", { compression: "STORE" });
      zip.file(
        "META-INF/container.xml",
        `<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>`,
      );
      zip.file(
        "OEBPS/content.opf",
        `<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="bookid" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="bookid">${pkgId}</dc:identifier>
    <dc:title>${title}</dc:title>
    <dc:creator>${author}</dc:creator>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="c1"/></spine>
</package>`,
      );
      zip.file("OEBPS/ch1.xhtml", `<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Hello ${title}</p></body></html>`);
      const bytes = await zip.generateAsync({ type: "nodebuffer" });
      const sha256 = createHash("sha256").update(bytes).digest("hex");
      return { bytes, sha256 };
    }

    try {
      const laptopBook = await makeMinimalEpub("Laptop Novel", "Ada", "urn:uuid:laptop-1");
      const laptopPath = path.join(sourceDir, "laptop-novel.epub");
      fs.writeFileSync(laptopPath, laptopBook.bytes);
      const laptopStat = fs.statSync(laptopPath);

      const phoneBook = await makeMinimalEpub("Phone Story", "Grace", "urn:uuid:phone-1");

      const repo = new LibraryRepository(":memory:");
      repo.add({
        sourcePath: laptopPath,
        size: laptopStat.size,
        mtimeMs: laptopStat.mtimeMs,
        hash: laptopBook.sha256,
        title: "Laptop Novel",
        author: "Ada",
        packageId: "urn:uuid:laptop-1",
      });
      repo.upsertPairedPeer({
        endpointId: ANDROID_ID,
        deviceId: "33333333-3333-4333-8333-333333333333",
        deviceName: "Pixel 9",
        platform: "android",
        pairedAt: 1_000,
        lastSeenAt: 1_000,
        credentialSyncEnabled: false,
      });

      const encryption = {
        isEncryptionAvailable: () => true,
        encryptString: (v: string) => Buffer.from(v, "utf8"),
        decryptString: (b: Buffer) => b.toString("utf8"),
      };
      const identityManager = new PeerIdentityManager(repo, encryption);
      const gateway = new LocalTranslationGateway();
      let endpoint!: FakeEndpoint;
      const onSyncApplied = vi.fn();

      const host = new PeerCompanionHost({
        repository: repo,
        identityManager,
        getTranslationGateway: () => gateway,
        getTranslationStore: () => undefined,
        getTranslationCoordinator: () => undefined,
        getFontManager: () => undefined,
        getDefaultReceivedBooksDir: () => receivedDir,
        onSyncApplied,
        endpointFactory: async () => {
          endpoint = new FakeEndpoint(DESKTOP_ID);
          return endpoint;
        },
      });
      try {

      // When librarySyncEnabled is false, catalog & transfer return DISABLED
      await host.updateSettings({ remoteOllamaEnabled: true, librarySyncEnabled: false });
      const rpcConnDisabled = endpoint.pushIncoming(ALPN_RPC, ANDROID_ID);
      const catDisabledBi = rpcConnDisabled.openClientBi();
      await catDisabledBi.send.writeAll(Array.from(encodeFramedJson({
        type: "book_catalog_request",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        senderDeviceId: "33333333-3333-4333-8333-333333333333",
      }, PEER_LIMITS.maxControlFrameBytes)));
      await catDisabledBi.send.finish();
      const catDisabledResp = await readFramedJsonFromStream((n) => catDisabledBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
      expect(catDisabledResp).toMatchObject({ type: "book_catalog_response", ok: false, errorCode: "DISABLED" });

      // Enable library sync -> Desktop serves its catalog and streams Laptop Novel
      await host.updateSettings({ librarySyncEnabled: true });
      const rpcConn = endpoint.pushIncoming(ALPN_RPC, ANDROID_ID);

      const catBi = rpcConn.openClientBi();
      await catBi.send.writeAll(Array.from(encodeFramedJson({
        type: "book_catalog_request",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        senderDeviceId: "33333333-3333-4333-8333-333333333333",
        senderDeviceName: "Pixel 9 Pro",
        senderRelayUrl: "https://use1-1.relay.n0.iroh.link./",
      }, PEER_LIMITS.maxControlFrameBytes)));
      await catBi.send.finish();
      const catResp = await readFramedJsonFromStream((n) => catBi.recv.readExact(n), PEER_LIMITS.maxSyncFrameBytes) as Record<string, unknown>;
      expect(catResp).toMatchObject({
        type: "book_catalog_response",
        ok: true,
        serverPlatform: "windows",
        books: [expect.objectContaining({
          contentHash: laptopBook.sha256,
          title: "Laptop Novel",
          author: "Ada",
          fileSizeBytes: laptopBook.bytes.byteLength,
          available: true,
        })],
      });
      expect(repo.getPairedPeer(ANDROID_ID)?.deviceName).toBe("Pixel 9 Pro");

      const xferBi = rpcConn.openClientBi();
      await xferBi.send.writeAll(Array.from(encodeFramedJson({
        type: "book_transfer_request",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
        contentHash: laptopBook.sha256,
      }, PEER_LIMITS.maxControlFrameBytes)));
      await xferBi.send.finish();
      const startHeader = await readFramedJsonFromStream((n) => xferBi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
      expect(startHeader).toMatchObject({
        type: "book_transfer_start",
        contentHash: laptopBook.sha256,
        title: "Laptop Novel",
        fileSizeBytes: laptopBook.bytes.byteLength,
      });
      const streamedBytes = Buffer.from(await xferBi.recv.readExact(laptopBook.bytes.byteLength));
      expect(streamedBytes.equals(laptopBook.bytes)).toBe(true);

      // Now test the REVERSE direction: Desktop connects outbound to Phone, refreshes catalog, and requests Phone Story!
      let corruptMode = false;
      endpoint.connectHandler = async (targetId) => {
        expect(targetId).toBe(ANDROID_ID);
        return {
          alpn: () => Array.from(Buffer.from(ALPN_RPC, "utf8")),
          remoteId: () => ({ toString: () => ANDROID_ID }),
          acceptBi: () => Promise.reject(new Error("unused")),
          openBi: async () => {
            const pair = makeBiPair();
            void (async () => {
              const req = await readFramedJsonFromStream((n) => pair.server.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes) as Record<string, unknown>;
              if (req.type === "book_catalog_request") {
                await pair.server.send.writeAll(Array.from(encodeFramedJson({
                  type: "book_catalog_response",
                  protocolVersion: PEER_PROTOCOL_VERSION,
                  requestId: req.requestId,
                  ok: true,
                  serverDeviceId: "33333333-3333-4333-8333-333333333333",
                  serverDeviceName: "Pixel 9 Pro",
                  serverPlatform: "android",
                  books: [{
                    contentHash: phoneBook.sha256,
                    title: "Phone Story",
                    author: "Grace",
                    packageId: "urn:uuid:phone-1",
                    fileSizeBytes: phoneBook.bytes.byteLength,
                    overallProgress: 0.3,
                    lastOpenedAt: 5_000,
                    available: true,
                  }],
                }, PEER_LIMITS.maxSyncFrameBytes)));
                await pair.server.send.finish();
              } else if (req.type === "book_transfer_request") {
                const payload = corruptMode ? Buffer.alloc(phoneBook.bytes.byteLength, 0x41) : phoneBook.bytes;
                await pair.server.send.writeAll(Array.from(encodeFramedJson({
                  type: "book_transfer_start",
                  protocolVersion: PEER_PROTOCOL_VERSION,
                  requestId: req.requestId,
                  contentHash: phoneBook.sha256,
                  title: "Phone Story",
                  author: "Grace",
                  packageId: "urn:uuid:phone-1",
                  fileSizeBytes: payload.byteLength,
                  fileName: "Phone Story.epub",
                }, PEER_LIMITS.maxControlFrameBytes)));
                await pair.server.send.writeAll(Array.from(payload));
                await pair.server.send.finish();
              }
            })();
            return pair.client;
          },
          close: () => {},
          closed: () => Promise.resolve("closed"),
        };
      };

      const refreshed = await host.refreshPeerBookCatalog(ANDROID_ID);
      expect(refreshed.books).toHaveLength(1);
      expect(refreshed.books[0]).toMatchObject({
        contentHash: phoneBook.sha256,
        title: "Phone Story",
        onThisDevice: false,
      });

      // Corrupted payload must fail SHA-256 verification and clean up temp .part files
      corruptMode = true;
      await expect(host.requestBookFromPeer(ANDROID_ID, phoneBook.sha256)).rejects.toMatchObject({ code: "SOURCE_CHANGED" });
      expect(fs.readdirSync(receivedDir)).toEqual([]);

      // Valid payload imports cleanly into receivedBooksDir and local library
      corruptMode = false;
      const imported = await host.requestBookFromPeer(ANDROID_ID, phoneBook.sha256);
      expect(imported).toMatchObject({
        outcome: "imported",
        title: "Phone Story",
        author: "Grace",
      });
      expect(fs.existsSync(imported.filePath)).toBe(true);
      expect(onSyncApplied).toHaveBeenCalledOnce();
      expect(host.getPeerBookCatalog(ANDROID_ID).books[0].onThisDevice).toBe(true);

      // Requesting again returns already_present without duplicating
      const again = await host.requestBookFromPeer(ANDROID_ID, phoneBook.sha256);
      expect(again.outcome).toBe("already_present");
      } finally {
        await host.dispose();
        repo.close();
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});
