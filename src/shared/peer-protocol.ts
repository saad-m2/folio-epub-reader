import { z } from "zod";
import { AppearanceSchema, limits, PageLayoutSchema, ReaderLocationSchema, ReaderModeSchema } from "./contracts";
import { CloudProviderSchema, ProviderConfigurationSchema } from "./translation";
import { AnkiCardJobSchema, AnkiDeckProfileSummarySchema, AnkiProfileIdSchema, AnkiTagSchema } from "./anki";

export const PEER_PROTOCOL_VERSION = 1 as const;
export const ALPN_PAIR = "leaf-pair/v1";
export const ALPN_RPC = "leaf-rpc/v1";

export const PEER_LIMITS = {
  maxControlFrameBytes: 64 * 1024,
  maxDeltaFrameBytes: 16 * 1024,
  maxSyncFrameBytes: 512 * 1024,
  maxStreamOutputChars: 20_000,
  maxSyncBatchBooks: 200,
  maxCatalogBatchBooks: 200,
  maxBookTransferBytes: 128 * 1024 * 1024,
  bookTransferChunkBytes: 64 * 1024,
  maxConcurrentStreamsPerPeer: 4,
  clockSkewThresholdMs: 60_000,
  pairingTtlMs: 180_000,
  pairingMaxFailedAttempts: 3,
  connectTimeoutMs: 10_000,
  statusTimeoutMs: 5_000,
  catalogTimeoutMs: 15_000,
  bookTransferTimeoutMs: 300_000,
  loadTimeoutMs: 120_000,
  translateTimeoutMs: 45_000,
  translateIdleChunkTimeoutMs: 15_000,
  maxDeviceNameLength: 80,
  maxRelayUrlLength: 256,
} as const;

export const ENDPOINT_ID_REGEX = /^[0-9a-f]{64}$/;
export const HEX_64_REGEX = /^[0-9a-f]{64}$/;
export const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/;
export const PAIRING_SECRET_B64U_REGEX = /^[A-Za-z0-9_-]{43}$/;

export const EndpointIdSchema = z.string().regex(ENDPOINT_ID_REGEX);
export const DeviceNameSchema = z.string().trim().min(1).max(PEER_LIMITS.maxDeviceNameLength);
export const PeerPlatformSchema = z.enum(["windows", "android"]);
export type PeerPlatform = z.infer<typeof PeerPlatformSchema>;

export const RelayUrlSchema = z
  .string()
  .min(8)
  .max(PEER_LIMITS.maxRelayUrlLength)
  .refine((value) => {
    try {
      const parsed = new URL(value);
      return parsed.protocol === "https:" && !parsed.username && !parsed.password && !/\s/.test(value);
    } catch {
      return false;
    }
  }, "Relay URL must be a valid https:// URL without credentials");

export type ParsedPairingTicket = {
  version: 1;
  desktopEndpointId: string;
  pairingSecretBase64Url: string;
  pairingSecretBytes: Uint8Array;
  relayUrlHint?: string;
};

export function encodeBase64Url(bytes: Uint8Array): string {
  return Buffer.from(bytes).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export function decodeBase64Url(input: string): Uint8Array | null {
  if (!/^[A-Za-z0-9_-]+$/.test(input)) return null;
  const padded = input.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (input.length % 4)) % 4);
  const bytes = Buffer.from(padded, "base64");
  if (encodeBase64Url(bytes) !== input) return null;
  return new Uint8Array(bytes);
}

export function formatPairingTicket(desktopEndpointId: string, pairingSecretBytes: Uint8Array, relayUrlHint?: string): string {
  if (!ENDPOINT_ID_REGEX.test(desktopEndpointId)) {
    throw new Error("Invalid desktop endpoint ID");
  }
  if (pairingSecretBytes.byteLength !== 32) {
    throw new Error("Pairing secret must be 32 bytes");
  }
  const secretB64u = encodeBase64Url(pairingSecretBytes);
  if (relayUrlHint !== undefined && relayUrlHint !== "") {
    const validated = RelayUrlSchema.safeParse(relayUrlHint);
    if (!validated.success) {
      throw new Error("Invalid relay URL hint");
    }
    return `leaf-pair:v1:${desktopEndpointId}:${secretB64u}:${validated.data}`;
  }
  return `leaf-pair:v1:${desktopEndpointId}:${secretB64u}`;
}

