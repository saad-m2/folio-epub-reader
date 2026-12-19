import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  ALPN_PAIR,
  ALPN_RPC,
  BookCatalogResponseSchema,
  BookTransferErrorSchema,
  BookTransferStartSchema,
  decodeUtf8JsonPayload,
  encodeFramedJson,
  formatPairingTicket,
  FrameDecodeError,
  OllamaTranslateCancelSchema,
  PairConfirmMessageSchema,
  PairInitMessageSchema,
  PEER_LIMITS,
  PEER_PROTOCOL_VERSION,
  readFramedJsonFromStream,
  readFrameLengthHeader,
  RpcRequestSchema,
  type BookTransferErrorCode,
  type PairRejectCode,
  type PeerBookCatalogItem,
  type PeerPlatform,
  type RpcErrorCode,
  type SyncBookEntry,
  type SyncCredentialEntry,
} from "../shared/peer-protocol";
import {
  buildSyncReconciliationPlan,
  type EditionMatchCandidate,
  type FreshImportPrompt,
  type LegacyPositionConflict,
  type LocalCredentialState,
  type PositionApplyAction,
} from "../shared/peer-sync";
import { CLOUD_PROVIDERS } from "../shared/translation";
import { DEFAULT_FONT, type FontManager } from "./fonts";
import type { LibraryRepository, PairedPeerRecord, PeerCatalogBookRecord } from "./library";
import {
  computeInitiatorProof,
  computeResponderProof,
  derivePairingSas,
  generatePairingSecret,
  verifyHexProofConstantTime,
} from "./peer-crypto";
import { PeerIdentityManager, type PeerCompanionSettings } from "./peer-identity";
import { generateQrSvgDataUri } from "./qr-svg";
import { finalizeReceivedEpubFile, ReceivedEpubError, sanitizeReceivedEpubFileName } from "./received-book";
import { TranslationFailure, type LocalTranslationGateway } from "./translation";
import type { TranslationCoordinator } from "./translation-coordinator";
import type { TranslationStore } from "./translation-store";
import { AnkiServiceError, type AnkiService } from "./anki/anki-service";

export type PeerPowerAdapter = {
  isOnBatteryPower(): boolean;
  startPreventAppSuspension(): number;
  stopBlocker(id: number): void;
  onBatteryChange(listener: () => void): () => void;
};

export type PairingSessionView =
  | { state: "idle" }
  | {
      state: "waiting_for_peer";
      ticket: string;
      qrSvgDataUri: string;
      endpointId: string;
      expiresAt: number;
    }
  | {
      state: "awaiting_confirmation";
      sas: string;
      peerDeviceName: string;
      peerPlatform: PeerPlatform;
      peerEndpointId: string;
      expiresAt: number;
    }
  | {
      state: "completed";
      peerDeviceName: string;
      peerEndpointId: string;
    }
  | {
      state: "failed";
      reason: PairRejectCode | "TIMEOUT" | "CANCELLED" | "IDENTITY_UNREADABLE";
    };

export type PendingSyncItems = {
  freshImportPrompts: FreshImportPrompt[];
  legacyConflicts: LegacyPositionConflict[];
  editionMatchCandidates: EditionMatchCandidate[];
  activeSessionUpdates: PositionApplyAction[];
  lastSyncAt: number | null;
  lastSyncSkippedCount: number;
  clockSkewWarningMs: number | null;
};

export type PeerBookCatalogView = {
  endpointId: string;
  deviceName: string;
  platform: PeerPlatform;
  lastSyncedAt: number | null;
  books: PeerCatalogBookRecord[];
};

export type PeerBookRequestResult = {
  outcome: "imported" | "relinked" | "already_present";
  bookId: string;
  title: string;
  author: string;
  filePath: string;
};

export class PeerRpcClientError extends Error {
  constructor(
    readonly code:
      | "NOT_FOUND"
      | "PEER_OFFLINE"
      | "PEER_TIMEOUT"
      | "UNAUTHORIZED"
      | "SOURCE_UNREADABLE"
      | "SOURCE_CHANGED"
      | "QUOTA_EXCEEDED"
      | "INVALID_EPUB"
      | "UNSUPPORTED_EPUB"
      | "SERVICE_UNAVAILABLE",
  ) {
    super(code);
    this.name = "PeerRpcClientError";
  }
}

export type PeerCompanionStatusView = {
  running: boolean;
  disabledByQualification: boolean;
  identityError: boolean;
  endpointId?: string;
  relayUrl?: string;
  receivedBooksDir: string;
  settings: PeerCompanionSettings;
  peers: PairedPeerRecord[];
  pairing: PairingSessionView;
  pendingSync: PendingSyncItems;
  powerBlockerActive: boolean;
};

type ActivePairingState = {
  secret: Uint8Array;
  ticket: string;
  qrSvgDataUri: string;
  expiresAt: number;
  failedAttempts: number;
  inFlight: boolean;
  sas?: string;
  peerDeviceName?: string;
  peerPlatform?: PeerPlatform;
  peerEndpointId?: string;
  resolveLocalConfirm?: (accepted: boolean) => void;
  expiryTimer: ReturnType<typeof setTimeout>;
};

// Minimal structural typing over @number0/iroh so unit tests can inject fake endpoints/streams
// and production loads the native module lazily only when peer connectivity is enabled.
export type IrohSendStreamLike = {
  writeAll(buf: number[]): Promise<void>;
  finish(): Promise<void>;
  reset(errorCode: bigint): Promise<void>;
  stopped(): Promise<number | null>;
};

export type IrohRecvStreamLike = {
  readExact(size: number): Promise<number[]>;
  stop(errorCode: bigint): Promise<void>;
};

export type IrohBiStreamLike = {
  readonly send: IrohSendStreamLike;
  readonly recv: IrohRecvStreamLike;
};

export type IrohConnectionLike = {
  alpn(): number[];
  remoteId(): { toString(): string };
  acceptBi(): Promise<IrohBiStreamLike>;
  openBi(): Promise<IrohBiStreamLike>;
  close(errorCode: bigint, reason: number[]): void;
  closed(): Promise<string>;
};

export type IrohIncomingLike = {
  accept(): Promise<{ alpn(): Promise<number[]>; connect(): Promise<IrohConnectionLike> }>;
};

export type IrohEndpointLike = {
  id(): { toString(): string };
  addr(): { relayUrl(): string | null };
  online(): Promise<void>;
  acceptNext(): Promise<IrohIncomingLike | null>;
  connectToPeer?(endpointId: string, relayUrlHint: string | null, alpn: number[]): Promise<IrohConnectionLike>;
  close(): Promise<void>;
  isClosed(): boolean;
};

export type IrohEndpointFactory = (options: {
  secretKeyBytes: Uint8Array;
  alpns: number[][];
  customRelayUrl?: string;
}) => Promise<IrohEndpointLike>;

export type PeerCompanionHostOptions = {
  repository: LibraryRepository;
  identityManager: PeerIdentityManager;
  getTranslationGateway: () => LocalTranslationGateway;
  getTranslationStore: () => TranslationStore | undefined;
  getTranslationCoordinator: () => TranslationCoordinator | undefined;
  getFontManager: () => FontManager | undefined;
  getAnkiService?: () => AnkiService | undefined;
  getActiveOpenBookId?: () => string | undefined;
  getDefaultReceivedBooksDir?: () => string;
  powerAdapter?: PeerPowerAdapter;
  endpointFactory?: IrohEndpointFactory;
  onSyncApplied?: () => void;
  now?: () => number;
};

let irohLogInitialized = false;

async function defaultEndpointFactory(options: {
  secretKeyBytes: Uint8Array;
  alpns: number[][];
  customRelayUrl?: string;
}): Promise<IrohEndpointLike> {
  const iroh = await import("@number0/iroh");
  if (!irohLogInitialized) {
    irohLogInitialized = true;
    try {
      iroh.setLogLevel(iroh.LogLevel.Error);
    } catch {
      // Ignore if tracing subscriber was already initialized in this process.
    }
  }
  const builder = iroh.Endpoint.builder();
  iroh.presetN0(builder);
  builder.secretKey(Array.from(options.secretKeyBytes));
  builder.alpns(options.alpns);
  if (options.customRelayUrl) {
    builder.relayMode(iroh.RelayMode.customFromUrls([options.customRelayUrl]));
  }
  const ep = await builder.bind();
  return {
    id: () => ep.id(),
    addr: () => ep.addr(),
    online: () => ep.online(),
    acceptNext: () => ep.acceptNext() as Promise<IrohIncomingLike | null>,
    connectToPeer: async (endpointId, relayUrlHint, alpn) => {
      const remoteId = iroh.EndpointId.fromString(endpointId);
      const addr = new iroh.EndpointAddr(remoteId, relayUrlHint, []);
      return (await ep.connect(addr, alpn)) as unknown as IrohConnectionLike;
    },
    close: () => ep.close(),
    isClosed: () => ep.isClosed(),
  };
}

