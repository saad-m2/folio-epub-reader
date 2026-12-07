// @vitest-environment node
import { readFileSync } from "node:fs";
import { afterEach, describe, expect, it, vi } from "vitest";
import { LibraryRepository } from "../src/main/library";
import { TranslationStore } from "../src/main/translation-store";
import { TranslationCoordinator } from "../src/main/translation-coordinator";
import { CloudTranslationFailure, type CloudAdapters, type CloudTranslationAdapter, type CloudFailureCode } from "../src/main/cloud-translation-types";
import { CLOUD_PROVIDERS, type Availability, type CloudProvider, type ProviderConfiguration, type TranslationProvider } from "../src/shared/translation";

type ProviderId = CloudProvider;
type AvailabilityState = Availability["state"];
type AdapterFailure = Exclude<CloudFailureCode, "cancelled">;
type AdapterOutcome =
  | { outcome: "success"; text: string }
  | { outcome: "ambiguous"; diagnostic: "unclear" | "success" | AdapterFailure }
  | { outcome: AdapterFailure };
type AvailabilityOutcome = Availability | AdapterFailure;

type ProviderScript = {
  translate?: AdapterOutcome[];
  checkAvailability?: AvailabilityOutcome[];
};

type StepAvailability = Partial<Record<ProviderId, AvailabilityState>>;
type FixtureStep = {
  action:
    | {
        type: "translate";
        text: string;
        invalidateSelectionDuringAttempt?: ProviderId;
        invalidateBeforeDiagnostic?: ProviderId;
      }
    | { type: "checkAvailability"; provider: ProviderId };
  expect:
    | { result: { provider: ProviderId; text: string }; availability?: StepAvailability }
    | { error: CloudFailureCode; availability?: StepAvailability }
    | { state: AvailabilityState; availability?: StepAvailability };
};

type FixtureCase = {
  id: string;
  title: string;
  setup: {
    current: ProviderId | null;
    configured: ProviderId[];
    availability?: Partial<Record<ProviderId, AvailabilityState>>;
  };
  adapterScript: Partial<Record<ProviderId, ProviderScript>>;
  steps: FixtureStep[];
  expect: {
    attempts: { provider: ProviderId; currentBeforeAttempt: TranslationProvider | null }[];
    diagnostics: { provider: ProviderId; phrase: string }[];
    current: ProviderId | null;
    availability?: Partial<Record<ProviderId, AvailabilityState>>;
    /** Configured providers that must receive no adapter operation in this case. */
    silent?: ProviderId[];
  };
};

type Fixture = {
  schemaVersion: number;
  kind: string;
  providerOrder: ProviderId[];
  providers: { id: ProviderId; label: string }[];
  diagnosticPhrase: string;
  cases: FixtureCase[];
};

const fixture = JSON.parse(
  readFileSync(new URL("./fixtures/cloud-translation-routing.json", import.meta.url), "utf8"),
) as Fixture;

// Synthetic, non-secret values only. The fixture itself carries no credentials.
const configurations: Record<ProviderId, ProviderConfiguration> = {
  microsoft: { provider: "microsoft", apiKey: "fixture-key" },
  zpk: { provider: "zpk", applicationId: "fixture-app", apiKey: "fixture-key" },
  lara: { provider: "lara", accessKeyId: "fixture-id", accessKeySecret: "fixture-secret" },
  traduck: { provider: "traduck", apiKey: "fixture-key" },
  deepl: { provider: "deepl", apiKey: "fixture-key" },
};

const AMBIGUOUS_PROVIDERS: ProviderId[] = ["zpk", "lara"];
const repositories: LibraryRepository[] = [];
afterEach(() => { for (const repository of repositories.splice(0)) repository.close(); });

type Consumption = { declared: number; used: number };
type HarnessContext = {
  store: TranslationStore;
  attempts: { provider: ProviderId; currentBeforeAttempt: TranslationProvider | null }[];
  diagnostics: { provider: ProviderId; phrase: string }[];
  invalidateDuring: ProviderId | undefined;
  invalidateBeforeDiagnostic: ProviderId | undefined;
  valid: boolean;
  consumption: Record<ProviderId, { translate: Consumption; checkAvailability: Consumption }>;
};

