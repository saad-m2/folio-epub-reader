import { z } from "zod";
import {
  AppearanceSchema,
  CloseSessionSchema,
  OpenSessionSchema,
  PageLayoutSchema,
  ReaderLocationSchema,
  ReaderModeSchema,
  RemoveBookSchema,
  ResultSchema,
  SafeErrorSchema,
  SettingsSchema,
  type ReaderLocation,
  type SafeError,
} from "../../../../src/shared/contracts";

export type Settings = z.infer<typeof SettingsSchema>;

const UuidSchema = z.string().uuid();

const TranslationProviderSchema = z.enum(["microsoft", "zpk", "lara", "traduck", "deepl"]);
export type TranslationProvider = z.infer<typeof TranslationProviderSchema>;
const TranslationFailureCodeSchema = z.enum([
  "exhausted", "rate_limited", "authentication", "network", "timeout", "cancelled",
  "invalid_output", "service_error", "invalid_request", "storage", "not_configured",
]);
export type TranslationFailureCode = z.infer<typeof TranslationFailureCodeSchema>;
export function translationFailureCode(code: SafeError["code"]): TranslationFailureCode {
  if (code === "INVALID_REQUEST") return "invalid_request";
  if (code === "UNAUTHORIZED" || code === "CANCELLED") return "cancelled";
  const parsed = TranslationFailureCodeSchema.safeParse(code.startsWith("CLOUD_") ? code.slice(6).toLowerCase() : "");
  return parsed.success ? parsed.data : "service_error";
}

const TranslationProvidersSchema = z.object({
  current: TranslationProviderSchema.nullable(),
  providers: z.array(z.object({
    provider: TranslationProviderSchema,
    configured: z.boolean(),
    availability: z.enum(["available", "exhausted", "unknown"]),
    resetAt: z.number().int().nonnegative().optional(),
    credentialError: z.boolean(),
  }).strict()).length(5),
}).strict();
export type TranslationProvidersSnapshot = z.infer<typeof TranslationProvidersSchema>;
const TranslationProviderRequestSchema = z.object({ provider: TranslationProviderSchema }).strict();
const TranslationAccountSchema = TranslationProviderRequestSchema.extend({
  primary: z.string().min(1).max(512),
  secondary: z.string().min(1).max(512).optional(),
});
type TranslationAccountRequest = z.infer<typeof TranslationAccountSchema>;
const TranslationRequestKeySchema = z.object({ sessionId: UuidSchema, requestId: UuidSchema }).strict();
type TranslationRequestKey = z.infer<typeof TranslationRequestKeySchema>;
const TranslationRequestSchema = TranslationRequestKeySchema.extend({
  text: z.string().trim().min(1).max(5000),
});
const CopySelectionRequestSchema = z.object({
  sessionId: UuidSchema,
  text: z.string().trim().min(1).max(5000),
}).strict();
const TranslationResponseSchema = z.object({
  requestId: UuidSchema,
  provider: TranslationProviderSchema,
  text: z.string().min(1).max(20000),
  fallback: z.boolean(),
  snapshot: TranslationProvidersSchema,
}).strict();
type TranslationResponse = z.infer<typeof TranslationResponseSchema>;

export const MAX_ARCHIVE_CHUNK_BYTES = 512 * 1024;
export const MAX_ARCHIVE_TOTAL_BYTES = 64 * 1024 * 1024;

export const AndroidAppUpdateStateSchema = z.enum([
  "idle",
  "checking",
  "downloading",
  "ready",
  "current",
  "permission_required",
  "installing",
  "error",
]);
export type AndroidAppUpdateState = z.infer<typeof AndroidAppUpdateStateSchema>;

export const AndroidAppUpdateStatusSchema = z
  .object({
    version: z.string().min(1).max(64),
    state: AndroidAppUpdateStateSchema,
    latestVersion: z.string().min(1).max(64).optional(),
    releaseNotes: z.string().min(1).max(320).optional(),
    downloadedBytes: z.number().int().nonnegative().optional(),
    totalBytes: z.number().int().nonnegative().optional(),
    message: z.string().min(1).max(320).optional(),
  })
  .strict();
export type AndroidAppUpdateStatus = z.infer<typeof AndroidAppUpdateStatusSchema>;

export const AndroidAvailabilitySchema = z.enum([
  "readable",
  "permission_lost",
  "temporarily_unavailable",
  "restored_needs_relink",
]);
export type AndroidAvailability = z.infer<typeof AndroidAvailabilitySchema>;