export function parsePairingTicket(rawTicket: string): ParsedPairingTicket | null {
  if (typeof rawTicket !== "string") return null;
  const trimmed = rawTicket.trim();
  if (trimmed.length === 0 || trimmed.length > 420) return null;
  const match = /^leaf-pair:v1:([0-9a-f]{64}):([A-Za-z0-9_-]{43})(?::([Hh][Tt][Tt][Pp][Ss]:\/\/[^\s]+))?$/.exec(trimmed);
  if (!match) return null;
  const [, desktopEndpointId, secretB64u, rawRelayUrlHint] = match;
  const relayUrlHint = rawRelayUrlHint ? `https://${rawRelayUrlHint.slice(8)}` : undefined;
  const secretBytes = decodeBase64Url(secretB64u);
  if (!secretBytes || secretBytes.byteLength !== 32) return null;
  if (relayUrlHint !== undefined) {
    if (!RelayUrlSchema.safeParse(relayUrlHint).success) return null;
  }
  return {
    version: 1,
    desktopEndpointId,
    pairingSecretBase64Url: secretB64u,
    pairingSecretBytes: secretBytes,
    ...(relayUrlHint ? { relayUrlHint } : {}),
  };
}

export type FrameErrorCode = "EMPTY_FRAME" | "FRAME_TOO_LARGE" | "TRUNCATED_FRAME" | "INVALID_UTF8" | "INVALID_JSON";

export class FrameDecodeError extends Error {
  constructor(readonly code: FrameErrorCode, message?: string) {
    super(message ?? code);
    this.name = "FrameDecodeError";
  }
}

export function encodeFramedJson(payload: unknown, maxFrameBytes: number): Uint8Array {
  const json = JSON.stringify(payload);
  const body = Buffer.from(json, "utf8");
  if (body.byteLength === 0) {
    throw new FrameDecodeError("EMPTY_FRAME");
  }
  if (body.byteLength > maxFrameBytes) {
    throw new FrameDecodeError("FRAME_TOO_LARGE", `Frame size ${body.byteLength} exceeds limit ${maxFrameBytes}`);
  }
  const frame = Buffer.allocUnsafe(4 + body.byteLength);
  frame.writeUInt32BE(body.byteLength, 0);
  body.copy(frame, 4);
  return new Uint8Array(frame);
}

export function readFrameLengthHeader(header: Uint8Array, maxFrameBytes: number): number {
  if (header.byteLength !== 4) {
    throw new FrameDecodeError("TRUNCATED_FRAME", "Frame header must be exactly 4 bytes");
  }
  const length = ((header[0] << 24) | (header[1] << 16) | (header[2] << 8) | header[3]) >>> 0;
  if (length === 0) {
    throw new FrameDecodeError("EMPTY_FRAME");
  }
  if (length > maxFrameBytes) {
    throw new FrameDecodeError("FRAME_TOO_LARGE", `Frame length ${length} exceeds limit ${maxFrameBytes}`);
  }
  return length;
}

export function decodeUtf8JsonPayload(body: Uint8Array, maxFrameBytes: number): unknown {
  if (body.byteLength === 0) {
    throw new FrameDecodeError("EMPTY_FRAME");
  }
  if (body.byteLength > maxFrameBytes) {
    throw new FrameDecodeError("FRAME_TOO_LARGE");
  }
  let text: string;
  try {
    text = new TextDecoder("utf-8", { fatal: true }).decode(body);
  } catch {
    throw new FrameDecodeError("INVALID_UTF8");
  }
  try {
    return JSON.parse(text);
  } catch {
    throw new FrameDecodeError("INVALID_JSON");
  }
}