function makeAdapter(provider: ProviderId, script: ProviderScript | undefined, context: HarnessContext): CloudTranslationAdapter {
  const translations = [...(script?.translate ?? [])];
  const checks = [...(script?.checkAvailability ?? [])];
  return {
    async translate(_text, _configuration, signal, isCurrent) {
      if (signal.aborted) throw new CloudTranslationFailure("cancelled");
      context.attempts.push({ provider, currentBeforeAttempt: context.store.getCurrent() });
      context.consumption[provider].translate.used += 1;
      if (context.invalidateDuring === provider) {
        context.valid = false;
        context.invalidateDuring = undefined;
      }
      const outcome = translations.shift();
      if (!outcome) throw new Error(`Unexpected translate attempt for ${provider}`);
      if (outcome.outcome === "success") return { text: outcome.text };
      if (outcome.outcome === "ambiguous") {
        if (!AMBIGUOUS_PROVIDERS.includes(provider)) throw new Error(`Ambiguous outcome is only valid for ZPK/Lara, not ${provider}`);
        // Model the real adapters: the one fixed diagnostic probe runs only
        // while this operation is still current. A throwing isCurrent callback
        // cancels without sending the probe.
        if (context.invalidateBeforeDiagnostic === provider) {
          context.valid = false;
          context.invalidateBeforeDiagnostic = undefined;
        }
        if (signal.aborted || isCurrent?.() === false) throw new CloudTranslationFailure("cancelled");
        context.diagnostics.push({ provider, phrase: fixture.diagnosticPhrase });
        if (outcome.diagnostic === "unclear") throw new CloudTranslationFailure("exhausted");
        if (outcome.diagnostic === "success") throw new CloudTranslationFailure("service_error");
        throw new CloudTranslationFailure(outcome.diagnostic);
      }
      throw new CloudTranslationFailure(outcome.outcome);
    },
    async checkAvailability(_configuration, signal) {
      if (signal.aborted) throw new CloudTranslationFailure("cancelled");
      context.consumption[provider].checkAvailability.used += 1;
      const outcome = checks.shift();
      if (outcome === undefined) throw new Error(`Unexpected availability check for ${provider}`);
      if (typeof outcome === "string") throw new CloudTranslationFailure(outcome);
      return outcome;
    },
  };
}

function createHarness(testCase: FixtureCase) {
  const repository = new LibraryRepository(":memory:");
  repositories.push(repository);
  const store = new TranslationStore(repository, {
    isEncryptionAvailable: () => true,
    encryptString: value => Buffer.from(value).reverse(),
    decryptString: value => Buffer.from(value).reverse().toString(),
  });
  // A missing saved state defaults to Ollama; an explicit null models a fresh
  // cloud setup with no current provider selected.
  if (testCase.setup.current === null) repository.writeTranslationState(JSON.stringify({ version: 2, current: null, providers: {} }));
  for (const provider of testCase.setup.configured) store.saveConfiguration(configurations[provider]);
  for (const [provider, state] of Object.entries(testCase.setup.availability ?? {})) {
    store.setAvailability(provider as ProviderId, { state: state as AvailabilityState });
  }
  if (testCase.setup.current) store.setCurrent(testCase.setup.current);

  const context: HarnessContext = {
    store,
    attempts: [],
    diagnostics: [],
    invalidateDuring: undefined,
    invalidateBeforeDiagnostic: undefined,
    valid: true,
    consumption: Object.fromEntries(CLOUD_PROVIDERS.map(provider => [provider, {
      translate: { declared: testCase.adapterScript[provider]?.translate?.length ?? 0, used: 0 },
      checkAvailability: { declared: testCase.adapterScript[provider]?.checkAvailability?.length ?? 0, used: 0 },
    }])) as HarnessContext["consumption"],
  };
  const adapters = Object.fromEntries(
    CLOUD_PROVIDERS.map(provider => [provider, makeAdapter(provider, testCase.adapterScript[provider], context)]),
  ) as CloudAdapters;
  const local = {
    translate: vi.fn(async () => ({ text: "Local English" })),
    cancelActiveTranslation: vi.fn(),
    unload: vi.fn(async () => ({ state: "unloaded" as const })),
  };
  return Object.assign(context, { coordinator: new TranslationCoordinator(store, adapters, local), local });
}

function assertAvailability(harness: ReturnType<typeof createHarness>, expected: StepAvailability | undefined): void {
  for (const [provider, state] of Object.entries(expected ?? {})) {
    expect(harness.store.getAvailability(provider as ProviderId).state).toBe(state);
  }
}

async function runStep(harness: ReturnType<typeof createHarness>, step: FixtureStep): Promise<void> {
  // Validity and invalidation are per request: every step starts from a fresh
  // selection token so earlier cancellation cannot leak into a later request.
  harness.valid = true;
  harness.invalidateDuring = undefined;
  harness.invalidateBeforeDiagnostic = undefined;

  if (step.action.type === "translate") {
    harness.invalidateDuring = step.action.invalidateSelectionDuringAttempt;
    harness.invalidateBeforeDiagnostic = step.action.invalidateBeforeDiagnostic;
    const translation = harness.coordinator.translate(step.action.text, () => harness.valid);
    if ("result" in step.expect) {
      await expect(translation).resolves.toEqual(step.expect.result);
    } else if ("error" in step.expect) {
      await expect(translation).rejects.toMatchObject({ code: step.expect.error });
    } else {
      throw new Error("Translate step cannot expect an availability state");
    }
    assertAvailability(harness, step.expect.availability);
    return;
  }

  const check = harness.coordinator.checkAvailability(step.action.provider);
  if ("state" in step.expect) await expect(check).resolves.toBeDefined();
  else if ("error" in step.expect) await expect(check).rejects.toMatchObject({ code: step.expect.error });
  else throw new Error("Availability step cannot expect a translation result");
  if ("state" in step.expect) expect(harness.store.getAvailability(step.action.provider).state).toBe(step.expect.state);
  assertAvailability(harness, step.expect.availability);
}