export const AndroidLibraryBookSchema = z
  .object({
    id: UuidSchema,
    title: z.string().min(1).max(500),
    author: z.string().min(1).max(500),
    progress: z.number().min(0).max(1),
    missing: z.boolean(),
    availability: AndroidAvailabilitySchema,
    accessGeneration: z.number().int().positive(),
    hasCover: z.boolean(),
    lastOpenedAt: z.number().int().nonnegative(),
  })
  .strict();
export type AndroidLibraryBook = z.infer<typeof AndroidLibraryBookSchema>;

export const AndroidLaunchStateSchema = z
  .object({
    hasSavedInstanceState: z.boolean(),
    coldLaunchOpensLibrary: z.boolean(),
    bookCount: z.number().int().nonnegative(),
  })
  .strict();
export type AndroidLaunchState = z.infer<typeof AndroidLaunchStateSchema>;

export const AndroidOpenSessionResponseSchema = z
  .object({
    sessionId: UuidSchema,
    bookId: UuidSchema,
    accessGeneration: z.number().int().positive(),
    progress: z.number().min(0).max(1),
    locator: ReaderLocationSchema.nullable(),
  })
  .strict();
export type AndroidOpenSessionResponse = z.infer<typeof AndroidOpenSessionResponseSchema>;

function containsForbiddenKeys(value: unknown): boolean {
  if (!value || typeof value !== "object") return false;
  if (Array.isArray(value)) return value.some(containsForbiddenKeys);
  const record = value as Record<string, unknown>;
  for (const key of Object.keys(record)) {
    if (key === "selectionText" || key === "translationText") return true;
    if (containsForbiddenKeys(record[key])) return true;
  }
  return false;
}

export const AndroidSaveLocatorRequestSchema = z
  .object({
    sessionId: UuidSchema,
    bookId: UuidSchema,
    location: ReaderLocationSchema,
    progress: z.number().min(0).max(1),
  })
  .strict()
  .superRefine((value, ctx) => {
    if (containsForbiddenKeys(value)) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message: "selection or translation text is not allowed in locator persistence",
        path: [],
      });
    }
  });
export type AndroidSaveLocatorRequest = z.infer<typeof AndroidSaveLocatorRequestSchema>;

export const AndroidReadArchiveChunkRequestSchema = z
  .object({
    sessionId: UuidSchema,
    offset: z.number().int().nonnegative().max(MAX_ARCHIVE_TOTAL_BYTES),
    maxBytes: z.number().int().min(1).max(MAX_ARCHIVE_CHUNK_BYTES),
  })
  .strict();
export type AndroidReadArchiveChunkRequest = z.infer<typeof AndroidReadArchiveChunkRequestSchema>;

export const AndroidReadArchiveChunkResponseSchema = z
  .object({
    sessionId: UuidSchema,
    offset: z.number().int().nonnegative().max(MAX_ARCHIVE_TOTAL_BYTES),
    totalBytes: z.number().int().nonnegative().max(MAX_ARCHIVE_TOTAL_BYTES),
    eof: z.boolean(),
    dataBase64: z.string().regex(/^[A-Za-z0-9+/=]*$/),
  })
  .strict();
export type AndroidReadArchiveChunkResponse = z.infer<typeof AndroidReadArchiveChunkResponseSchema>;

export const AndroidRemoveBookRequestSchema = z
  .object({
    bookId: UuidSchema,
    confirmed: z.literal(true),
  })
  .strict();
export type AndroidRemoveBookRequest = z.infer<typeof AndroidRemoveBookRequestSchema>;

export const AndroidFontRecordSchema = z
  .object({
    fontId: z.string().min(1).max(100),
    familyName: z.string().min(1).max(100).regex(/^[A-Za-z0-9 ]+$/),
    label: z.string().min(1).max(100),
    sourceKind: z.enum(["bundled", "downloaded"]),
    bundled: z.boolean(),
    installed: z.boolean(),
    installedAt: z.number().int().nonnegative(),
    license: z
      .object({
        name: z.string().min(1).max(200),
        url: z.string().min(1).max(500),
        copyright: z.string().min(1).max(300),
      })
      .strict(),
  })
  .strict();
export type AndroidFontRecord = z.infer<typeof AndroidFontRecordSchema>;

export const AndroidFontIdRequestSchema = z
  .object({ fontId: z.string().regex(/^[a-z0-9-]+$/).max(100) })
  .strict();
export type AndroidFontIdRequest = z.infer<typeof AndroidFontIdRequestSchema>;

