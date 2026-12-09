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
    familyName: z.string().min(1).max(100),
    sourceKind: z.enum(["bundled", "downloaded"]),
    installedAt: z.number().int().nonnegative(),
  })
  .strict();
export type AndroidFontRecord = z.infer<typeof AndroidFontRecordSchema>;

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

export type LeafBridgeResult<T> = { ok: true; value: T } | { ok: false; error: SafeError };

export interface LeafBridgePlugin {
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
  getGuardStats(request?: Record<string, never>): Promise<unknown>;
}

export interface LeafAndroidBridge {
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
  getGuardStats(): Promise<LeafBridgeResult<AndroidGuardStats>>;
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

export function createLeafAndroidBridge(rawPlugin?: unknown): LeafAndroidBridge {
  return {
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
    getGuardStats() {
      return callPlugin(rawPlugin, "getGuardStats", EmptyRequestSchema, AndroidGuardStatsSchema, {});
    },
  };
}

export const AndroidBridgeContract = {
  AvailabilitySchema: AndroidAvailabilitySchema,
  LibraryBookSchema: AndroidLibraryBookSchema,
  LaunchStateSchema: AndroidLaunchStateSchema,
  OpenSessionResponseSchema: AndroidOpenSessionResponseSchema,
  SaveLocatorRequestSchema: AndroidSaveLocatorRequestSchema,
  RemoveBookRequestSchema: AndroidRemoveBookRequestSchema,
  FontRecordSchema: AndroidFontRecordSchema,
  GuardStatsSchema: AndroidGuardStatsSchema,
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