describe("cloud translation routing conformance fixture", () => {
  it("declares stable unique case IDs and the fixed five-provider order", () => {
    expect(fixture.schemaVersion).toBe(1);
    expect(fixture.kind).toBe("leaf.cloud-translation.routing-conformance");
    expect(fixture.providerOrder).toEqual([...CLOUD_PROVIDERS]);
    expect(fixture.providers.map(provider => provider.id)).toEqual([...CLOUD_PROVIDERS]);
    const ids = fixture.cases.map(testCase => testCase.id);
    expect(new Set(ids).size).toBe(ids.length);
    expect(ids.every(id => /^RT-\d{3}$/.test(id))).toBe(true);
  });

  it("covers every provider ID and contains no credentials, CFI, or generated book text", () => {
    const covered = new Set<ProviderId>();
    for (const testCase of fixture.cases) {
      for (const provider of testCase.setup.configured) covered.add(provider);
      for (const attempt of testCase.expect.attempts) covered.add(attempt.provider);
    }
    expect([...CLOUD_PROVIDERS].every(provider => covered.has(provider))).toBe(true);

    const caseData = JSON.stringify(fixture.cases);
    expect(caseData).not.toMatch(/cfi|apiKey|accessKey|accessKeySecret|secret|authorization|bearer|token/i);
    for (const testCase of fixture.cases) {
      for (const step of testCase.steps) {
        if (step.action.type === "translate") expect(step.action.text).toBe("Hallo Welt.");
      }
    }
  });

  it("only scripts ambiguous probes for ZPK/Lara and keeps translations visibly distinct from the diagnostic", () => {
    const successTexts: string[] = [];
    for (const testCase of fixture.cases) {
      for (const [provider, script] of Object.entries(testCase.adapterScript)) {
        for (const outcome of script?.translate ?? []) {
          if (outcome.outcome === "ambiguous") expect(AMBIGUOUS_PROVIDERS).toContain(provider);
          if (outcome.outcome === "success") successTexts.push(outcome.text);
        }
      }
      for (const diagnostic of testCase.expect.diagnostics) expect(AMBIGUOUS_PROVIDERS).toContain(diagnostic.provider);
    }
    expect(successTexts.length).toBeGreaterThan(0);
    for (const text of successTexts) {
      expect(text).not.toBe(fixture.diagnosticPhrase);
      expect(text).not.toBe("Hallo Welt.");
      expect(text.startsWith("Synthetic English: ")).toBe(true);
    }
  });

  it("declares silent providers without scripts or attempts, and availability only for configured providers", () => {
    for (const testCase of fixture.cases) {
      for (const provider of testCase.expect.silent ?? []) {
        expect(testCase.setup.configured).toContain(provider);
        expect(testCase.adapterScript[provider]?.translate ?? []).toHaveLength(0);
        expect(testCase.adapterScript[provider]?.checkAvailability ?? []).toHaveLength(0);
        expect(testCase.expect.attempts.some(attempt => attempt.provider === provider)).toBe(false);
      }
      for (const provider of Object.keys(testCase.setup.availability ?? {})) {
        expect(testCase.setup.configured).toContain(provider as ProviderId);
      }
      for (const provider of Object.keys(testCase.adapterScript)) {
        expect(testCase.setup.configured).toContain(provider as ProviderId);
      }
    }
  });

  for (const testCase of fixture.cases) {
    it(`${testCase.id} — ${testCase.title}`, async () => {
      const harness = createHarness(testCase);
      for (const step of testCase.steps) await runStep(harness, step);

      expect(harness.attempts).toEqual(testCase.expect.attempts);
      expect(harness.diagnostics).toEqual(testCase.expect.diagnostics);
      expect(harness.store.getCurrent()).toBe(testCase.expect.current);
      for (const [provider, state] of Object.entries(testCase.expect.availability ?? {})) {
        expect(harness.store.getAvailability(provider as ProviderId).state).toBe(state);
      }
      // Every declared adapter outcome must be consumed. Unscripted operations
      // fail loudly in the adapter, so silent providers are the intended
      // "not attempted" design rather than a quietly ignored script.
      for (const provider of CLOUD_PROVIDERS) {
        expect(harness.consumption[provider].translate.used).toBe(harness.consumption[provider].translate.declared);
        expect(harness.consumption[provider].checkAvailability.used).toBe(harness.consumption[provider].checkAvailability.declared);
      }
      for (const provider of testCase.expect.silent ?? []) {
        expect(harness.attempts.some(attempt => attempt.provider === provider)).toBe(false);
      }
      expect(harness.local.translate).not.toHaveBeenCalled();
    });
  }
});