export const AndroidFontDataResponseSchema = z
  .object({
    fontId: z.string().min(1).max(100),
    familyName: z.string().min(1).max(100).regex(/^[A-Za-z0-9 ]+$/),
    mime: z.literal("font/ttf"),
    dataBase64: z.string().min(1).regex(/^[A-Za-z0-9+/=]+$/),
  })
  .strict();
export type AndroidFontDataResponse = z.infer<typeof AndroidFontDataResponseSchema>;

export const AndroidGuardStatsSchema = z
  .object({
    blockedNavigations: z.number().int().nonnegative(),
    blockedResources: z.number().int().nonnegative(),
    blockedDownloads: z.number().int().nonnegative(),
  })
  .strict();
export type AndroidGuardStats = z.infer<typeof AndroidGuardStatsSchema>;

export const AndroidBookIdRequestSchema = z.object({ bookId: UuidSchema }).strict();

export const AndroidCloseSessionResponseSchema = z
  .object({
    sessionId: UuidSchema,
    closed: z.literal(true),
  })
  .strict();

export const AndroidSaveLocatorResponseSchema = z
  .object({
    saved: z.literal(true),
    bookId: UuidSchema,
    accessGeneration: z.number().int().positive(),
  })
  .strict();

export const AndroidRemoveBookResponseSchema = z
  .object({
    removed: z.literal(true),
    bookId: UuidSchema,
  })
  .strict();

export const AndroidImportEntryPointSchema = z.enum(["picker", "open_with", "share_to_leaf"]);
export type AndroidImportEntryPoint = z.infer<typeof AndroidImportEntryPointSchema>;

export const AndroidImportOutcomeSchema = z.enum([
  "imported",
  "duplicate_preserved",
  "needs_replacement_confirmation",
  "needs_package_conflict_choice",
  "needs_persistent_pick",
  "cancelled",
  "error",
]);
export type AndroidImportOutcome = z.infer<typeof AndroidImportOutcomeSchema>;

export const AndroidImportItemSchema = z
  .object({
    outcome: AndroidImportOutcomeSchema,
    book: AndroidLibraryBookSchema.nullable(),
    shouldOpenReader: z.boolean(),
    pendingToken: UuidSchema.nullable(),
    existingBookId: UuidSchema.nullable(),
    existingTitle: z.string().nullable(),
    candidateTitle: z.string().nullable(),
    canAddSeparately: z.boolean(),
    locatorReset: z.boolean(),
    errorCode: SafeErrorSchema.shape.code.nullable(),
    message: z.string(),
  })
  .strict();
export type AndroidImportItem = z.infer<typeof AndroidImportItemSchema>;

export const AndroidImportBatchResponseSchema = z
  .object({
    cancelled: z.boolean(),
    entryPoint: AndroidImportEntryPointSchema,
    items: z.array(AndroidImportItemSchema),
  })
  .strict();
export type AndroidImportBatchResponse = z.infer<typeof AndroidImportBatchResponseSchema>;

export const AndroidResolveImportConflictRequestSchema = z
  .object({
    pendingToken: UuidSchema,
    action: z.enum(["replace", "add_separately", "cancel"]),
  })
  .strict();
export type AndroidResolveImportConflictRequest = z.infer<typeof AndroidResolveImportConflictRequestSchema>;

export const AndroidRecoverTemporaryGrantRequestSchema = z
  .object({
    pendingToken: UuidSchema,
  })
  .strict();
export type AndroidRecoverTemporaryGrantRequest = z.infer<typeof AndroidRecoverTemporaryGrantRequestSchema>;

export const AndroidRecoverTemporaryGrantResponseSchema = z
  .object({
    cancelled: z.boolean(),
    item: AndroidImportItemSchema.nullable(),
  })
  .strict();
export type AndroidRecoverTemporaryGrantResponse = z.infer<typeof AndroidRecoverTemporaryGrantResponseSchema>;

export const AndroidBookCoverResponseSchema = z
  .object({
    bookId: UuidSchema,
    dataUrl: z
      .string()
      .regex(/^data:image\/(png|jpeg|webp);base64,[A-Za-z0-9+/=]+$/)
      .nullable(),
  })
  .strict();
export type AndroidBookCoverResponse = z.infer<typeof AndroidBookCoverResponseSchema>;
export const AndroidRevalidateLibraryResponseSchema = z
  .object({
    checkedCount: z.number().int().nonnegative(),
    updatedCount: z.number().int().nonnegative(),
    erasedCount: z.number().int().nonnegative(),
    books: z.array(AndroidLibraryBookSchema),
  })
  .strict();
export type AndroidRevalidateLibraryResponse = z.infer<typeof AndroidRevalidateLibraryResponseSchema>;

