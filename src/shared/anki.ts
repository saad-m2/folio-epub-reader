import { z } from "zod";

export const ANKI_JOB_STATUSES = [
  "queued",
  "generating",
  "ready_for_anki",
  "placing",
  "syncing",
  "completed",
  "duplicate",
  "failed",
] as const;

export const AnkiJobStatusSchema = z.enum(ANKI_JOB_STATUSES);
export type AnkiJobStatus = z.infer<typeof AnkiJobStatusSchema>;

export const AnkiPlacementStrategySchema = z.enum(["subdeck", "default"]);
export type AnkiPlacementStrategy = z.infer<typeof AnkiPlacementStrategySchema>;

export const AnkiProfileIdSchema = z
  .string()
  .trim()
  .min(1)
  .max(100)
  .regex(/^[a-z0-9][a-z0-9_-]*$/)
  .refine((id) => !/^(con|aux|prn|nul|com\d|lpt\d)$/.test(id), "Reserved profile id");

export const AnkiTagSchema = z
  .string()
  .trim()
  .min(1)
  .max(80)
  .regex(/^[\p{L}\p{N}_:.+-]+$/u)
  .refine((tag) => !/^autoanki-job-/i.test(tag), "Reserved tag prefix");

export const AnkiDeckProfileSummarySchema = z.object({
  id: AnkiProfileIdSchema,
  ankiProfile: z.string().max(256).optional(),
  deckName: z.string().min(1).max(256),
  modelName: z.string().min(1).max(256),
  fields: z.array(z.string().min(1).max(256)).min(1).max(64),
  keyField: z.string().min(1).max(256),
  placement: AnkiPlacementStrategySchema,
  subdeckSuffix: z.string().min(1).max(128),
  targetDeckName: z.string().min(1).max(384),
  defaultTags: z.array(AnkiTagSchema).max(32),
  sampleCount: z.number().int().nonnegative(),
  createdAt: z.string(),
  updatedAt: z.string(),
}).strict();
export type AnkiDeckProfileSummary = z.infer<typeof AnkiDeckProfileSummarySchema>;

export const CODEX_REASONING_EFFORT_FALLBACKS = ["none", "minimal", "low", "medium", "high", "xhigh"] as const;
export const CodexReasoningEffortSchema = z
  .string()
  .trim()
  .min(1)
  .max(32)
  .regex(/^[a-z0-9_-]+$/);
export type CodexReasoningEffort = z.infer<typeof CodexReasoningEffortSchema>;

export const CodexModelOptionSchema = z.object({
  slug: z.string().min(1).max(128),
  displayName: z.string().min(1).max(128).optional(),
  defaultReasoningLevel: z.string().min(1).max(32).optional(),
  supportedReasoningLevels: z.array(z.string().min(1).max(32)).max(16).optional(),
}).strict();
export type CodexModelOption = z.infer<typeof CodexModelOptionSchema>;

export const AnkiGeneratedCardSchema = z.object({
  lemma: z.string().min(1).max(300),
  fields: z.record(z.string(), z.string().max(12_000)),
  tags: z.array(AnkiTagSchema).max(32),
  usedModel: z.string().min(1).max(128).nullable().optional(),
  usedReasoningEffort: z.string().min(1).max(32).nullable().optional(),
}).strict();
export type AnkiGeneratedCard = z.infer<typeof AnkiGeneratedCardSchema>;

export const AnkiCardJobSchema = z.object({
  id: z.string().uuid(),
  ankiProfile: z.string().max(256).optional(),
  word: z.string().min(1).max(300),
  context: z.string().max(6_000).nullable(),
  notes: z.string().max(2_000).nullable(),
  source: z.string().min(1).max(128),
  deckId: z.string().min(1).max(100),
  tags: z.array(AnkiTagSchema).max(32),
  allowDuplicate: z.boolean(),
  status: AnkiJobStatusSchema,
  generated: AnkiGeneratedCardSchema.nullable(),
  ankiNoteId: z.number().int().nullable(),
  placementChecked: z.boolean().optional(),
  targetDeckName: z.string().max(384).nullable(),
  error: z.string().max(1_000).nullable(),
  attempts: z.number().int().nonnegative(),
  createdAt: z.string(),
  updatedAt: z.string(),
  retryAt: z.number().int().nonnegative(),
}).strict();
export type AnkiCardJob = z.infer<typeof AnkiCardJobSchema>;