export function isPeerDisabledByQualificationEnv(env: NodeJS.ProcessEnv = process.env): boolean {
  if (env.E08_ENABLE_PEER_IN_TEST === "1") return false;
  return env.E01_AUTOMATED_PROOF === "1" || env.E06_RELEASE_TEST === "1" || env.E06_OFFLINE_TEST === "1";
}

const toByteArray = (value: string | Uint8Array): number[] =>
  typeof value === "string" ? Array.from(Buffer.from(value, "utf8")) : Array.from(value);

export class PeerCompanionHost {
  private readonly now: () => number;
  private readonly endpointFactory: IrohEndpointFactory;
  private endpoint: IrohEndpointLike | undefined;
  private endpointId: string | undefined;
  private startingPromise: Promise<void> | undefined;
  private acceptLoopRunning = false;
  private disposed = false;
  private identityError = false;
  private activePairing: ActivePairingState | undefined;
  private lastPairingView: PairingSessionView = { state: "idle" };
  private readonly peerConnections = new Map<string, Set<IrohConnectionLike>>();
  private readonly activeStreamsByPeer = new Map<string, number>();
  private powerBlockerId: number | undefined;
  private unsubscribeBattery: (() => void) | undefined;

  private pendingSync: PendingSyncItems = {
    freshImportPrompts: [],
    legacyConflicts: [],
    editionMatchCandidates: [],
    activeSessionUpdates: [],
    lastSyncAt: null,
    lastSyncSkippedCount: 0,
    clockSkewWarningMs: null,
  };

  constructor(private readonly options: PeerCompanionHostOptions) {
    this.now = options.now ?? (() => Date.now());
    this.endpointFactory = options.endpointFactory ?? defaultEndpointFactory;
    if (options.powerAdapter) {
      this.unsubscribeBattery = options.powerAdapter.onBatteryChange(() => this.refreshPowerBlocker());
    }
  }

  async syncLifecycleWithSettings(): Promise<void> {
    if (this.disposed || isPeerDisabledByQualificationEnv()) return;
    const settings = this.options.identityManager.getSettings();
    const shouldRun = settings.librarySyncEnabled || settings.remoteOllamaEnabled || settings.remoteAnkiEnabled || !!this.activePairing;
    if (shouldRun) {
      await this.ensureStarted();
    } else {
      await this.stopEndpoint();
    }
    this.refreshPowerBlocker();
  }

  async updateSettings(patch: Partial<PeerCompanionSettings>, clearRelayUrl = false): Promise<PeerCompanionStatusView> {
    const previous = this.options.identityManager.getSettings();
    let updated = this.options.identityManager.updateSettings(patch);
    if (clearRelayUrl) {
      updated = this.options.identityManager.clearCustomRelayUrl();
    }
    const relayChanged = previous.customRelayUrl !== updated.customRelayUrl;
    if (relayChanged && this.endpoint) {
      await this.stopEndpoint();
    }
    await this.syncLifecycleWithSettings();
    return this.getStatusView();
  }

  getEffectiveReceivedBooksDir(): string {
    const custom = this.options.identityManager.getSettings().receivedBooksDir;
    if (custom) return path.resolve(custom);
    if (this.options.getDefaultReceivedBooksDir) {
      return path.resolve(this.options.getDefaultReceivedBooksDir());
    }
    return path.join(os.homedir(), "Documents", "Leaf Books");
  }

  getStatusView(): PeerCompanionStatusView {
    const settings = this.options.identityManager.getSettings();
    return {
      running: !!this.endpoint && !this.endpoint.isClosed(),
      disabledByQualification: isPeerDisabledByQualificationEnv(),
      identityError: this.identityError,
      ...(this.endpointId ? { endpointId: this.endpointId } : {}),
      ...(this.endpoint && !this.endpoint.isClosed() && this.endpoint.addr().relayUrl()
        ? { relayUrl: this.endpoint.addr().relayUrl()! }
        : {}),
      receivedBooksDir: this.getEffectiveReceivedBooksDir(),
      settings,
      peers: this.options.repository.listPairedPeers(),
      pairing: this.currentPairingView(),
      pendingSync: {
        ...this.pendingSync,
        freshImportPrompts: [...this.pendingSync.freshImportPrompts],
        legacyConflicts: [...this.pendingSync.legacyConflicts],
        editionMatchCandidates: [...this.pendingSync.editionMatchCandidates],
        activeSessionUpdates: [...this.pendingSync.activeSessionUpdates],
      },
      powerBlockerActive: this.powerBlockerId !== undefined,
    };
  }

  async startPairingSession(): Promise<PairingSessionView> {
    if (this.disposed || isPeerDisabledByQualificationEnv()) {
      this.lastPairingView = { state: "failed", reason: "CANCELLED" };
      return this.lastPairingView;
    }
    this.cancelPairingSession("CANCELLED");
    try {
      await this.ensureStarted();
    } catch {
      this.lastPairingView = { state: "failed", reason: "IDENTITY_UNREADABLE" };
      return this.lastPairingView;
    }
    if (!this.endpoint || !this.endpointId) {
      this.lastPairingView = { state: "failed", reason: "IDENTITY_UNREADABLE" };
      return this.lastPairingView;
    }
    // Wait briefly (up to 2s) for a home relay hint so campus/mobile peers get a relay URL hint.
    await Promise.race([this.endpoint.online().catch(() => undefined), new Promise((r) => setTimeout(r, 2_000))]);
    const relayHint = this.endpoint.addr().relayUrl() ?? this.options.identityManager.getSettings().customRelayUrl;
    const secret = generatePairingSecret();
    const ticket = formatPairingTicket(this.endpointId, secret, relayHint ?? undefined);
    const qrSvgDataUri = generateQrSvgDataUri(ticket);
    const expiresAt = this.now() + PEER_LIMITS.pairingTtlMs;

    const expiryTimer = setTimeout(() => {
      if (this.activePairing?.expiresAt === expiresAt) {
        this.cancelPairingSession("PAIRING_EXPIRED");
      }
    }, PEER_LIMITS.pairingTtlMs);

    this.activePairing = {
      secret,
      ticket,
      qrSvgDataUri,
      expiresAt,
      failedAttempts: 0,
      inFlight: false,
      expiryTimer,
    };
    this.lastPairingView = {
      state: "waiting_for_peer",
      ticket,
      qrSvgDataUri,
      endpointId: this.endpointId,
      expiresAt,
    };
    return this.lastPairingView;
  }

  confirmPairing(accepted: boolean): PairingSessionView {
    const active = this.activePairing;
    if (!active || !active.resolveLocalConfirm) {
      return this.currentPairingView();
    }
    const resolve = active.resolveLocalConfirm;
    active.resolveLocalConfirm = undefined;
    resolve(accepted);
    if (!accepted) {
      this.lastPairingView = { state: "failed", reason: "PAIRING_REJECTED" };
    }
    return this.currentPairingView();
  }

  cancelPairingSession(reason: PairRejectCode | "CANCELLED" = "CANCELLED"): PairingSessionView {
    const active = this.activePairing;
    if (active) {
      clearTimeout(active.expiryTimer);
      active.secret.fill(0);
      if (active.resolveLocalConfirm) {
        const resolve = active.resolveLocalConfirm;
        active.resolveLocalConfirm = undefined;
        resolve(false);
      }
      this.activePairing = undefined;
    }
    this.lastPairingView = reason === "CANCELLED" ? { state: "idle" } : { state: "failed", reason };
    void this.syncLifecycleWithSettings();
    return this.lastPairingView;
  }

  async unpairPeer(endpointId: string): Promise<PeerCompanionStatusView> {
    this.options.repository.removePairedPeer(endpointId);
    this.options.getTranslationGateway().cancelActiveTranslation(`peer:${endpointId}`);
    const conns = this.peerConnections.get(endpointId);
    if (conns) {
      for (const conn of conns) {
        try {
          conn.close(401n, toByteArray("unpaired"));
        } catch {
          // Ignore already closed connections
        }
      }
      this.peerConnections.delete(endpointId);
    }
    this.refreshPowerBlocker();
    return this.getStatusView();
  }