export const AndroidPrepareOpenOutcomeSchema = z.enum([
  "opened",
  "source_changed",
  "unavailable",
  "erased",
  "error",
]);
export type AndroidPrepareOpenOutcome = z.infer<typeof AndroidPrepareOpenOutcomeSchema>;

export const AndroidPrepareOpenBookResponseSchema = z
  .object({
    outcome: AndroidPrepareOpenOutcomeSchema,
    session: AndroidOpenSessionResponseSchema.nullable(),
    book: AndroidLibraryBookSchema.nullable(),
    conflictItem: AndroidImportItemSchema.nullable(),
    cloudOfflineHint: z.boolean(),
    errorCode: SafeErrorSchema.shape.code.nullable(),
    message: z.string().max(1000),
  })
  .strict();
export type AndroidPrepareOpenBookResponse = z.infer<typeof AndroidPrepareOpenBookResponseSchema>;

export const AndroidRelinkBookResponseSchema = z
  .object({
    cancelled: z.boolean(),
    item: AndroidImportItemSchema.nullable(),
  })
  .strict();
export type AndroidRelinkBookResponse = z.infer<typeof AndroidRelinkBookResponseSchema>;

export type LeafBridgeResult<T> = { ok: true; value: T } | { ok: false; error: SafeError };

export interface LeafBridgePlugin {
  listTranslationProviders(request?: Record<string, never>): Promise<unknown>;
  saveTranslationAccount(request: unknown): Promise<unknown>;
  removeTranslationAccount(request: unknown): Promise<unknown>;
  checkTranslationProvider(request: unknown): Promise<unknown>;
  chooseTranslationProvider(request: unknown): Promise<unknown>;
  translateSelection(request: unknown): Promise<unknown>;
  cancelTranslation(request: unknown): Promise<unknown>;
  copyTranslation(request: unknown): Promise<unknown>;
  copySelection(request: unknown): Promise<unknown>;
  getLaunchState(request?: Record<string, never>): Promise<unknown>;
  listLibrary(request?: Record<string, never>): Promise<unknown>;
  getBookDetails(request: unknown): Promise<unknown>;
  openSession(request: unknown): Promise<unknown>;
  closeSession(request: unknown): Promise<unknown>;
  saveLocator(request: unknown): Promise<unknown>;
  removeBook(request: unknown): Promise<unknown>;
  getSettings(request?: Record<string, never>): Promise<unknown>;
  saveSettings(request: unknown): Promise<unknown>;
  listFonts(request?: Record<string, never>): Promise<unknown>;
  downloadFont(request: unknown): Promise<unknown>;
  getFontData(request: unknown): Promise<unknown>;
  getGuardStats(request?: Record<string, never>): Promise<unknown>;
  pickBooks(request?: Record<string, never>): Promise<unknown>;
  consumePendingImports(request?: Record<string, never>): Promise<unknown>;
  resolveImportConflict(request: unknown): Promise<unknown>;
  recoverTemporaryGrant(request: unknown): Promise<unknown>;
  getBookCover(request: unknown): Promise<unknown>;
  revalidateLibrary(request?: Record<string, never>): Promise<unknown>;
  prepareOpenBook(request: unknown): Promise<unknown>;
  relinkBook(request: unknown): Promise<unknown>;
  readSessionArchiveChunk(request: unknown): Promise<unknown>;
  getAppUpdateStatus(request?: Record<string, never>): Promise<unknown>;
  checkAppUpdates(request?: Record<string, never>): Promise<unknown>;
  installAppUpdate(request?: Record<string, never>): Promise<unknown>;
}