export function decodeFramedJson(frame: Uint8Array, maxFrameBytes: number): unknown {
  if (frame.byteLength < 4) {
    throw new FrameDecodeError("TRUNCATED_FRAME");
  }
  const length = readFrameLengthHeader(frame.subarray(0, 4), maxFrameBytes);
  if (frame.byteLength !== 4 + length) {
    throw new FrameDecodeError("TRUNCATED_FRAME", `Expected ${4 + length} bytes, got ${frame.byteLength}`);
  }
  return decodeUtf8JsonPayload(frame.subarray(4), maxFrameBytes);
}

export async function readFramedJsonFromStream(
  readExact: (size: number) => Promise<Uint8Array | number[]>,
  maxFrameBytes: number,
): Promise<unknown> {
  const rawHeader = await readExact(4);
  const header = rawHeader instanceof Uint8Array ? rawHeader : Uint8Array.from(rawHeader);
  const length = readFrameLengthHeader(header, maxFrameBytes);
  const rawBody = await readExact(length);
  const body = rawBody instanceof Uint8Array ? rawBody : Uint8Array.from(rawBody);
  if (body.byteLength !== length) {
    throw new FrameDecodeError("TRUNCATED_FRAME");
  }
  return decodeUtf8JsonPayload(body, maxFrameBytes);
}

// --- Pairing protocol (leaf-pair/v1) schemas ---

export const PairRejectCodeSchema = z.enum([
  "PAIRING_CLOSED",
  "PAIRING_BUSY",
  "PAIRING_EXPIRED",
  "PAIRING_INVALID_PROOF",
  "PAIRING_RATE_LIMITED",
  "PAIRING_REJECTED",
  "PROTOCOL_MISMATCH",
]);
export type PairRejectCode = z.infer<typeof PairRejectCodeSchema>;