  async resetIdentity(): Promise<PeerCompanionStatusView> {
    this.cancelPairingSession("CANCELLED");
    await this.stopEndpoint();
    this.options.identityManager.resetIdentity();
    this.identityError = false;
    await this.syncLifecycleWithSettings();
    return this.getStatusView();
  }

  // --- Peer book catalog & on-demand transfer (Desktop client) ---

  getPeerBookCatalog(endpointId: string): PeerBookCatalogView {
    const peer = this.options.repository.getPairedPeer(endpointId);
    if (!peer) throw new PeerRpcClientError("NOT_FOUND");
    const cached = this.options.repository.listPeerBookCatalog(endpointId);
    return {
      endpointId: peer.endpointId,
      deviceName: peer.deviceName,
      platform: peer.platform,
      lastSyncedAt: cached.lastSyncedAt,
      books: cached.books,
    };
  }

  async refreshPeerBookCatalog(endpointId: string): Promise<PeerBookCatalogView> {
    if (this.disposed || isPeerDisabledByQualificationEnv()) {
      throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
    }
    const peer = this.options.repository.getPairedPeer(endpointId);
    if (!peer) throw new PeerRpcClientError("NOT_FOUND");

    const conn = await this.connectToPeerRpc(peer);
    try {
      const settings = this.options.identityManager.getSettings();
      const myRelay = this.endpoint && !this.endpoint.isClosed()
        ? (this.endpoint.addr().relayUrl() ?? settings.customRelayUrl)
        : settings.customRelayUrl;
      const allBooks: PeerBookCatalogItem[] = [];
      let cursor: string | undefined;
      let latestName = peer.deviceName;
      let page = 0;

      do {
        if (page > 100) break;
        const bi = await conn.openBi();
        const requestId = randomUUID();
        await writeFrame(
          bi.send,
          {
            type: "book_catalog_request",
            protocolVersion: PEER_PROTOCOL_VERSION,
            requestId,
            senderDeviceId: this.options.repository.getDeviceId(),
            senderDeviceName: settings.deviceName ?? "Windows Laptop",
            ...(myRelay ? { senderRelayUrl: myRelay } : {}),
            ...(cursor ? { cursor } : {}),
          },
          PEER_LIMITS.maxControlFrameBytes,
        );
        await bi.send.finish();

        const rawResp = await withTimeout(
          readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxSyncFrameBytes),
          PEER_LIMITS.catalogTimeoutMs,
          "PEER_TIMEOUT",
        );
        const parsed = BookCatalogResponseSchema.safeParse(rawResp);
        if (!parsed.success || parsed.data.requestId !== requestId) {
          throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
        }
        if (!parsed.data.ok) {
          if (parsed.data.errorCode === "DISABLED") throw new PeerRpcClientError("UNAUTHORIZED");
          throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
        }
        if (parsed.data.serverDeviceName && parsed.data.serverDeviceName !== latestName) {
          latestName = parsed.data.serverDeviceName;
          this.options.repository.updatePeerDeviceName(endpointId, latestName);
        }
        if (parsed.data.books) {
          allBooks.push(...parsed.data.books);
        }
        cursor = parsed.data.nextCursor;
        page += 1;
      } while (cursor);

      const syncedAt = this.now();
      this.options.repository.replacePeerBookCatalog(endpointId, allBooks, syncedAt);
      this.options.repository.updatePeerLastSeen(endpointId, syncedAt);
      return this.getPeerBookCatalog(endpointId);
    } catch (error) {
      if (error instanceof PeerRpcClientError) throw error;
      throw new PeerRpcClientError("PEER_OFFLINE");
    } finally {
      try { conn.close(0n, toByteArray("catalog_done")); } catch { /* ignore */ }
    }
  }

  async requestBookFromPeer(endpointId: string, contentHash: string): Promise<PeerBookRequestResult> {
    if (this.disposed || isPeerDisabledByQualificationEnv()) {
      throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
    }
    const peer = this.options.repository.getPairedPeer(endpointId);
    if (!peer) throw new PeerRpcClientError("NOT_FOUND");

    // Fast path: already in local library and file exists on disk
    const existing = this.options.repository.findByHash(contentHash);
    if (existing) {
      try {
        await fs.access(existing.source_path);
        return {
          outcome: "already_present",
          bookId: existing.id,
          title: existing.title,
          author: existing.author,
          filePath: existing.source_path,
        };
      } catch {
        // Local file is missing; proceed to re-download and relink while preserving reading progress.
      }
    }

    const conn = await this.connectToPeerRpc(peer);
    const receivedDir = this.getEffectiveReceivedBooksDir();
    let tempPath: string | undefined;
    try {
      const bi = await conn.openBi();
      const requestId = randomUUID();
      await writeFrame(
        bi.send,
        {
          type: "book_transfer_request",
          protocolVersion: PEER_PROTOCOL_VERSION,
          requestId,
          contentHash,
        },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await bi.send.finish();

      const rawHeader = await withTimeout(
        readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes),
        PEER_LIMITS.catalogTimeoutMs,
        "PEER_TIMEOUT",
      );

      const errParsed = BookTransferErrorSchema.safeParse(rawHeader);
      if (errParsed.success) {
        throw mapBookTransferError(errParsed.data.code);
      }

      const startParsed = BookTransferStartSchema.safeParse(rawHeader);
      if (!startParsed.success || startParsed.data.requestId !== requestId || startParsed.data.contentHash !== contentHash) {
        throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
      }

      const { fileSizeBytes, title, author, packageId } = startParsed.data;
      if (fileSizeBytes <= 0 || fileSizeBytes > PEER_LIMITS.maxBookTransferBytes) {
        throw new PeerRpcClientError("QUOTA_EXCEEDED");
      }

      await fs.mkdir(receivedDir, { recursive: true });
      tempPath = path.join(receivedDir, `.leaf-transfer-${randomUUID()}.part`);
      const handle = await fs.open(tempPath, "w");
      const hash = createHash("sha256");
      const deadline = Date.now() + PEER_LIMITS.bookTransferTimeoutMs;
      let remaining = fileSizeBytes;
      try {
        while (remaining > 0) {
          const leftMs = deadline - Date.now();
          if (leftMs <= 0) throw new PeerRpcClientError("PEER_TIMEOUT");
          const want = Math.min(remaining, PEER_LIMITS.bookTransferChunkBytes);
          const rawChunk = await withTimeout(bi.recv.readExact(want), leftMs, "PEER_TIMEOUT");
          const chunk = Buffer.from(rawChunk);
          if (chunk.byteLength !== want) {
            throw new PeerRpcClientError("SOURCE_UNREADABLE");
          }
          hash.update(chunk);
          await handle.write(chunk);
          remaining -= chunk.byteLength;
        }
      } finally {
        await handle.close();
      }

      const actualHash = hash.digest("hex");
      if (actualHash !== contentHash) {
        throw new PeerRpcClientError("SOURCE_CHANGED");
      }

      const imported = await finalizeReceivedEpubFile({
        tempFilePath: tempPath,
        receivedBooksDir: receivedDir,
        contentHash,
        suggestedTitle: title,
        suggestedAuthor: author,
        suggestedPackageId: packageId,
        repository: this.options.repository,
      });
      tempPath = undefined; // Moved or cleaned up by finalizeReceivedEpubFile
      this.options.repository.updatePeerLastSeen(endpointId, this.now());
      this.options.onSyncApplied?.();
      return imported;
    } catch (error) {
      if (error instanceof PeerRpcClientError) throw error;
      if (error instanceof ReceivedEpubError) throw new PeerRpcClientError(error.code);
      throw new PeerRpcClientError("PEER_OFFLINE");
    } finally {
      if (tempPath) {
        await fs.unlink(tempPath).catch(() => undefined);
      }
      try { conn.close(0n, toByteArray("transfer_done")); } catch { /* ignore */ }
    }
  }

  private async connectToPeerRpc(peer: PairedPeerRecord): Promise<IrohConnectionLike> {
    try {
      await this.ensureStarted();
    } catch {
      throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
    }
    const ep = this.endpoint;
    if (!ep || ep.isClosed() || !ep.connectToPeer) {
      throw new PeerRpcClientError("SERVICE_UNAVAILABLE");
    }
    const alpnBytes = toByteArray(ALPN_RPC);
    let conn: IrohConnectionLike;
    try {
      conn = await withTimeout(
        ep.connectToPeer(peer.endpointId, peer.relayUrlHint ?? null, alpnBytes),
        PEER_LIMITS.connectTimeoutMs,
        "PEER_TIMEOUT",
      );
    } catch (firstErr) {
      if (!peer.relayUrlHint) {
        throw firstErr instanceof PeerRpcClientError ? firstErr : new PeerRpcClientError("PEER_OFFLINE");
      }
      try {
        conn = await withTimeout(
          ep.connectToPeer(peer.endpointId, null, alpnBytes),
          PEER_LIMITS.connectTimeoutMs,
          "PEER_TIMEOUT",
        );
      } catch (secondErr) {
        throw secondErr instanceof PeerRpcClientError ? secondErr : new PeerRpcClientError("PEER_OFFLINE");
      }
    }
    if (conn.remoteId().toString() !== peer.endpointId) {
      try { conn.close(401n, toByteArray("endpoint_mismatch")); } catch { /* ignore */ }
      throw new PeerRpcClientError("UNAUTHORIZED");
    }
    return conn;
  }

  // --- Pending sync resolution actions (invoked from Desktop UI) ---

  resolveFreshImportPrompt(bookId: string, applyRemote: boolean): PendingSyncItems {
    const idx = this.pendingSync.freshImportPrompts.findIndex((p) => p.bookId === bookId);
    if (idx < 0) return this.pendingSync;
    const prompt = this.pendingSync.freshImportPrompts.splice(idx, 1)[0];
    if (applyRemote) {
      this.options.repository.applySyncedLocation(
        prompt.bookId,
        prompt.remoteLocation,
        prompt.remoteProgress,
        prompt.remotePositionUpdatedAt,
        prompt.remotePositionUpdatedBy,
        prompt.remoteLastOpenedAt,
      );
    } else {
      this.options.repository.markPositionKeepFresh(prompt.bookId, this.now());
    }
    this.options.onSyncApplied?.();
    return this.pendingSync;
  }

  resolveLegacyConflict(bookId: string, choice: "local" | "remote"): PendingSyncItems {
    const idx = this.pendingSync.legacyConflicts.findIndex((c) => c.bookId === bookId);
    if (idx < 0) return this.pendingSync;
    const conflict = this.pendingSync.legacyConflicts.splice(idx, 1)[0];
    if (choice === "remote") {
      this.options.repository.applySyncedLocation(
        conflict.bookId,
        conflict.remoteLocation,
        conflict.remoteProgress,
        Math.max(conflict.remotePositionUpdatedAt, this.now()),
        this.options.repository.getDeviceId(),
        conflict.remoteLastOpenedAt,
      );
    } else {
      this.options.repository.stampLegacyPositionOwner(conflict.bookId, this.now());
    }
    this.options.onSyncApplied?.();
    return this.pendingSync;
  }

  resolveEditionCandidate(localBookId: string, apply: boolean): PendingSyncItems {
    const idx = this.pendingSync.editionMatchCandidates.findIndex((c) => c.localBookId === localBookId);
    if (idx < 0) return this.pendingSync;
    const candidate = this.pendingSync.editionMatchCandidates.splice(idx, 1)[0];
    if (apply) {
      this.options.repository.applySyncedLocation(
        candidate.localBookId,
        candidate.portableLocation,
        candidate.remoteProgress,
        Math.max(candidate.remotePositionUpdatedAt, this.now()),
        this.options.repository.getDeviceId(),
        candidate.remoteLastOpenedAt,
      );
      this.options.onSyncApplied?.();
    }
    return this.pendingSync;
  }

  resolveActiveSessionUpdate(bookId: string, jumpToRemote: boolean): PositionApplyAction | undefined {
    const idx = this.pendingSync.activeSessionUpdates.findIndex((u) => u.bookId === bookId);
    if (idx < 0) return undefined;
    const update = this.pendingSync.activeSessionUpdates.splice(idx, 1)[0];
    if (jumpToRemote) {
      this.options.repository.applySyncedLocation(
        update.bookId,
        update.location,
        update.overallProgress,
        update.positionUpdatedAt,
        update.positionUpdatedBy,
        update.mergedLastOpenedAt,
      );
      this.options.onSyncApplied?.();
      return update;
    }
    this.options.repository.markPositionKeepFresh(update.bookId, this.now());
    return undefined;
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    this.unsubscribeBattery?.();
    this.unsubscribeBattery = undefined;
    this.releasePowerBlocker();
    this.cancelPairingSession("CANCELLED");
    await Promise.race([this.stopEndpoint(), new Promise((r) => setTimeout(r, 2_000))]);
  }

  // --- Internal endpoint lifecycle ---

  private async ensureStarted(): Promise<void> {
    if (this.endpoint && !this.endpoint.isClosed()) return;
    if (this.startingPromise) {
      await this.startingPromise;
      return;
    }
    this.startingPromise = (async () => {
      try {
        const identity = this.options.identityManager.getOrCreateIdentity();
        this.identityError = false;
        const settings = this.options.identityManager.getSettings();
        const ep = await this.endpointFactory({
          secretKeyBytes: identity.secretKeyBytes,
          alpns: [toByteArray(ALPN_PAIR), toByteArray(ALPN_RPC)],
          customRelayUrl: settings.customRelayUrl,
        });
        identity.secretKeyBytes.fill(0);
        if (this.disposed) {
          await ep.close();
          return;
        }
        this.endpoint = ep;
        this.endpointId = ep.id().toString();
        this.startAcceptLoop(ep);
      } catch (error) {
        this.identityError = true;
        throw error;
      } finally {
        this.startingPromise = undefined;
      }
    })();
    await this.startingPromise;
  }

  private async stopEndpoint(): Promise<void> {
    this.releasePowerBlocker();
    for (const [peerId, conns] of this.peerConnections) {
      this.options.getTranslationGateway().cancelActiveTranslation(`peer:${peerId}`);
      for (const conn of conns) {
        try { conn.close(0n, toByteArray("shutdown")); } catch { /* ignore */ }
      }
    }
    this.peerConnections.clear();
    const ep = this.endpoint;
    this.endpoint = undefined;
    if (ep && !ep.isClosed()) {
      try { await ep.close(); } catch { /* ignore */ }
    }
  }

  private startAcceptLoop(ep: IrohEndpointLike): void {
    if (this.acceptLoopRunning) return;
    this.acceptLoopRunning = true;
    void (async () => {
      try {
        while (!this.disposed && this.endpoint === ep && !ep.isClosed()) {
          const incoming = await ep.acceptNext();
          if (!incoming) break;
          void this.handleIncoming(incoming);
        }
      } catch {
        // Endpoint closed or shut down
      } finally {
        this.acceptLoopRunning = false;
      }
    })();
  }

  private async handleIncoming(incoming: IrohIncomingLike): Promise<void> {
    let conn: IrohConnectionLike | undefined;
    try {
      const accepting = await incoming.accept();
      const alpn = Buffer.from(await accepting.alpn()).toString("utf8");
      conn = await accepting.connect();
      const remoteEndpointId = conn.remoteId().toString();
      if (alpn === ALPN_PAIR) {
        await this.handlePairingConnection(conn, remoteEndpointId);
      } else if (alpn === ALPN_RPC) {
        await this.handleRpcConnection(conn, remoteEndpointId);
      } else {
        conn.close(400n, toByteArray("unknown_alpn"));
      }
    } catch {
      try { conn?.close(500n, toByteArray("handshake_error")); } catch { /* ignore */ }
    }
  }

  // --- Pairing ALPN (leaf-pair/v1) ---

  private async handlePairingConnection(conn: IrohConnectionLike, remoteEndpointId: string): Promise<void> {
    const active = this.activePairing;
    const rejectAndClose = async (code: PairRejectCode): Promise<void> => {
      try {
        const bi = await Promise.race([conn.acceptBi(), new Promise<never>((_, rej) => setTimeout(() => rej(new Error("timeout")), 2_000))]);
        await writeFrame(bi.send, { type: "pair_reject", protocolVersion: PEER_PROTOCOL_VERSION, code }, PEER_LIMITS.maxControlFrameBytes);
        await bi.send.finish();
      } catch { /* ignore */ }
      try { conn.close(403n, toByteArray(code)); } catch { /* ignore */ }
    };

    if (!active) {
      await rejectAndClose("PAIRING_CLOSED");
      return;
    }
    if (this.now() > active.expiresAt) {
      this.cancelPairingSession("PAIRING_EXPIRED");
      await rejectAndClose("PAIRING_EXPIRED");
      return;
    }
    if (active.failedAttempts >= PEER_LIMITS.pairingMaxFailedAttempts) {
      this.cancelPairingSession("PAIRING_RATE_LIMITED");
      await rejectAndClose("PAIRING_RATE_LIMITED");
      return;
    }
    if (active.inFlight) {
      await rejectAndClose("PAIRING_BUSY");
      return;
    }

    active.inFlight = true;
    try {
      const bi = await conn.acceptBi();
      const rawInit = await readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);
      const parsedInit = PairInitMessageSchema.safeParse(rawInit);
      if (!parsedInit.success) {
        active.failedAttempts += 1;
        await writeFrame(bi.send, { type: "pair_reject", protocolVersion: PEER_PROTOCOL_VERSION, code: "PROTOCOL_MISMATCH" }, PEER_LIMITS.maxControlFrameBytes);
        await bi.send.finish();
        if (active.failedAttempts >= PEER_LIMITS.pairingMaxFailedAttempts) this.cancelPairingSession("PAIRING_RATE_LIMITED");
        return;
      }

      const desktopEndpointId = this.endpointId!;
      const expectedInitiator = computeInitiatorProof(active.secret, remoteEndpointId, desktopEndpointId);
      if (!verifyHexProofConstantTime(expectedInitiator, parsedInit.data.initiatorProof)) {
        active.failedAttempts += 1;
        await writeFrame(bi.send, { type: "pair_reject", protocolVersion: PEER_PROTOCOL_VERSION, code: "PAIRING_INVALID_PROOF" }, PEER_LIMITS.maxControlFrameBytes);
        await bi.send.finish();
        if (active.failedAttempts >= PEER_LIMITS.pairingMaxFailedAttempts) this.cancelPairingSession("PAIRING_RATE_LIMITED");
        return;
      }

      const responderProof = computeResponderProof(active.secret, desktopEndpointId, remoteEndpointId);
      const settings = this.options.identityManager.getSettings();
      await writeFrame(
        bi.send,
        {
          type: "pair_challenge",
          protocolVersion: PEER_PROTOCOL_VERSION,
          deviceId: this.options.repository.getDeviceId(),
          deviceName: settings.deviceName ?? "Windows Laptop",
          platform: "windows",
          responderProof,
        },
        PEER_LIMITS.maxControlFrameBytes,
      );

      const sas = derivePairingSas(active.secret, remoteEndpointId, desktopEndpointId);
      active.sas = sas;
      active.peerDeviceName = parsedInit.data.deviceName;
      active.peerPlatform = parsedInit.data.platform;
      active.peerEndpointId = remoteEndpointId;
      this.lastPairingView = {
        state: "awaiting_confirmation",
        sas,
        peerDeviceName: parsedInit.data.deviceName,
        peerPlatform: parsedInit.data.platform,
        peerEndpointId: remoteEndpointId,
        expiresAt: active.expiresAt,
      };

      const localConfirmPromise = new Promise<boolean>((resolve) => {
        active.resolveLocalConfirm = resolve;
      });
      const remoteConfirmPromise = (async (): Promise<boolean> => {
        try {
          const rawConfirm = await readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);
          const parsedConfirm = PairConfirmMessageSchema.safeParse(rawConfirm);
          return parsedConfirm.success && parsedConfirm.data.accepted;
        } catch {
          return false;
        }
      })();

      const localAccepted = await localConfirmPromise;
      await writeFrame(
        bi.send,
        { type: "pair_confirm", protocolVersion: PEER_PROTOCOL_VERSION, accepted: localAccepted },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await bi.send.finish();
      const remoteAccepted = await remoteConfirmPromise;

      if (localAccepted && remoteAccepted && this.activePairing === active) {
        const ts = this.now();
        this.options.repository.upsertPairedPeer({
          endpointId: remoteEndpointId,
          deviceId: parsedInit.data.deviceId,
          deviceName: parsedInit.data.deviceName,
          platform: parsedInit.data.platform,
          pairedAt: ts,
          lastSeenAt: ts,
          credentialSyncEnabled: false,
        });
        clearTimeout(active.expiryTimer);
        active.secret.fill(0);
        this.activePairing = undefined;
        // If no companion feature was enabled yet, turn on library sync so the newly paired device works immediately.
        const currentSettings = this.options.identityManager.getSettings();
        if (!currentSettings.librarySyncEnabled && !currentSettings.remoteOllamaEnabled && !currentSettings.remoteAnkiEnabled) {
          this.options.identityManager.updateSettings({ librarySyncEnabled: true });
        }
        this.lastPairingView = {
          state: "completed",
          peerDeviceName: parsedInit.data.deviceName,
          peerEndpointId: remoteEndpointId,
        };
        this.refreshPowerBlocker();
      } else {
        this.cancelPairingSession("PAIRING_REJECTED");
      }
    } catch {
      if (this.activePairing === active) {
        active.inFlight = false;
      }
    } finally {
      if (this.activePairing === active) {
        active.inFlight = false;
      }
      try { conn.close(0n, toByteArray("pair_done")); } catch { /* ignore */ }
    }
  }

  // --- Operational RPC ALPN (leaf-rpc/v1) ---

  private async handleRpcConnection(conn: IrohConnectionLike, remoteEndpointId: string): Promise<void> {
    // Verify TLS-authenticated EndpointId BEFORE reading any stream bytes.
    const paired = this.options.repository.getPairedPeer(remoteEndpointId);
    if (!paired) {
      conn.close(401n, toByteArray("unauthorized"));
      return;
    }
    this.options.repository.updatePeerLastSeen(remoteEndpointId, this.now());

    let peerSet = this.peerConnections.get(remoteEndpointId);
    if (!peerSet) {
      peerSet = new Set();
      this.peerConnections.set(remoteEndpointId, peerSet);
    }
    peerSet.add(conn);

    try {
      while (!this.disposed && this.options.repository.getPairedPeer(remoteEndpointId)) {
        const bi = await conn.acceptBi();
        const activeCount = this.activeStreamsByPeer.get(remoteEndpointId) ?? 0;
        if (activeCount >= PEER_LIMITS.maxConcurrentStreamsPerPeer) {
          void this.sendRpcErrorAndFinish(bi.send, undefined, "RATE_LIMITED");
          continue;
        }
        this.activeStreamsByPeer.set(remoteEndpointId, activeCount + 1);
        void this.handleRpcStream(remoteEndpointId, bi).finally(() => {
          const remaining = (this.activeStreamsByPeer.get(remoteEndpointId) ?? 1) - 1;
          if (remaining <= 0) this.activeStreamsByPeer.delete(remoteEndpointId);
          else this.activeStreamsByPeer.set(remoteEndpointId, remaining);
        });
      }
    } catch {
      // Connection closed
    } finally {
      peerSet.delete(conn);
      if (peerSet.size === 0) this.peerConnections.delete(remoteEndpointId);
      this.options.getTranslationGateway().cancelActiveTranslation(`peer:${remoteEndpointId}`);
    }
  }

  private async handleRpcStream(remoteEndpointId: string, bi: IrohBiStreamLike): Promise<void> {
    // Peek 4-byte length header and validate against maxSyncFrameBytes before allocating!
    let rawRequest: unknown;
    try {
      const header = Uint8Array.from(await bi.recv.readExact(4));
      const length = readFrameLengthHeader(header, PEER_LIMITS.maxSyncFrameBytes);
      const body = Uint8Array.from(await bi.recv.readExact(length));
      rawRequest = decodeUtf8JsonPayload(body, PEER_LIMITS.maxSyncFrameBytes);
      // Enforce tighter 64 KiB cap for non-sync frames
      if (
        typeof rawRequest === "object"
        && rawRequest !== null
        && (rawRequest as { type?: unknown }).type !== "sync_request"
        && length > PEER_LIMITS.maxControlFrameBytes
      ) {
        await this.sendRpcErrorAndFinish(bi.send, undefined, "FRAME_TOO_LARGE");
        return;
      }
    } catch (error) {
      const code: RpcErrorCode = error instanceof FrameDecodeError && error.code === "FRAME_TOO_LARGE"
        ? "FRAME_TOO_LARGE"
        : "INVALID_REQUEST";
      await this.sendRpcErrorAndFinish(bi.send, undefined, code);
      return;
    }

    const parsed = RpcRequestSchema.safeParse(rawRequest);
    if (!parsed.success) {
      await this.sendRpcErrorAndFinish(bi.send, undefined, "INVALID_REQUEST");
      return;
    }

    const req = parsed.data;
    const settings = this.options.identityManager.getSettings();
    this.options.repository.updatePeerLastSeen(remoteEndpointId, this.now());

    switch (req.type) {
      case "status_request": {
        const ollamaStatus = settings.remoteOllamaEnabled
          ? await Promise.race([
              this.options.getTranslationGateway().getDetailedStatus(),
              new Promise<{ state: "unavailable"; pinOwner: "none" }>((resolve) =>
                setTimeout(() => resolve({ state: "unavailable", pinOwner: "none" }), 1_500),
              ),
            ])
          : undefined;
        await writeFrame(
          bi.send,
          {
            type: "status_response",
            protocolVersion: PEER_PROTOCOL_VERSION,
            requestId: req.requestId,
            serverDeviceId: this.options.repository.getDeviceId(),
            serverDeviceName: settings.deviceName ?? "Windows Laptop",
            serverNowMs: this.now(),
            capabilities: {
              librarySync: settings.librarySyncEnabled,
              credentialSync: settings.librarySyncEnabled && settings.credentialSyncEnabled,
              remoteOllama: settings.remoteOllamaEnabled,
              remoteAnki: settings.remoteAnkiEnabled && Boolean(this.options.getAnkiService?.()),
              bookTransfer: settings.librarySyncEnabled,
            },
            ...(ollamaStatus ? { ollamaStatus } : {}),
          },
          PEER_LIMITS.maxControlFrameBytes,
        );
        await bi.send.finish();
        return;
      }

      case "sync_request": {
        if (!settings.librarySyncEnabled) {
          await this.sendRpcErrorAndFinish(bi.send, req.requestId, "DISABLED");
          return;
        }
        await this.handleSyncRequest(remoteEndpointId, req, bi.send, settings);
        return;
      }

      case "book_catalog_request": {
        await this.handleBookCatalogRequest(remoteEndpointId, req, bi.send, settings);
        return;
      }

      case "book_transfer_request": {
        await this.handleBookTransferRequest(req, bi.send, settings);
        return;
      }

      case "ollama_load_request": {
        if (!settings.remoteOllamaEnabled) {
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "HOST_DISABLED",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
          await bi.send.finish();
          return;
        }
        try {
          // Do not abort bounded 25m load if peer disconnects mid-load (E08 §4.1).
          await this.options.getTranslationGateway().load(`peer:${remoteEndpointId}`);
          const status = await this.options.getTranslationGateway().getDetailedStatus();
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: true,
              status,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        } catch (error) {
          const code = error instanceof TranslationFailure ? error.code : "load_failed";
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: code,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        }
        await bi.send.finish();
        return;
      }

      case "ollama_unload_request": {
        if (!settings.remoteOllamaEnabled) {
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "HOST_DISABLED",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
          await bi.send.finish();
          return;
        }
        try {
          await this.options.getTranslationGateway().unload();
          const status = await this.options.getTranslationGateway().getDetailedStatus();
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: true,
              status,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        } catch (error) {
          const code = error instanceof TranslationFailure ? error.code : "service_error";
          await writeFrame(
            bi.send,
            {
              type: "ollama_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: code,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        }
        await bi.send.finish();
        return;
      }

      case "ollama_translate_request": {
        await this.handleRemoteTranslateRequest(remoteEndpointId, req.requestId, req.text, bi, settings);
        return;
      }

      case "anki_status_request": {
        const ankiService = this.options.getAnkiService?.();
        if (!settings.remoteAnkiEnabled || !ankiService) {
          await writeFrame(
            bi.send,
            {
              type: "anki_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "HOST_DISABLED",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
          await bi.send.finish();
          return;
        }
        try {
          const status = ankiService.getStatus(20);
          await writeFrame(
            bi.send,
            {
              type: "anki_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: true,
              activeDeckId: status.activeDeckId,
              profiles: status.profiles,
              jobs: status.jobs,
            },
            PEER_LIMITS.maxSyncFrameBytes,
          );
        } catch {
          await writeFrame(
            bi.send,
            {
              type: "anki_status_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "SERVICE_ERROR",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        }
        await bi.send.finish();
        return;
      }

      case "anki_submit_request": {
        const ankiService = this.options.getAnkiService?.();
        if (!settings.remoteAnkiEnabled || !ankiService) {
          await writeFrame(
            bi.send,
            {
              type: "anki_submit_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "HOST_DISABLED",
              errorMessage: "Enable 'Host remote Anki cards' in Windows Leaf Settings -> Connected Devices.",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
          await bi.send.finish();
          return;
        }
        try {
          const job = ankiService.submitWord({
            word: req.word,
            context: req.context ?? null,
            notes: req.notes ?? null,
            deckId: req.deckId,
            tags: req.tags,
            allowDuplicate: req.allowDuplicate,
            source: req.source ?? "Leaf Android",
            requestId: req.idempotencyKey,
          });
          await writeFrame(
            bi.send,
            {
              type: "anki_submit_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: true,
              job,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        } catch (error) {
          const code = error instanceof AnkiServiceError ? error.code : "SERVICE_ERROR";
          const message = error instanceof Error ? error.message.slice(0, 400) : "Could not submit word to Anki.";
          await writeFrame(
            bi.send,
            {
              type: "anki_submit_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: code,
              errorMessage: message,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        }
        await bi.send.finish();
        return;
      }

      case "anki_retry_request": {
        const ankiService = this.options.getAnkiService?.();
        if (!settings.remoteAnkiEnabled || !ankiService) {
          await writeFrame(
            bi.send,
            {
              type: "anki_retry_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: "HOST_DISABLED",
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
          await bi.send.finish();
          return;
        }
        try {
          const job = ankiService.retryJob(req.jobId);
          await writeFrame(
            bi.send,
            {
              type: "anki_retry_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: true,
              job,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        } catch (error) {
          const code = error instanceof AnkiServiceError ? error.code : "SERVICE_ERROR";
          const message = error instanceof Error ? error.message.slice(0, 400) : "Could not retry Anki job.";
          await writeFrame(
            bi.send,
            {
              type: "anki_retry_response",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId: req.requestId,
              ok: false,
              errorCode: code,
              errorMessage: message,
            },
            PEER_LIMITS.maxControlFrameBytes,
          );
        }
        await bi.send.finish();
        return;
      }
    }
  }

  private async handleBookCatalogRequest(
    remoteEndpointId: string,
    req: Extract<ReturnType<typeof RpcRequestSchema.parse>, { type: "book_catalog_request" }>,
    send: IrohSendStreamLike,
    settings: PeerCompanionSettings,
  ): Promise<void> {
    if (req.senderRelayUrl) {
      this.options.repository.updatePeerLastSeen(remoteEndpointId, this.now(), req.senderRelayUrl);
    }
    if (req.senderDeviceName) {
      this.options.repository.updatePeerDeviceName(remoteEndpointId, req.senderDeviceName);
    }
    if (!settings.librarySyncEnabled) {
      await writeFrame(
        send,
        {
          type: "book_catalog_response",
          protocolVersion: PEER_PROTOCOL_VERSION,
          requestId: req.requestId,
          ok: false,
          errorCode: "DISABLED",
        },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await send.finish();
      return;
    }

    const allBooks = this.options.repository.listLocalCatalogBooks();
    const startOffset = req.cursor ? Math.max(0, Number.parseInt(req.cursor, 10) || 0) : 0;
    const slice = allBooks.slice(startOffset, startOffset + PEER_LIMITS.maxCatalogBatchBooks);
    const nextOffset = startOffset + slice.length;
    const nextCursor = nextOffset < allBooks.length ? String(nextOffset) : undefined;

    const books: PeerBookCatalogItem[] = await Promise.all(
      slice.map(async (entry) => {
        try {
          const stat = await fs.stat(entry.sourcePath);
          const readable = stat.isFile() && stat.size > 0 && stat.size <= PEER_LIMITS.maxBookTransferBytes;
          return {
            ...entry.item,
            ...(readable ? { fileSizeBytes: stat.size } : {}),
            available: readable,
          };
        } catch {
          return {
            ...entry.item,
            available: false,
          };
        }
      }),
    );

    await writeFrame(
      send,
      {
        type: "book_catalog_response",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: req.requestId,
        ok: true,
        serverDeviceId: this.options.repository.getDeviceId(),
        serverDeviceName: settings.deviceName ?? "Windows Laptop",
        serverPlatform: "windows",
        books,
        ...(nextCursor ? { nextCursor } : {}),
      },
      PEER_LIMITS.maxSyncFrameBytes,
    );
    await send.finish();
  }

  private async handleBookTransferRequest(
    req: Extract<ReturnType<typeof RpcRequestSchema.parse>, { type: "book_transfer_request" }>,
    send: IrohSendStreamLike,
    settings: PeerCompanionSettings,
  ): Promise<void> {
    const sendError = async (code: BookTransferErrorCode): Promise<void> => {
      try {
        await writeFrame(
          send,
          {
            type: "book_transfer_error",
            protocolVersion: PEER_PROTOCOL_VERSION,
            requestId: req.requestId,
            code,
          },
          PEER_LIMITS.maxControlFrameBytes,
        );
        await send.finish();
      } catch {
        // Ignore closed stream
      }
    };

    if (!settings.librarySyncEnabled) {
      await sendError("DISABLED");
      return;
    }

    const book = this.options.repository.findByHash(req.contentHash);
    if (!book) {
      await sendError("NOT_FOUND");
      return;
    }

    let stat: Awaited<ReturnType<typeof fs.stat>>;
    try {
      stat = await fs.stat(book.source_path);
    } catch {
      await sendError("SOURCE_UNREADABLE");
      return;
    }
    if (!stat.isFile() || stat.size <= 0) {
      await sendError("SOURCE_UNREADABLE");
      return;
    }
    if (stat.size > PEER_LIMITS.maxBookTransferBytes) {
      await sendError("TOO_LARGE");
      return;
    }

    // Stream-verify SHA-256 before announcing start so we never transmit modified/corrupt bytes
    let handle: Awaited<ReturnType<typeof fs.open>> | undefined;
    try {
      handle = await fs.open(book.source_path, "r");
      const verifyBuf = Buffer.allocUnsafe(PEER_LIMITS.bookTransferChunkBytes);
      const hash = createHash("sha256");
      let totalVerified = 0;
      let offset = 0;
      while (offset < stat.size) {
        const toRead = Math.min(verifyBuf.byteLength, stat.size - offset);
        const { bytesRead } = await handle.read(verifyBuf, 0, toRead, offset);
        if (bytesRead <= 0) break;
        hash.update(verifyBuf.subarray(0, bytesRead));
        offset += bytesRead;
        totalVerified += bytesRead;
      }
      if (totalVerified !== stat.size || hash.digest("hex") !== book.content_hash) {
        await sendError("SOURCE_UNREADABLE");
        return;
      }

      await writeFrame(
        send,
        {
          type: "book_transfer_start",
          protocolVersion: PEER_PROTOCOL_VERSION,
          requestId: req.requestId,
          contentHash: book.content_hash,
          title: book.title || "Untitled book",
          author: book.author || "",
          ...(book.package_id ? { packageId: book.package_id } : {}),
          fileSizeBytes: stat.size,
          fileName: sanitizeReceivedEpubFileName(book.title, book.content_hash),
        },
        PEER_LIMITS.maxControlFrameBytes,
      );

      let sendOffset = 0;
      while (sendOffset < stat.size) {
        const toRead = Math.min(verifyBuf.byteLength, stat.size - sendOffset);
        const { bytesRead } = await handle.read(verifyBuf, 0, toRead, sendOffset);
        if (bytesRead <= 0) {
          throw new Error("Unexpected EOF while streaming EPUB");
        }
        await send.writeAll(Array.from(verifyBuf.subarray(0, bytesRead)));
        sendOffset += bytesRead;
      }
      await send.finish();
    } catch {
      try { await send.reset(500n); } catch { /* ignore */ }
    } finally {
      await handle?.close().catch(() => undefined);
    }
  }

  private async handleSyncRequest(
    remoteEndpointId: string,
    req: Extract<ReturnType<typeof RpcRequestSchema.parse>, { type: "sync_request" }>,
    send: IrohSendStreamLike,
    settings: PeerCompanionSettings,
  ): Promise<void> {
    const localNowMs = this.now();
    if (req.books.length > 0) {
      this.options.repository.mergeSyncEntriesIntoPeerCatalog(remoteEndpointId, req.books, localNowMs);
    }
    const localBooks = this.options.repository.listSyncBooks();
    const localSettings = this.options.repository.getSyncedSettingsBundle();
    const credentialSyncBothEnabled = settings.credentialSyncEnabled && req.includeCredentials;
    const localCredentials = credentialSyncBothEnabled ? this.collectLocalCredentialStates() : undefined;

    const plan = buildSyncReconciliationPlan({
      localNowMs,
      peerNowMs: req.senderNowMs,
      activeOpenBookId: this.options.getActiveOpenBookId?.(),
      localBooks,
      remoteBooks: req.books,
      localSettings: req.includeSettings ? localSettings : undefined,
      remoteSettings: req.includeSettings ? req.settings : undefined,
      credentialSyncBothEnabled,
      localCredentials,
      remoteCredentials: credentialSyncBothEnabled ? req.credentials : undefined,
    });

    let mutated = false;
    if (!plan.clockSkewBlocked) {
      for (const action of plan.positionsToApply) {
        this.options.repository.applySyncedLocation(
          action.bookId,
          action.location,
          action.overallProgress,
          action.positionUpdatedAt,
          action.positionUpdatedBy,
          action.mergedLastOpenedAt,
        );
        mutated = true;
      }
      for (const openedOnly of plan.lastOpenedOnlyUpdates) {
        this.options.repository.markOpened(openedOnly.bookId, openedOnly.mergedLastOpenedAt);
      }
      if (plan.settingsToApply) {
        const fonts = (await this.options.getFontManager()?.list()) ?? [];
        const installedMatch = fonts.some((f) => f.installed && f.family === plan.settingsToApply!.preferredFontFamily);
        const resolvedFont = installedMatch ? plan.settingsToApply.preferredFontFamily : DEFAULT_FONT.family;
        this.options.repository.applySyncedSettings(plan.settingsToApply, resolvedFont);
        mutated = true;
      }
      if (credentialSyncBothEnabled && plan.credentialActions.length > 0) {
        this.applyCredentialSyncActions(plan.credentialActions);
        mutated = true;
      }
    }

    this.pendingSync = {
      freshImportPrompts: plan.freshImportPrompts,
      legacyConflicts: plan.legacyConflicts,
      editionMatchCandidates: plan.editionMatchCandidates,
      activeSessionUpdates: plan.activeSessionUpdates,
      lastSyncAt: localNowMs,
      lastSyncSkippedCount: plan.skippedRemoteOnlyCount,
      clockSkewWarningMs: plan.clockSkewBlocked ? plan.clockSkewMs : null,
    };
    if (mutated) {
      this.options.onSyncApplied?.();
    }

    // Build paginated response (up to 200 books per frame, <= 512 KiB).
    const allLocalBooks = this.options.repository.listSyncBooks().map((b) => b.entry);
    const startOffset = req.cursor ? Math.max(0, Number.parseInt(req.cursor, 10) || 0) : 0;
    const pageBooks: SyncBookEntry[] = allLocalBooks.slice(startOffset, startOffset + PEER_LIMITS.maxSyncBatchBooks);
    const nextOffset = startOffset + pageBooks.length;
    const nextCursor = nextOffset < allLocalBooks.length ? String(nextOffset) : undefined;

    const outgoingCredentials = credentialSyncBothEnabled && startOffset === 0
      ? this.exportLocalCredentials()
      : undefined;

    await writeFrame(
      send,
      {
        type: "sync_response",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: req.requestId,
        serverDeviceId: this.options.repository.getDeviceId(),
        serverNowMs: this.now(),
        ...(nextCursor ? { nextCursor } : {}),
        ...(startOffset === 0 ? { settings: this.options.repository.getSyncedSettingsBundle() } : {}),
        books: pageBooks,
        ...(outgoingCredentials ? { credentials: outgoingCredentials } : {}),
        ...(plan.clockSkewBlocked ? { clockSkewBlocked: true } : {}),
        capabilities: {
          librarySync: settings.librarySyncEnabled,
          credentialSync: settings.credentialSyncEnabled,
        },
      },
      PEER_LIMITS.maxSyncFrameBytes,
    );
    await send.finish();
  }

  private async handleRemoteTranslateRequest(
    remoteEndpointId: string,
    requestId: string,
    text: string,
    bi: IrohBiStreamLike,
    settings: PeerCompanionSettings,
  ): Promise<void> {
    if (!settings.remoteOllamaEnabled) {
      await writeFrame(
        bi.send,
        {
          type: "ollama_translate_error",
          protocolVersion: PEER_PROTOCOL_VERSION,
          requestId,
          code: "HOST_DISABLED",
        },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await bi.send.finish();
      return;
    }

    const streamController = new AbortController();
    let streamDone = false;

    // Concurrently monitor BOTH send.stopped() (QUIC STOP_SENDING) and incoming cancel frame on bi.recv!
    void bi.send.stopped().then(() => {
      if (!streamDone) streamController.abort();
    }).catch(() => {
      if (!streamDone) streamController.abort();
    });

    void (async () => {
      try {
        const msg = await readFramedJsonFromStream((n) => bi.recv.readExact(n), PEER_LIMITS.maxControlFrameBytes);
        const parsedCancel = OllamaTranslateCancelSchema.safeParse(msg);
        if (parsedCancel.success && parsedCancel.data.requestId === requestId) {
          streamController.abort();
        }
      } catch {
        // EOF / normal client send finish when client doesn't send cancel
      }
    })();

    let seq = 0;
    let totalChars = 0;
    try {
      const result = await this.options.getTranslationGateway().translateStream(text, {
        origin: `peer:${remoteEndpointId}`,
        signal: streamController.signal,
        onDelta: async (delta) => {
          if (streamController.signal.aborted) throw new TranslationFailure("cancelled");
          totalChars += delta.length;
          await writeFrame(
            bi.send,
            {
              type: "ollama_translate_delta",
              protocolVersion: PEER_PROTOCOL_VERSION,
              requestId,
              seq: seq++,
              delta,
            },
            PEER_LIMITS.maxDeltaFrameBytes,
          );
        },
      });
      streamDone = true;
      await writeFrame(
        bi.send,
        {
          type: "ollama_translate_done",
          protocolVersion: PEER_PROTOCOL_VERSION,
          requestId,
          totalChars: Math.max(1, Math.min(PEER_LIMITS.maxStreamOutputChars, result.text.length)),
        },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await bi.send.finish();
    } catch (error) {
      streamDone = true;
      const code = error instanceof TranslationFailure ? error.code : "service_error";
      try {
        await writeFrame(
          bi.send,
          {
            type: "ollama_translate_error",
            protocolVersion: PEER_PROTOCOL_VERSION,
            requestId,
            code,
          },
          PEER_LIMITS.maxControlFrameBytes,
        );
        await bi.send.finish();
      } catch {
        // Peer already disconnected or reset stream
      }
    }
  }

  private collectLocalCredentialStates(): LocalCredentialState[] {
    const store = this.options.getTranslationStore();
    if (!store) return [];
    const view = store.getView();
    const metaByProvider = new Map(this.options.repository.listCredentialSyncMeta().map((m) => [m.provider, m]));
    return view.providers.map((item) => {
      const meta = metaByProvider.get(item.provider);
      return {
        provider: item.provider,
        configured: item.configured,
        unreadable: item.credentialError === true,
        versionId: meta?.versionId,
        updatedAt: meta?.updatedAt ?? 0,
        updatedBy: meta?.updatedBy,
        tombstone: meta?.tombstone ?? false,
        availability: {
          state: item.availability,
          ...(item.resetAt !== undefined ? { resetAt: item.resetAt } : {}),
        },
      };
    });
  }

  private exportLocalCredentials(): SyncCredentialEntry[] {
    const store = this.options.getTranslationStore();
    if (!store) return [];
    const deviceId = this.options.repository.getDeviceId();
    const out: SyncCredentialEntry[] = [];
    for (const provider of CLOUD_PROVIDERS) {
      let meta = this.options.repository.getCredentialSyncMeta(provider);
      let config: ReturnType<TranslationStore["getConfiguration"]>;
      try {
        config = store.getConfiguration(provider);
      } catch {
        // Never export or tombstone a provider whose local key is unreadable/invalidated!
        continue;
      }
      if (config) {
        if (!meta || meta.tombstone) {
          meta = {
            provider,
            versionId: randomUUID(),
            updatedAt: this.now(),
            updatedBy: deviceId,
            tombstone: false,
          };
          this.options.repository.upsertCredentialSyncMeta(meta);
        }
        const availability = store.getAvailability(provider);
        out.push({
          provider,
          versionId: meta.versionId,
          updatedAt: meta.updatedAt,
          updatedBy: meta.updatedBy,
          tombstone: false,
          configuration: config,
          availability,
        });
      } else if (meta && meta.tombstone) {
        out.push({
          provider,
          versionId: meta.versionId,
          updatedAt: meta.updatedAt,
          updatedBy: meta.updatedBy,
          tombstone: true,
        });
      }
    }
    return out;
  }

  private applyCredentialSyncActions(actions: ReturnType<typeof buildSyncReconciliationPlan>["credentialActions"]): void {
    const coordinator = this.options.getTranslationCoordinator();
    const store = this.options.getTranslationStore();
    if (!coordinator || !store) return;
    for (const action of actions) {
      try {
        if (action.action === "save") {
          coordinator.saveProvider(action.configuration, {
            versionId: action.versionId,
            updatedAt: action.updatedAt,
            updatedBy: action.updatedBy,
          });
          if (action.availability) {
            store.setAvailability(action.provider, action.availability);
          }
        } else if (action.action === "remove") {
          coordinator.removeProvider(action.provider, {
            versionId: action.versionId,
            updatedAt: action.updatedAt,
            updatedBy: action.updatedBy,
          });
        } else if (action.action === "update_availability") {
          const currentMeta = this.options.repository.getCredentialSyncMeta(action.provider);
          if (currentMeta && !currentMeta.tombstone && currentMeta.versionId === action.versionId) {
            store.setAvailability(action.provider, action.availability);
          }
        }
      } catch {
        // Keep other providers syncing cleanly if one storage action fails
      }
    }
  }

  private currentPairingView(): PairingSessionView {
    if (this.activePairing && this.now() > this.activePairing.expiresAt) {
      this.cancelPairingSession("PAIRING_EXPIRED");
    }
    return this.lastPairingView;
  }

  private async sendRpcErrorAndFinish(
    send: IrohSendStreamLike,
    requestId: string | undefined,
    code: RpcErrorCode,
  ): Promise<void> {
    try {
      await writeFrame(
        send,
        {
          type: "rpc_error",
          protocolVersion: PEER_PROTOCOL_VERSION,
          ...(requestId ? { requestId } : {}),
          code,
        },
        PEER_LIMITS.maxControlFrameBytes,
      );
      await send.finish();
    } catch {
      // Ignore closed stream
    }
  }

  private refreshPowerBlocker(): void {
    const adapter = this.options.powerAdapter;
    if (!adapter || this.disposed) return;
    const settings = this.options.identityManager.getSettings();
    const hostingEnabled = settings.librarySyncEnabled || settings.remoteOllamaEnabled || settings.remoteAnkiEnabled;
    const hasPairedPeers = this.options.repository.listPairedPeers().length > 0;
    const shouldBlock = settings.preventIdleSleepOnAc && hostingEnabled && hasPairedPeers && !adapter.isOnBatteryPower();
    if (shouldBlock && this.powerBlockerId === undefined) {
      this.powerBlockerId = adapter.startPreventAppSuspension();
    } else if (!shouldBlock && this.powerBlockerId !== undefined) {
      this.releasePowerBlocker();
    }
  }

  private releasePowerBlocker(): void {
    if (this.powerBlockerId !== undefined && this.options.powerAdapter) {
      try {
        this.options.powerAdapter.stopBlocker(this.powerBlockerId);
      } catch {
        // Ignore if already stopped
      }
      this.powerBlockerId = undefined;
    }
  }
}

async function writeFrame(send: IrohSendStreamLike, payload: unknown, maxFrameBytes: number): Promise<void> {
  const bytes = encodeFramedJson(payload, maxFrameBytes);
  await send.writeAll(Array.from(bytes));
}

function mapBookTransferError(code: BookTransferErrorCode): PeerRpcClientError {
  switch (code) {
    case "DISABLED":
      return new PeerRpcClientError("UNAUTHORIZED");
    case "NOT_FOUND":
      return new PeerRpcClientError("NOT_FOUND");
    case "SOURCE_UNREADABLE":
      return new PeerRpcClientError("SOURCE_UNREADABLE");
    case "TOO_LARGE":
      return new PeerRpcClientError("QUOTA_EXCEEDED");
    default:
      return new PeerRpcClientError("SERVICE_UNAVAILABLE");
  }
}

async function withTimeout<T>(promise: Promise<T>, ms: number, timeoutCode: "PEER_TIMEOUT"): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      promise,
      new Promise<never>((_resolve, reject) => {
        timer = setTimeout(() => reject(new PeerRpcClientError(timeoutCode)), ms);
      }),
    ]);
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
}