export interface LeafAndroidBridge {
  getAppUpdateStatus(): Promise<LeafBridgeResult<AndroidAppUpdateStatus>>;
  checkAppUpdates(): Promise<LeafBridgeResult<AndroidAppUpdateStatus>>;
  installAppUpdate(): Promise<LeafBridgeResult<AndroidAppUpdateStatus>>;
  listTranslationProviders(): Promise<LeafBridgeResult<TranslationProvidersSnapshot>>;
  saveTranslationAccount(request: TranslationAccountRequest): Promise<LeafBridgeResult<TranslationProvidersSnapshot>>;
  removeTranslationAccount(provider: TranslationProvider): Promise<LeafBridgeResult<TranslationProvidersSnapshot>>;
  checkTranslationProvider(provider: TranslationProvider): Promise<LeafBridgeResult<TranslationProvidersSnapshot>>;
  chooseTranslationProvider(provider: TranslationProvider): Promise<LeafBridgeResult<TranslationProvidersSnapshot>>;
  translateSelection(request: TranslationRequestKey & { text: string }): Promise<LeafBridgeResult<TranslationResponse>>;
  cancelTranslation(request: TranslationRequestKey): Promise<LeafBridgeResult<Record<string, never>>>;
  copyTranslation(request: TranslationRequestKey): Promise<LeafBridgeResult<Record<string, never>>>;
  copySelection(request: { sessionId: string; text: string }): Promise<LeafBridgeResult<Record<string, never>>>;
  getLaunchState(): Promise<LeafBridgeResult<AndroidLaunchState>>;
  listLibrary(): Promise<LeafBridgeResult<AndroidLibraryBook[]>>;
  getBookDetails(request: { bookId: string }): Promise<LeafBridgeResult<AndroidLibraryBook>>;
  openSession(request: { bookId: string }): Promise<LeafBridgeResult<AndroidOpenSessionResponse>>;
  closeSession(request: { sessionId: string }): Promise<LeafBridgeResult<z.infer<typeof AndroidCloseSessionResponseSchema>>>;
  saveLocator(request: AndroidSaveLocatorRequest): Promise<LeafBridgeResult<z.infer<typeof AndroidSaveLocatorResponseSchema>>>;
  removeBook(request: { bookId: string; confirmed: true }): Promise<LeafBridgeResult<z.infer<typeof AndroidRemoveBookResponseSchema>>>;
  getSettings(): Promise<LeafBridgeResult<Settings>>;
  saveSettings(request: Settings): Promise<LeafBridgeResult<Settings>>;
  listFonts(): Promise<LeafBridgeResult<AndroidFontRecord[]>>;
  downloadFont(request: AndroidFontIdRequest): Promise<LeafBridgeResult<AndroidFontRecord>>;
  getFontData(request: AndroidFontIdRequest): Promise<LeafBridgeResult<AndroidFontDataResponse>>;
  getGuardStats(): Promise<LeafBridgeResult<AndroidGuardStats>>;
  pickBooks(): Promise<LeafBridgeResult<AndroidImportBatchResponse>>;
  consumePendingImports(): Promise<LeafBridgeResult<AndroidImportBatchResponse>>;
  resolveImportConflict(request: AndroidResolveImportConflictRequest): Promise<LeafBridgeResult<AndroidImportItem>>;
  recoverTemporaryGrant(request: AndroidRecoverTemporaryGrantRequest): Promise<LeafBridgeResult<AndroidRecoverTemporaryGrantResponse>>;
  getBookCover(request: { bookId: string }): Promise<LeafBridgeResult<AndroidBookCoverResponse>>;
  revalidateLibrary(): Promise<LeafBridgeResult<AndroidRevalidateLibraryResponse>>;
  prepareOpenBook(request: { bookId: string }): Promise<LeafBridgeResult<AndroidPrepareOpenBookResponse>>;
  relinkBook(request: { bookId: string }): Promise<LeafBridgeResult<AndroidRelinkBookResponse>>;
  readSessionArchiveChunk(request: AndroidReadArchiveChunkRequest): Promise<LeafBridgeResult<AndroidReadArchiveChunkResponse>>;
}

const EmptyRequestSchema = z.object({}).strict();

function createCorrelationId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  // Deterministic fallback only for exotic runtimes; UUID v4 shape preserved.
  return "00000000-0000-4000-8000-000000000000";
}

function invalidRequest(): LeafBridgeResult<never> {
  return { ok: false, error: { code: "INVALID_REQUEST", correlationId: createCorrelationId() } };
}

function serviceUnavailable(): LeafBridgeResult<never> {
  return { ok: false, error: { code: "SERVICE_UNAVAILABLE", correlationId: createCorrelationId() } };
}

function normalizeError(error: unknown): SafeError {
  const parsed = SafeErrorSchema.safeParse(error);
  if (parsed.success) return parsed.data;
  return { code: "SERVICE_UNAVAILABLE", correlationId: createCorrelationId() };
}

function parseResult<T>(schema: z.ZodType<T>, value: unknown): LeafBridgeResult<T> {
  const parsed = ResultSchema(schema).safeParse(value);
  if (!parsed.success) {
    return serviceUnavailable();
  }
  if (parsed.data.ok) {
    return { ok: true, value: parsed.data.value };
  }
  return { ok: false, error: normalizeError(parsed.data.error) };
}