export const PairInitMessageSchema = z.object({
  type: z.literal("pair_init"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  deviceId: z.string().uuid(),
  deviceName: DeviceNameSchema,
  platform: PeerPlatformSchema,
  initiatorProof: z.string().regex(HEX_64_REGEX),
}).strict();

export const PairChallengeMessageSchema = z.object({
  type: z.literal("pair_challenge"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  deviceId: z.string().uuid(),
  deviceName: DeviceNameSchema,
  platform: PeerPlatformSchema,
  responderProof: z.string().regex(HEX_64_REGEX),
}).strict();

export const PairRejectMessageSchema = z.object({
  type: z.literal("pair_reject"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  code: PairRejectCodeSchema,
}).strict();

export const PairConfirmMessageSchema = z.object({
  type: z.literal("pair_confirm"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  accepted: z.boolean(),
}).strict();

export const PairMessageSchema = z.discriminatedUnion("type", [
  PairInitMessageSchema,
  PairChallengeMessageSchema,
  PairRejectMessageSchema,
  PairConfirmMessageSchema,
]);
export type PairMessage = z.infer<typeof PairMessageSchema>;

// --- Sync & Remote Ollama RPC protocol (leaf-rpc/v1) schemas ---

export const PinOwnerSchema = z.enum(["none", "local", "remote", "external"]);
export type PinOwner = z.infer<typeof PinOwnerSchema>;

export const OllamaFailureCodeSchema = z.enum([
  "unavailable",
  "missing",
  "unloaded",
  "timeout",
  "cancelled",
  "out_of_memory",
  "interrupted",
  "invalid_output",
  "load_failed",
  "service_error",
  "unexpected_reload",
]);

export const RemoteOllamaStatusSchema = z.object({
  state: z.enum(["unavailable", "missing", "unloaded", "loading", "loaded", "unloading", "error"]),
  reason: OllamaFailureCodeSchema.optional(),
  pinOwner: PinOwnerSchema,
  expiresAt: z.number().int().nonnegative().optional(),
}).strict();
export type RemoteOllamaStatus = z.infer<typeof RemoteOllamaStatusSchema>;

export const SyncedSettingsBundleSchema = z.object({
  mode: ReaderModeSchema,
  pageLayout: PageLayoutSchema,
  appearance: AppearanceSchema,
  preferredFontFamily: z.string().min(1).max(100).regex(/^[A-Za-z0-9 ]+$/),
  updatedAt: z.number().int().nonnegative(),
  updatedBy: z.string().uuid().nullable(),
}).strict();
export type SyncedSettingsBundle = z.infer<typeof SyncedSettingsBundleSchema>;

export const SyncBookEntrySchema = z.object({
  contentHash: z.string().regex(SHA256_HEX_REGEX),
  packageId: z.string().min(1).max(500).optional(),
  title: z.string().min(1).max(500).optional(),
  location: ReaderLocationSchema.nullable(),
  overallProgress: z.number().min(0).max(1),
  lastOpenedAt: z.number().int().nonnegative(),
  positionUpdatedAt: z.number().int().nonnegative(),
  positionUpdatedBy: z.string().uuid().nullable(),
  positionSyncInitialized: z.boolean(),
}).strict();
export type SyncBookEntry = z.infer<typeof SyncBookEntrySchema>;

export const SyncCredentialAvailabilitySchema = z.object({
  state: z.enum(["available", "exhausted", "unknown"]),
  resetAt: z.number().int().nonnegative().optional(),
}).strict();

export const SyncCredentialEntrySchema = z.object({
  provider: CloudProviderSchema,
  versionId: z.string().uuid(),
  updatedAt: z.number().int().nonnegative(),
  updatedBy: z.string().uuid(),
  tombstone: z.boolean(),
  configuration: ProviderConfigurationSchema.optional(),
  availability: SyncCredentialAvailabilitySchema.optional(),
}).strict().refine(
  (entry) => entry.tombstone ? entry.configuration === undefined : entry.configuration !== undefined && entry.configuration.provider === entry.provider,
  "Non-tombstone credential sync entries must carry a matching provider configuration",
);
export type SyncCredentialEntry = z.infer<typeof SyncCredentialEntrySchema>;

export const PeerCapabilitiesSchema = z.object({
  librarySync: z.boolean(),
  credentialSync: z.boolean(),
  remoteOllama: z.boolean(),
  remoteAnki: z.boolean().optional(),
  bookTransfer: z.boolean().optional(),
}).strict();
export type PeerCapabilities = z.infer<typeof PeerCapabilitiesSchema>;

export const StatusRequestSchema = z.object({
  type: z.literal("status_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  senderDeviceId: z.string().uuid(),
  senderNowMs: z.number().int().nonnegative(),
}).strict();

export const StatusResponseSchema = z.object({
  type: z.literal("status_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  serverDeviceId: z.string().uuid(),
  serverDeviceName: DeviceNameSchema,
  serverNowMs: z.number().int().nonnegative(),
  capabilities: PeerCapabilitiesSchema,
  ollamaStatus: RemoteOllamaStatusSchema.optional(),
}).strict();

export const SyncRequestSchema = z.object({
  type: z.literal("sync_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  senderDeviceId: z.string().uuid(),
  senderNowMs: z.number().int().nonnegative(),
  cursor: z.string().min(1).max(128).optional(),
  includeSettings: z.boolean(),
  includeCredentials: z.boolean(),
  settings: SyncedSettingsBundleSchema.optional(),
  books: z.array(SyncBookEntrySchema).max(PEER_LIMITS.maxSyncBatchBooks),
  credentials: z.array(SyncCredentialEntrySchema).max(10).optional(),
}).strict();

export const SyncResponseSchema = z.object({
  type: z.literal("sync_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  serverDeviceId: z.string().uuid(),
  serverNowMs: z.number().int().nonnegative(),
  nextCursor: z.string().min(1).max(128).optional(),
  settings: SyncedSettingsBundleSchema.optional(),
  books: z.array(SyncBookEntrySchema).max(PEER_LIMITS.maxSyncBatchBooks),
  credentials: z.array(SyncCredentialEntrySchema).max(10).optional(),
  clockSkewBlocked: z.boolean().optional(),
  capabilities: z.object({
    librarySync: z.boolean(),
    credentialSync: z.boolean(),
  }).strict(),
}).strict();

export const OllamaLoadRequestSchema = z.object({
  type: z.literal("ollama_load_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
}).strict();

export const OllamaUnloadRequestSchema = z.object({
  type: z.literal("ollama_unload_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
}).strict();

export const OllamaStatusResponseSchema = z.object({
  type: z.literal("ollama_status_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  ok: z.boolean(),
  status: RemoteOllamaStatusSchema.optional(),
  errorCode: z.string().min(1).max(64).optional(),
}).strict();

export const OllamaTranslateRequestSchema = z.object({
  type: z.literal("ollama_translate_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  text: z.string().min(1).max(limits.maxIpcText),
}).strict();

export const OllamaTranslateCancelSchema = z.object({
  type: z.literal("ollama_translate_cancel"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
}).strict();

export const OllamaTranslateDeltaSchema = z.object({
  type: z.literal("ollama_translate_delta"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  seq: z.number().int().nonnegative(),
  delta: z.string().min(1).max(8_192),
}).strict();

export const OllamaTranslateDoneSchema = z.object({
  type: z.literal("ollama_translate_done"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  totalChars: z.number().int().positive().max(PEER_LIMITS.maxStreamOutputChars),
}).strict();

export const OllamaTranslateErrorCodeSchema = z.union([
  OllamaFailureCodeSchema,
  z.enum(["HOST_DISABLED", "HOST_UNLOADED", "UNAUTHORIZED", "INVALID_REQUEST"]),
]);

export const OllamaTranslateErrorSchema = z.object({
  type: z.literal("ollama_translate_error"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  code: OllamaTranslateErrorCodeSchema,
}).strict();

export const RpcErrorCodeSchema = z.enum([
  "UNAUTHORIZED",
  "DISABLED",
  "PROTOCOL_MISMATCH",
  "INVALID_REQUEST",
  "FRAME_TOO_LARGE",
  "RATE_LIMITED",
  "INTERNAL_ERROR",
]);
export type RpcErrorCode = z.infer<typeof RpcErrorCodeSchema>;

export const RpcErrorMessageSchema = z.object({
  type: z.literal("rpc_error"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid().optional(),
  code: RpcErrorCodeSchema,
}).strict();

export const AnkiStatusRequestSchema = z.object({
  type: z.literal("anki_status_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
}).strict();

export const AnkiStatusResponseSchema = z.object({
  type: z.literal("anki_status_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  ok: z.boolean(),
  activeDeckId: z.string().nullable().optional(),
  profiles: z.array(AnkiDeckProfileSummarySchema).max(50).optional(),
  jobs: z.array(AnkiCardJobSchema).max(30).optional(),
  errorCode: z.string().min(1).max(64).optional(),
}).strict();

export const AnkiSubmitRequestSchema = z.object({
  type: z.literal("anki_submit_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  idempotencyKey: z.string().uuid(),
  word: z.string().trim().min(1).max(300),
  context: z.string().trim().max(6_000).nullable().optional(),
  notes: z.string().trim().max(2_000).nullable().optional(),
  deckId: AnkiProfileIdSchema.optional(),
  tags: z.array(AnkiTagSchema).max(32).optional(),
  allowDuplicate: z.boolean().optional(),
  source: z.string().trim().min(1).max(128).optional(),
}).strict();

export const AnkiSubmitResponseSchema = z.object({
  type: z.literal("anki_submit_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  ok: z.boolean(),
  job: AnkiCardJobSchema.optional(),
  errorCode: z.string().min(1).max(64).optional(),
  errorMessage: z.string().max(400).optional(),
}).strict();

export const AnkiRetryRequestSchema = z.object({
  type: z.literal("anki_retry_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  jobId: z.string().uuid(),
}).strict();

export const AnkiRetryResponseSchema = z.object({
  type: z.literal("anki_retry_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  ok: z.boolean(),
  job: AnkiCardJobSchema.optional(),
  errorCode: z.string().min(1).max(64).optional(),
  errorMessage: z.string().max(400).optional(),
}).strict();

export const PeerBookCatalogItemSchema = z.object({
  contentHash: z.string().regex(SHA256_HEX_REGEX),
  title: z.string().min(1).max(500),
  author: z.string().max(300),
  packageId: z.string().min(1).max(500).optional(),
  fileSizeBytes: z.number().int().nonnegative().max(PEER_LIMITS.maxBookTransferBytes).optional(),
  overallProgress: z.number().min(0).max(1),
  lastOpenedAt: z.number().int().nonnegative(),
  available: z.boolean(),
}).strict();
export type PeerBookCatalogItem = z.infer<typeof PeerBookCatalogItemSchema>;

export const BookCatalogRequestSchema = z.object({
  type: z.literal("book_catalog_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  senderDeviceId: z.string().uuid(),
  senderDeviceName: DeviceNameSchema.optional(),
  senderRelayUrl: RelayUrlSchema.optional(),
  cursor: z.string().min(1).max(128).optional(),
}).strict();

export const BookCatalogResponseSchema = z.object({
  type: z.literal("book_catalog_response"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  ok: z.boolean(),
  serverDeviceId: z.string().uuid().optional(),
  serverDeviceName: DeviceNameSchema.optional(),
  serverPlatform: PeerPlatformSchema.optional(),
  books: z.array(PeerBookCatalogItemSchema).max(PEER_LIMITS.maxCatalogBatchBooks).optional(),
  nextCursor: z.string().min(1).max(128).optional(),
  errorCode: z.string().min(1).max(64).optional(),
}).strict();

export const BookTransferRequestSchema = z.object({
  type: z.literal("book_transfer_request"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  contentHash: z.string().regex(SHA256_HEX_REGEX),
}).strict();

export const BookTransferStartSchema = z.object({
  type: z.literal("book_transfer_start"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  contentHash: z.string().regex(SHA256_HEX_REGEX),
  title: z.string().min(1).max(500),
  author: z.string().max(300),
  packageId: z.string().min(1).max(500).optional(),
  fileSizeBytes: z.number().int().positive().max(PEER_LIMITS.maxBookTransferBytes),
  fileName: z.string().min(1).max(200),
}).strict();

export const BookTransferErrorCodeSchema = z.enum([
  "DISABLED",
  "NOT_FOUND",
  "SOURCE_UNREADABLE",
  "TOO_LARGE",
  "INTERNAL_ERROR",
]);
export type BookTransferErrorCode = z.infer<typeof BookTransferErrorCodeSchema>;

export const BookTransferErrorSchema = z.object({
  type: z.literal("book_transfer_error"),
  protocolVersion: z.literal(PEER_PROTOCOL_VERSION),
  requestId: z.string().uuid(),
  code: BookTransferErrorCodeSchema,
}).strict();

export const RpcRequestSchema = z.discriminatedUnion("type", [
  StatusRequestSchema,
  SyncRequestSchema,
  OllamaLoadRequestSchema,
  OllamaUnloadRequestSchema,
  OllamaTranslateRequestSchema,
  AnkiStatusRequestSchema,
  AnkiSubmitRequestSchema,
  AnkiRetryRequestSchema,
  BookCatalogRequestSchema,
  BookTransferRequestSchema,
]);
export type RpcRequest = z.infer<typeof RpcRequestSchema>;

export const RpcResponseSchema = z.discriminatedUnion("type", [
  StatusResponseSchema,
  SyncResponseSchema,
  OllamaStatusResponseSchema,
  OllamaTranslateDeltaSchema,
  OllamaTranslateDoneSchema,
  OllamaTranslateErrorSchema,
  AnkiStatusResponseSchema,
  AnkiSubmitResponseSchema,
  AnkiRetryResponseSchema,
  BookCatalogResponseSchema,
  BookTransferStartSchema,
  BookTransferErrorSchema,
  RpcErrorMessageSchema,
]);
export type RpcResponse = z.infer<typeof RpcResponseSchema>;
