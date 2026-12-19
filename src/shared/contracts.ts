import { z } from "zod";
import { CloudProviderSchema, ProviderConfigurationSchema, TranslationProviderSchema } from "./translation";
import { OnboardAnkiDeckInputSchema, SubmitAnkiWordInputSchema, UpdateAnkiSettingsInputSchema } from "./anki";

export const limits = {
  maxIpcText: 5_000,
  maxEntryBytes: 8 * 1024 * 1024,
  maxTrustedArchiveBytes: 128 * 1024 * 1024,
  operationTimeoutMs: 10_000,
} as const;

export const safeErrorCodes = ["INVALID_REQUEST", "UNAUTHORIZED", "NOT_FOUND", "SOURCE_CHANGED", "SOURCE_UNREADABLE", "INVALID_EPUB", "UNSUPPORTED_EPUB", "QUOTA_EXCEEDED", "CANCELLED", "HELPER_FAILED", "TIMEOUT", "SERVICE_UNAVAILABLE", "MODEL_MISSING", "MODEL_UNLOADED", "MODEL_TIMEOUT", "MODEL_CANCELLED", "MODEL_OUT_OF_MEMORY", "MODEL_INTERRUPTED", "MODEL_INVALID_OUTPUT", "MODEL_LOAD_FAILED", "MODEL_SERVICE_ERROR", "MODEL_UNEXPECTED_RELOAD", "CLOUD_EXHAUSTED", "CLOUD_RATE_LIMITED", "CLOUD_AUTHENTICATION", "CLOUD_NETWORK", "CLOUD_TIMEOUT", "CLOUD_CANCELLED", "CLOUD_INVALID_OUTPUT", "CLOUD_SERVICE_ERROR", "CLOUD_NOT_CONFIGURED", "CLOUD_STORAGE", "CLOUD_INVALID_REQUEST", "PEER_IDENTITY_UNREADABLE", "PEER_OFFLINE", "PEER_TIMEOUT", "CLOCK_SKEW_DETECTED", "ANKI_UNREACHABLE", "ANKI_NO_ACTIVE_DECK", "ANKI_UNKNOWN_PROFILE", "ANKI_ONBOARDING_BUSY", "ANKI_JOB_NOT_FOUND", "ANKI_RETRY_NOT_ALLOWED", "ANKI_IDEMPOTENCY_CONFLICT", "ANKI_CODEX_UNAVAILABLE", "ANKI_SERVICE_ERROR"] as const;
export const SafeErrorSchema = z.object({ code: z.enum(safeErrorCodes), correlationId: z.string().uuid() }).strict();
export type SafeError = z.infer<typeof SafeErrorSchema>;
export const ResultSchema = <T extends z.ZodTypeAny>(value: T) => z.union([z.object({ ok: z.literal(true), value }).strict(), z.object({ ok: z.literal(false), error: SafeErrorSchema }).strict()]);

const id = z.string().uuid();
const entryPath = z.string().min(1).max(240);

export const ReaderLocationSchema = z.object({
  href: entryPath,
  cfi: z.string().max(4_000).optional(),
  quote: z.string().max(1_000).optional(),
  quotePrefix: z.string().max(200).optional(),
  quoteSuffix: z.string().max(200).optional(),
  navId: z.string().max(200).optional(),
  navProgress: z.number().min(0).max(1).optional(),
  resourceProgress: z.number().min(0).max(1).optional(),
}).strict();
export type ReaderLocation = z.infer<typeof ReaderLocationSchema>;