function resolvePlugin(rawPlugin?: unknown): LeafBridgePlugin | null {
  if (rawPlugin && typeof rawPlugin === "object") {
    return rawPlugin as LeafBridgePlugin;
  }
  const maybeWindow = globalThis as unknown as {
    Capacitor?: { Plugins?: { LeafBridge?: unknown } };
  };
  const plugin = maybeWindow.Capacitor?.Plugins?.LeafBridge;
  if (plugin && typeof plugin === "object") {
    return plugin as LeafBridgePlugin;
  }
  return null;
}

async function callPlugin<TReq, TRes>(
  rawPlugin: unknown,
  method: keyof LeafBridgePlugin,
  requestSchema: z.ZodType<TReq>,
  responseSchema: z.ZodType<TRes>,
  request: unknown,
): Promise<LeafBridgeResult<TRes>> {
  const requestParsed = requestSchema.safeParse(request);
  if (!requestParsed.success) {
    return invalidRequest();
  }

  const plugin = resolvePlugin(rawPlugin);
  const fn = plugin?.[method];
  if (!plugin || typeof fn !== "function") {
    return serviceUnavailable();
  }

  try {
    const response = await (fn as (input: TReq) => Promise<unknown>)(requestParsed.data);
    return parseResult(responseSchema, response);
  } catch {
    return serviceUnavailable();
  }
}