export const AnkiSettingsConfigSchema = z.object({
  activeDeckId: z.string().min(1).max(100).nullable(),
  ankiConnectUrl: z.string().min(1).max(256),
  codexCommand: z.string().min(1).max(256),
  codexModel: z.string().min(1).max(128).nullable(),
  codexReasoningEffort: CodexReasoningEffortSchema.nullable(),
  codexTimeoutMs: z.number().int().min(10_000).max(600_000),
  autoSync: z.boolean(),
  workerPollIntervalMs: z.number().int().min(500).max(60_000),
  ankiRetryIntervalMs: z.number().int().min(2_000).max(300_000),
}).strict();
export type AnkiSettingsConfig = z.infer<typeof AnkiSettingsConfigSchema>;

export const AnkiStatusViewSchema = z.object({
  config: AnkiSettingsConfigSchema,
  activeDeckId: z.string().nullable(),
  profiles: z.array(AnkiDeckProfileSummarySchema),
  jobs: z.array(AnkiCardJobSchema),
  workerRunning: z.boolean(),
}).strict();
export type AnkiStatusView = z.infer<typeof AnkiStatusViewSchema>;

export const AnkiHealthViewSchema = z.object({
  codex: z.object({
    available: z.boolean(),
    version: z.string().optional(),
    availableModels: z.array(CodexModelOptionSchema).max(64).optional(),
    error: z.string().optional(),
  }).strict(),
  anki: z.object({
    reachable: z.boolean(),
    version: z.number().int().optional(),
    activeProfile: z.string().optional(),
    decks: z.array(z.string()),
    error: z.string().optional(),
  }).strict(),
}).strict();
export type AnkiHealthView = z.infer<typeof AnkiHealthViewSchema>;

export const SubmitAnkiWordInputSchema = z.object({
  word: z.string().trim().min(1).max(300),
  context: z.string().trim().max(6_000).nullable().optional(),
  notes: z.string().trim().max(2_000).nullable().optional(),
  deckId: AnkiProfileIdSchema.optional(),
  tags: z.array(AnkiTagSchema).max(32).optional(),
  allowDuplicate: z.boolean().optional(),
  source: z.string().trim().min(1).max(128).optional(),
  requestId: z.string().uuid().optional(),
}).strict();
export type SubmitAnkiWordInput = z.infer<typeof SubmitAnkiWordInputSchema>;

export const OnboardAnkiDeckInputSchema = z.object({
  deckName: z.string().trim().min(1).max(256),
  profileId: AnkiProfileIdSchema.optional(),
  modelName: z.string().trim().min(1).max(256).optional(),
  instructions: z.string().trim().max(2_000).optional(),
  samples: z.boolean().optional(),
  placement: AnkiPlacementStrategySchema.optional(),
  subdeckSuffix: z.string().trim().min(1).max(128).optional(),
}).strict();
export type OnboardAnkiDeckInput = z.infer<typeof OnboardAnkiDeckInputSchema>;

export const UpdateAnkiSettingsInputSchema = z.object({
  activeDeckId: AnkiProfileIdSchema.nullable().optional(),
  ankiConnectUrl: z.string().trim().min(1).max(256).optional(),
  codexCommand: z.string().trim().min(1).max(256).optional(),
  codexModel: z.string().trim().max(128).nullable().optional(),
  codexReasoningEffort: CodexReasoningEffortSchema.nullable().optional(),
  autoSync: z.boolean().optional(),
}).strict();
export type UpdateAnkiSettingsInput = z.infer<typeof UpdateAnkiSettingsInputSchema>;

export function isActiveAnkiJob(status: AnkiJobStatus): boolean {
  return status === "queued"
    || status === "generating"
    || status === "ready_for_anki"
    || status === "placing"
    || status === "syncing";
}

export function ankiJobStatusLabel(status: AnkiJobStatus): string {
  switch (status) {
    case "queued": return "Queued";
    case "generating": return "Generating card…";
    case "ready_for_anki": return "Waiting for Anki…";
    case "placing": return "Placing in deck…";
    case "syncing": return "Syncing AnkiWeb…";
    case "completed": return "Added to Anki";
    case "duplicate": return "Already in deck";
    case "failed": return "Failed";
  }
}