export const OpenSessionSchema = z.object({ bookId: id }).strict();
export const CloseSessionSchema = z.object({ sessionId: id }).strict();
export const RemoveBookSchema = z.object({ bookId: id }).strict();
export const CommitImportSchema = z.object({ sessionId: id, title: z.string().min(1).max(500), author: z.string().min(1).max(500), packageId: z.string().min(1).max(500).optional() }).strict();
export const LibraryBookSchema = z.object({ id, title: z.string().min(1).max(500), author: z.string().min(1).max(500), progress: z.number().min(0).max(1), missing: z.boolean(), cover: z.string().max(Math.ceil(limits.maxEntryBytes * 4 / 3) + 64).optional() }).strict();
export type LibraryBook = z.infer<typeof LibraryBookSchema>;
export const CoverSchema = z.object({ mime: z.enum(["image/jpeg", "image/png", "image/webp"]), data: z.string().min(1).max(Math.ceil(limits.maxEntryBytes * 4 / 3)) }).strict();
export const SelectionSchema = z.object({ sessionId: id, text: z.string().min(1).max(limits.maxIpcText), rangeCfi: z.string().max(4_000).optional(), rects: z.array(z.object({ x: z.number(), y: z.number(), width: z.number().nonnegative(), height: z.number().nonnegative() }).strict()).min(1).max(40) }).strict();
export const TranslationRequestSchema = z.object({ sessionId: id, selectionId: id }).strict();
export const ReaderModeSchema = z.enum(["continuous", "paginated"]);
export const PageLayoutSchema = z.enum(["single", "double"]);
export type PageLayout = z.infer<typeof PageLayoutSchema>;
export const AppearanceSchema = z.object({
  theme: z.enum(["system", "light", "dark", "sepia", "custom"]),
  backgroundColor: z.string().regex(/^#[0-9a-fA-F]{6}$/).optional(),
  fontColor: z.string().regex(/^#[0-9a-fA-F]{6}$/).optional(),
  fontSize: z.number().min(12).max(36),
  margin: z.number().min(16).max(120),
  lineHeight: z.number().min(1.1).max(2.5),
  paragraphSpacing: z.number().min(0).max(4),
  fontFamily: z.string().min(1).max(100).regex(/^[A-Za-z0-9 ]+$/),
}).strict().refine(value => value.theme !== "custom" || value.backgroundColor !== undefined, { message: "Custom themes require a background color", path: ["backgroundColor"] });
export type ReaderMode = z.infer<typeof ReaderModeSchema>;
export type Appearance = z.infer<typeof AppearanceSchema>;
export const SettingsSchema = z.object({ mode: ReaderModeSchema.optional(), pageLayout: PageLayoutSchema.optional(), appearance: AppearanceSchema.optional() }).strict();
export const LinkSchema = z.object({ sessionId: id, url: z.string().url().max(2_048).refine(url => new URL(url).protocol === "https:") }).strict();

export const RendererIntents = {
  getAppUpdateStatus: z.object({}).strict(),
  checkAppUpdates: z.object({}).strict(),
  installAppUpdate: z.object({}).strict(),
  chooseBooks: z.object({}).strict(),
  listLibrary: z.object({}).strict(),
  openSession: OpenSessionSchema,
  closeSession: CloseSessionSchema,
  removeBook: RemoveBookSchema,
  commitImport: CommitImportSchema.extend({ cover: CoverSchema.optional(), resolvedLocation: ReaderLocationSchema.optional() }),
  getReplacementLocation: z.object({ packageId: z.string().min(1).max(500) }).strict(),
  saveLocator: z.object({ sessionId: id, bookId: id, location: ReaderLocationSchema, progress: z.number().min(0).max(1).optional() }).strict(),
  saveSettings: SettingsSchema,
  getSettings: z.object({}).strict(),
  translateSelection: TranslationRequestSchema,
  copyTranslation: TranslationRequestSchema,
  copySelection: TranslationRequestSchema,
  registerTranslationSelection: SelectionSchema,
  clearTranslationSelection: z.object({}).strict(),
  getTranslationModelStatus: z.object({}).strict(),
  getDetailedTranslationModelStatus: z.object({}).strict(),
  loadTranslationModel: z.object({}).strict(),
  unloadTranslationModel: z.object({}).strict(),
  getTranslationProviders: z.object({}).strict(),
  saveTranslationProvider: ProviderConfigurationSchema,
  removeTranslationProvider: z.object({ provider: CloudProviderSchema }).strict(),
  setTranslationProvider: z.object({ provider: TranslationProviderSchema }).strict(),
  checkTranslationProviderAvailability: z.object({ provider: CloudProviderSchema }).strict(),
  getTranslationRequestStatus: TranslationRequestSchema,
  getPeerStatus: z.object({}).strict(),
  updatePeerSettings: z.object({
    librarySyncEnabled: z.boolean().optional(),
    credentialSyncEnabled: z.boolean().optional(),
    remoteOllamaEnabled: z.boolean().optional(),
    remoteAnkiEnabled: z.boolean().optional(),
    preventIdleSleepOnAc: z.boolean().optional(),
    customRelayUrl: z.string().max(256).nullable().optional(),
    deviceName: z.string().trim().min(1).max(80).optional(),
  }).strict(),
  startPeerPairing: z.object({}).strict(),
  confirmPeerPairing: z.object({ accepted: z.boolean() }).strict(),
  cancelPeerPairing: z.object({}).strict(),
  copyPairingTicket: z.object({}).strict(),
  unpairPeer: z.object({ endpointId: z.string().regex(/^[0-9a-f]{64}$/) }).strict(),
  resetPeerIdentity: z.object({}).strict(),
  resolvePeerFreshImport: z.object({ bookId: id, applyRemote: z.boolean() }).strict(),
  resolvePeerLegacyConflict: z.object({ bookId: id, choice: z.enum(["local", "remote"]) }).strict(),
  resolvePeerEditionCandidate: z.object({ bookId: id, apply: z.boolean() }).strict(),
  resolvePeerActiveSessionUpdate: z.object({ bookId: id, jumpToRemote: z.boolean() }).strict(),
  getPeerBookCatalog: z.object({ endpointId: z.string().regex(/^[0-9a-f]{64}$/) }).strict(),
  refreshPeerBookCatalog: z.object({ endpointId: z.string().regex(/^[0-9a-f]{64}$/) }).strict(),
  requestPeerBook: z.object({ endpointId: z.string().regex(/^[0-9a-f]{64}$/), contentHash: z.string().regex(/^[0-9a-f]{64}$/) }).strict(),
  chooseReceivedBooksDir: z.object({}).strict(),
  getAnkiStatus: z.object({}).strict(),
  checkAnkiHealth: z.object({}).strict(),
  onboardAnkiDeck: OnboardAnkiDeckInputSchema,
  updateAnkiSettings: UpdateAnkiSettingsInputSchema,
  submitAnkiWord: SubmitAnkiWordInputSchema,
  listAnkiJobs: z.object({}).strict(),
  retryAnkiJob: z.object({ jobId: id, regenerate: z.boolean().optional() }).strict(),
  downloadFont: z.object({ fontId: z.string().min(1).max(100) }).strict(),
  listFonts: z.object({}).strict(),
  getFontData: z.object({ fontId: z.string().min(1).max(100) }).strict(),
  openExternalLink: LinkSchema,
  openProofFixture: z.object({}).strict(),
} as const;
export type RendererIntentName = keyof typeof RendererIntents;