function decodeBase64(dataBase64: string): Uint8Array | null {
  if (!/^[A-Za-z0-9+/=]*$/.test(dataBase64) || dataBase64.length % 4 !== 0) return null;
  try {
    const binary = atob(dataBase64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
    const pad = dataBase64.endsWith("==") ? 2 : dataBase64.endsWith("=") ? 1 : 0;
    const expected = Math.floor((dataBase64.length / 4) * 3) - pad;
    if (bytes.byteLength !== expected) return null;
    return bytes;
  } catch {
    return null;
  }
}

export async function loadSessionArchiveBytes(
  bridge: LeafAndroidBridge,
  sessionId: string,
  options?: { signal?: AbortSignal; chunkSize?: number },
): Promise<LeafBridgeResult<ArrayBuffer>> {
  const sessionIdParsed = UuidSchema.safeParse(sessionId);
  if (!sessionIdParsed.success) return invalidRequest();
  const chunkSize = Math.max(1, Math.min(MAX_ARCHIVE_CHUNK_BYTES, Math.trunc(options?.chunkSize ?? MAX_ARCHIVE_CHUNK_BYTES)));
  let offset = 0;
  const chunks: Uint8Array[] = [];
  let totalRead = 0;
  const correlationId = createCorrelationId();

  while (true) {
    if (options?.signal?.aborted) {
      return { ok: false, error: { code: "CANCELLED", correlationId } };
    }
    const result = await bridge.readSessionArchiveChunk({ sessionId: sessionIdParsed.data, offset, maxBytes: chunkSize });
    if (!result.ok) return result;
    const chunk = result.value;
    if (chunk.sessionId !== sessionIdParsed.data || chunk.offset !== offset) {
      return { ok: false, error: { code: "SERVICE_UNAVAILABLE", correlationId } };
    }
    if (chunk.totalBytes > MAX_ARCHIVE_TOTAL_BYTES) {
      return { ok: false, error: { code: "QUOTA_EXCEEDED", correlationId } };
    }
    const bytes = decodeBase64(chunk.dataBase64);
    if (!bytes) {
      return { ok: false, error: { code: "SERVICE_UNAVAILABLE", correlationId } };
    }
    if (bytes.byteLength === 0 && !chunk.eof) {
      return { ok: false, error: { code: "SERVICE_UNAVAILABLE", correlationId } };
    }
    if (totalRead + bytes.byteLength > MAX_ARCHIVE_TOTAL_BYTES) {
      return { ok: false, error: { code: "QUOTA_EXCEEDED", correlationId } };
    }
    chunks.push(bytes);
    totalRead += bytes.byteLength;
    offset += bytes.byteLength;

    if (chunk.eof) {
      if (totalRead !== chunk.totalBytes) {
        return { ok: false, error: { code: "SERVICE_UNAVAILABLE", correlationId } };
      }
      const merged = new Uint8Array(totalRead);
      let writeOffset = 0;
      for (const part of chunks) {
        merged.set(part, writeOffset);
        writeOffset += part.byteLength;
      }
      return { ok: true, value: merged.buffer.slice(0, totalRead) };
    }
    if (totalRead > chunk.totalBytes) {
      return { ok: false, error: { code: "QUOTA_EXCEEDED", correlationId } };
    }
  }
}

export function createLeafAndroidBridge(rawPlugin?: unknown): LeafAndroidBridge {
  return {
    getAppUpdateStatus() {
      return callPlugin(rawPlugin, "getAppUpdateStatus", EmptyRequestSchema, AndroidAppUpdateStatusSchema, {});
    },
    checkAppUpdates() {
      return callPlugin(rawPlugin, "checkAppUpdates", EmptyRequestSchema, AndroidAppUpdateStatusSchema, {});
    },
    installAppUpdate() {
      return callPlugin(rawPlugin, "installAppUpdate", EmptyRequestSchema, AndroidAppUpdateStatusSchema, {});
    },
    listTranslationProviders() {
      return callPlugin(rawPlugin, "listTranslationProviders", EmptyRequestSchema, TranslationProvidersSchema, {});
    },
    saveTranslationAccount(request) {
      return callPlugin(rawPlugin, "saveTranslationAccount", TranslationAccountSchema, TranslationProvidersSchema, request);
    },
    removeTranslationAccount(provider) {
      return callPlugin(rawPlugin, "removeTranslationAccount", TranslationProviderRequestSchema, TranslationProvidersSchema, { provider });
    },
    checkTranslationProvider(provider) {
      return callPlugin(rawPlugin, "checkTranslationProvider", TranslationProviderRequestSchema, TranslationProvidersSchema, { provider });
    },
    chooseTranslationProvider(provider) {
      return callPlugin(rawPlugin, "chooseTranslationProvider", TranslationProviderRequestSchema, TranslationProvidersSchema, { provider });
    },
    translateSelection(request) {
      return callPlugin(rawPlugin, "translateSelection", TranslationRequestSchema, TranslationResponseSchema, request);
    },
    cancelTranslation(request) {
      return callPlugin(rawPlugin, "cancelTranslation", TranslationRequestKeySchema, EmptyRequestSchema, request);
    },
    copyTranslation(request) {
      return callPlugin(rawPlugin, "copyTranslation", TranslationRequestKeySchema, EmptyRequestSchema, request);
    },
    copySelection(request) {
      return callPlugin(rawPlugin, "copySelection", CopySelectionRequestSchema, EmptyRequestSchema, request);
    },
    getLaunchState() {
      return callPlugin(rawPlugin, "getLaunchState", EmptyRequestSchema, AndroidLaunchStateSchema, {});
    },
    listLibrary() {
      return callPlugin(
        rawPlugin,
        "listLibrary",
        EmptyRequestSchema,
        z.array(AndroidLibraryBookSchema),
        {},
      );
    },
    getBookDetails(request: { bookId: string }) {
      return callPlugin(rawPlugin, "getBookDetails", AndroidBookIdRequestSchema, AndroidLibraryBookSchema, request);
    },
    openSession(request: { bookId: string }) {
      return callPlugin(rawPlugin, "openSession", OpenSessionSchema, AndroidOpenSessionResponseSchema, request);
    },
    closeSession(request: { sessionId: string }) {
      return callPlugin(rawPlugin, "closeSession", CloseSessionSchema, AndroidCloseSessionResponseSchema, request);
    },
    saveLocator(request: AndroidSaveLocatorRequest) {
      return callPlugin(
        rawPlugin,
        "saveLocator",
        AndroidSaveLocatorRequestSchema,
        AndroidSaveLocatorResponseSchema,
        request,
      );
    },
    removeBook(request: { bookId: string; confirmed: true }) {
      return callPlugin(rawPlugin, "removeBook", AndroidRemoveBookRequestSchema, AndroidRemoveBookResponseSchema, request);
    },
    getSettings() {
      return callPlugin(rawPlugin, "getSettings", EmptyRequestSchema, SettingsSchema, {});
    },
    saveSettings(request: Settings) {
      return callPlugin(rawPlugin, "saveSettings", SettingsSchema, SettingsSchema, request);
    },
    listFonts() {
      return callPlugin(rawPlugin, "listFonts", EmptyRequestSchema, z.array(AndroidFontRecordSchema), {});
    },
    downloadFont(request: AndroidFontIdRequest) {
      return callPlugin(rawPlugin, "downloadFont", AndroidFontIdRequestSchema, AndroidFontRecordSchema, request);
    },
    getFontData(request: AndroidFontIdRequest) {
      return callPlugin(rawPlugin, "getFontData", AndroidFontIdRequestSchema, AndroidFontDataResponseSchema, request);
    },
    getGuardStats() {
      return callPlugin(rawPlugin, "getGuardStats", EmptyRequestSchema, AndroidGuardStatsSchema, {});
    },
    pickBooks() {
      return callPlugin(rawPlugin, "pickBooks", EmptyRequestSchema, AndroidImportBatchResponseSchema, {});
    },
    consumePendingImports() {
      return callPlugin(
        rawPlugin,
        "consumePendingImports",
        EmptyRequestSchema,
        AndroidImportBatchResponseSchema,
        {},
      );
    },
    resolveImportConflict(request: AndroidResolveImportConflictRequest) {
      return callPlugin(
        rawPlugin,
        "resolveImportConflict",
        AndroidResolveImportConflictRequestSchema,
        AndroidImportItemSchema,
        request,
      );
    },
    recoverTemporaryGrant(request: AndroidRecoverTemporaryGrantRequest) {
      return callPlugin(
        rawPlugin,
        "recoverTemporaryGrant",
        AndroidRecoverTemporaryGrantRequestSchema,
        AndroidRecoverTemporaryGrantResponseSchema,
        request,
      );
    },
    getBookCover(request: { bookId: string }) {
      return callPlugin(
        rawPlugin,
        "getBookCover",
        AndroidBookIdRequestSchema,
        AndroidBookCoverResponseSchema,
        request,
      );
    },
    revalidateLibrary() {
      return callPlugin(
        rawPlugin,
        "revalidateLibrary",
        EmptyRequestSchema,
        AndroidRevalidateLibraryResponseSchema,
        {},
      );
    },
    prepareOpenBook(request: { bookId: string }) {
      return callPlugin(
        rawPlugin,
        "prepareOpenBook",
        AndroidBookIdRequestSchema,
        AndroidPrepareOpenBookResponseSchema,
        request,
      );
    },
    relinkBook(request: { bookId: string }) {
      return callPlugin(
        rawPlugin,
        "relinkBook",
        AndroidBookIdRequestSchema,
        AndroidRelinkBookResponseSchema,
        request,
      );
    },
    readSessionArchiveChunk(request: AndroidReadArchiveChunkRequest) {
      return callPlugin(
        rawPlugin,
        "readSessionArchiveChunk",
        AndroidReadArchiveChunkRequestSchema,
        AndroidReadArchiveChunkResponseSchema,
        request,
      );
    },
  };
}

export const AndroidBridgeContract = {
  AppUpdateStateSchema: AndroidAppUpdateStateSchema,
  AppUpdateStatusSchema: AndroidAppUpdateStatusSchema,
  AvailabilitySchema: AndroidAvailabilitySchema,
  LibraryBookSchema: AndroidLibraryBookSchema,
  LaunchStateSchema: AndroidLaunchStateSchema,
  OpenSessionResponseSchema: AndroidOpenSessionResponseSchema,
  SaveLocatorRequestSchema: AndroidSaveLocatorRequestSchema,
  ReadArchiveChunkRequestSchema: AndroidReadArchiveChunkRequestSchema,
  ReadArchiveChunkResponseSchema: AndroidReadArchiveChunkResponseSchema,
  RemoveBookRequestSchema: AndroidRemoveBookRequestSchema,
  FontRecordSchema: AndroidFontRecordSchema,
  FontIdRequestSchema: AndroidFontIdRequestSchema,
  FontDataResponseSchema: AndroidFontDataResponseSchema,
  GuardStatsSchema: AndroidGuardStatsSchema,
  ImportEntryPointSchema: AndroidImportEntryPointSchema,
  ImportOutcomeSchema: AndroidImportOutcomeSchema,
  ImportItemSchema: AndroidImportItemSchema,
  ImportBatchResponseSchema: AndroidImportBatchResponseSchema,
  ResolveImportConflictRequestSchema: AndroidResolveImportConflictRequestSchema,
  RecoverTemporaryGrantRequestSchema: AndroidRecoverTemporaryGrantRequestSchema,
  RecoverTemporaryGrantResponseSchema: AndroidRecoverTemporaryGrantResponseSchema,
  BookCoverResponseSchema: AndroidBookCoverResponseSchema,
  RevalidateLibraryResponseSchema: AndroidRevalidateLibraryResponseSchema,
  PrepareOpenOutcomeSchema: AndroidPrepareOpenOutcomeSchema,
  PrepareOpenBookResponseSchema: AndroidPrepareOpenBookResponseSchema,
  RelinkBookResponseSchema: AndroidRelinkBookResponseSchema,
  // Re-exported shared schemas used by the Android bridge contract.
  ReaderLocationSchema,
  AppearanceSchema,
  SettingsSchema,
  SafeErrorSchema,
  ResultSchema,
  ReaderModeSchema,
  PageLayoutSchema,
  OpenSessionSchema,
  CloseSessionSchema,
  RemoveBookSchema,
} as const;
