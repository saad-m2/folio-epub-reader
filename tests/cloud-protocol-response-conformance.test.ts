// @vitest-environment node
import { readFileSync } from "node:fs";
import { describe, expect, it, vi } from "vitest";
import { createCloudAdapters } from "../src/main/cloud-adapters";
import type { CloudFailureCode } from "../src/main/cloud-translation-types";
import {
  CLOUD_PROVIDERS,
  type Availability,
  type CloudProvider,
  type ProviderConfiguration,
} from "../src/shared/translation";

type AvailabilityState = Availability["state"];

type FixtureResponse =
  | { status: number; json: unknown }
  | { status: number; raw: string }
  | { status: number; bytes: number[] }
  | { transport: "network" | "stall" | "stalled-body" | "oversized-stream" };

type FixtureExpectation =
  | { requests: number; result: { text: string } }
  | { requests: number; error: CloudFailureCode }
  | { requests: number; availability: AvailabilityState };

type FixtureCase = {
  id: string;
  title: string;
  provider: CloudProvider;
  operation: "translate" | "checkAvailability";
  responses: FixtureResponse[];
  timeoutMs?: number;
  abort?: "before";
  abortDuringRequest?: number;
  expect: FixtureExpectation;
};

type Fixture = {
  schemaVersion: number;
  kind: string;
  providers: { id: CloudProvider; label: string }[];
  operations: string[];
  outcomes: {
    errorCodes: CloudFailureCode[];
    availabilityStates: AvailabilityState[];
  };
  classificationRules: Record<string, string[]>;
  deliberateMissingCoverage: string[];
  syntheticTranslateText: string;
  syntheticProbePhrase: string;
  cases: FixtureCase[];
};

// The fixture is the language-neutral artifact shared with the Android runner.
// Keep it free of credentials, real book text, metadata, and coordinator routing.
const fixture = JSON.parse(
  readFileSync("tests/fixtures/cloud-protocol-responses.json", "utf8"),
) as Fixture;

// Synthetic, non-secret values only. The fixture itself carries no credentials.
const configurations: Record<CloudProvider, ProviderConfiguration> = {
  microsoft: { provider: "microsoft", apiKey: "fixture-key", region: "westeurope" },
  zpk: { provider: "zpk", applicationId: "fixture-app", apiKey: "fixture-key" },
  lara: { provider: "lara", accessKeyId: "fixture-id", accessKeySecret: "fixture-secret" },
  traduck: { provider: "traduck", apiKey: "fixture-key" },
  deepl: { provider: "deepl", apiKey: "fixture-key:fx" },
};

function toResponse(spec: FixtureResponse): Response | Promise<never> {
  if ("transport" in spec) {
    switch (spec.transport) {
      case "network":
        return Promise.reject(new Error("synthetic transport failure"));
      case "stall":
        return new Promise<never>(() => {});
      case "stalled-body":
        return new Response(new ReadableStream<Uint8Array>({ start() {}, cancel() {} }));
      case "oversized-stream":
        return new Response(new ReadableStream<Uint8Array>({
          pull(controller) { controller.enqueue(new Uint8Array(270_000)); },
        }));
    }
  }
  const init = { status: spec.status };
  if ("json" in spec) return Response.json(spec.json, init);
  if ("raw" in spec) return new Response(spec.raw, init);
  return new Response(new Uint8Array(spec.bytes), init);
}

async function runCase(testCase: FixtureCase): Promise<void> {
  const responses = [...testCase.responses];
  const controller = new AbortController();
  let requestIndex = 0;
  const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => {
    requestIndex += 1;
    const spec = responses.shift();
    if (!spec) throw new Error(`Unexpected request ${requestIndex} for ${testCase.id}`);
    if (testCase.abortDuringRequest === requestIndex) controller.abort();
    return await toResponse(spec);
  });
  const adapters = createCloudAdapters({ fetcher, timeoutMs: testCase.timeoutMs ?? 30_000 });
  const adapter = adapters[testCase.provider];
  const configuration = configurations[testCase.provider];
  if (testCase.abort === "before") controller.abort();
  const operation = testCase.operation === "translate"
    ? adapter.translate(fixture.syntheticTranslateText, configuration, controller.signal)
    : adapter.checkAvailability(configuration, controller.signal);

  if ("result" in testCase.expect) {
    await expect(operation).resolves.toEqual(testCase.expect.result);
  } else if ("availability" in testCase.expect) {
    await expect(operation).resolves.toEqual({ state: testCase.expect.availability });
  } else {
    await expect(operation).rejects.toMatchObject({
      code: testCase.expect.error,
      message: testCase.expect.error,
    });
  }
  // Exact call count catches silent SDK retries and unexpected extra probes.
  expect(fetcher).toHaveBeenCalledTimes(testCase.expect.requests);
}

describe("cloud provider protocol response fixture", () => {
  it("is stable and covers every provider and operation", () => {
    expect(fixture.schemaVersion).toBe(1);
    expect(fixture.kind).toBe("leaf.cloud-provider.protocol-response-conformance");
    expect(fixture.providers.map(provider => provider.id)).toEqual([...CLOUD_PROVIDERS]);
    expect(fixture.syntheticProbePhrase).toBe("Guten Tag.");
    expect(fixture.operations).toEqual(["translate", "checkAvailability"]);

    const ids = fixture.cases.map(testCase => testCase.id);
    expect(new Set(ids).size).toBe(ids.length);

    for (const provider of CLOUD_PROVIDERS) {
      const providerCases = fixture.cases.filter(testCase => testCase.provider === provider);
      expect(providerCases.some(testCase => testCase.operation === "translate")).toBe(true);
      expect(providerCases.some(testCase => testCase.operation === "checkAvailability")).toBe(true);
    }
  });

  it("uses only documented normalized outcomes and records deliberate gaps", () => {
    const errors = new Set<CloudFailureCode>(fixture.outcomes.errorCodes);
    const states = new Set<AvailabilityState>(fixture.outcomes.availabilityStates);

    for (const testCase of fixture.cases) {
      expect(testCase.responses.length, testCase.id).toBeGreaterThan(0);
      expect(testCase.expect.requests, testCase.id).toBeGreaterThanOrEqual(0);
      if ("error" in testCase.expect) expect(errors.has(testCase.expect.error), testCase.id).toBe(true);
      if ("availability" in testCase.expect) expect(states.has(testCase.expect.availability), testCase.id).toBe(true);
    }

    for (const distinction of ["exhausted", "rate_limited", "authentication", "unknown", "service_error"]) {
      expect(fixture.classificationRules[distinction]?.length, distinction).toBeGreaterThan(0);
    }
    expect(fixture.deliberateMissingCoverage.length).toBeGreaterThan(0);
  });

  it.each(fixture.cases)("$id: $title", async testCase => {
    await runCase(testCase);
  });
});
