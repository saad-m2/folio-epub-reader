// @vitest-environment node
import { createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createCloudAdapters } from "../src/main/cloud-adapters";
import type { CloudFailureCode } from "../src/main/cloud-translation-types";
import {
  CLOUD_PROVIDERS,
  ProviderConfigurationSchema,
  type CloudProvider,
  type ProviderConfiguration,
} from "../src/shared/translation";

type FixtureResponse =
  | { status: number; json: unknown }
  | { status: number; raw: string };

type RequestTextKind = "selection" | "probe" | "none";

type ExpectedRequest = {
  url: string;
  method: "GET" | "POST";
  redirect: "error";
  textKind: RequestTextKind;
  headers: Record<string, string>;
  body?: unknown;
};

type FixtureCase = {
  id: string;
  title: string;
  provider: CloudProvider;
  operation: "translate" | "checkAvailability";
  configuration: string;
  input?: "selection";
  responses: FixtureResponse[];
  expect: {
    requests: ExpectedRequest[];
    rejects?: CloudFailureCode;
  };
};

type Fixture = {
  schemaVersion: number;
  kind: string;
  fixedClock: string;
  syntheticSelectionText: string;
  syntheticProbePhrase: string;
  redirectPolicy: "error";
  providers: { id: CloudProvider; label: string }[];
  operations: string[];
  syntheticConfigurations: Record<string, ProviderConfiguration>;
  cases: FixtureCase[];
};

// The fixture is the language-neutral artifact shared with the Android runner.
// It contains synthetic canary text and synthetic non-secret credentials only.
const fixture = JSON.parse(
  readFileSync(new URL("./fixtures/cloud-provider-request-auth.json", import.meta.url), "utf8"),
) as Fixture;

// Any accidental fallback to the built-in fetch fails the test instead of
// reaching a live provider. Every case injects a queued fake transport.
const liveFetchGuard = vi.fn<typeof fetch>(() => {
  throw new Error("global fetch must not be used");
});

beforeEach(() => {
  // The desktop adapters read the wall clock directly for Lara signing.
  vi.useFakeTimers({ now: new Date(fixture.fixedClock), toFake: ["Date"] });
  liveFetchGuard.mockClear();
  vi.stubGlobal("fetch", liveFetchGuard);
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

function queuedFetcher(responses: FixtureResponse[]) {
  const pending = [...responses];
  return vi.fn<typeof fetch>(async () => {
    const next = pending.shift();
    if (!next) throw new Error("unexpected request");
    if ("raw" in next) return new Response(next.raw, { status: next.status });
    return Response.json(next.json, { status: next.status });
  });
}

function expectTextSplit(expected: ExpectedRequest, init: RequestInit | undefined, label: string): void {
  const expectedRequest = JSON.stringify(expected);
  const actualRequest = JSON.stringify(init);

  if (expected.textKind === "selection") {
    expect(expectedRequest, label).toContain(fixture.syntheticSelectionText);
    expect(expectedRequest, label).not.toContain(fixture.syntheticProbePhrase);
    expect(actualRequest, label).toContain(fixture.syntheticSelectionText);
    expect(actualRequest, label).not.toContain(fixture.syntheticProbePhrase);
  } else if (expected.textKind === "probe") {
    expect(expectedRequest, label).toContain(fixture.syntheticProbePhrase);
    expect(expectedRequest, label).not.toContain(fixture.syntheticSelectionText);
    expect(actualRequest, label).toContain(fixture.syntheticProbePhrase);
    expect(actualRequest, label).not.toContain(fixture.syntheticSelectionText);
  } else {
    expect(actualRequest, label).not.toContain(fixture.syntheticSelectionText);
    expect(actualRequest, label).not.toContain(fixture.syntheticProbePhrase);
  }
}

async function runCase(testCase: FixtureCase): Promise<void> {
  const fetcher = queuedFetcher(testCase.responses);
  const adapter = createCloudAdapters({ fetcher })[testCase.provider];
  const configuration = fixture.syntheticConfigurations[testCase.configuration];
  expect(configuration, testCase.id).toBeDefined();

  const signal = new AbortController().signal;
  const operation = testCase.operation === "translate"
    ? adapter.translate(fixture.syntheticSelectionText, configuration, signal)
    : adapter.checkAvailability(configuration, signal);

  if (testCase.expect.rejects) {
    await expect(operation).rejects.toMatchObject({ code: testCase.expect.rejects });
  } else {
    await expect(operation).resolves.toBeDefined();
  }

  expect(fetcher, testCase.id).toHaveBeenCalledTimes(testCase.expect.requests.length);

  testCase.expect.requests.forEach((expected, index) => {
    const label = `${testCase.id} request ${index + 1}`;
    const call = fetcher.mock.calls[index];
    expect(call, label).toBeDefined();
    const [url, init] = call!;

    expect(url, label).toBe(expected.url);
    expect(init?.method, label).toBe(expected.method);
    expect(expected.redirect, label).toBe(fixture.redirectPolicy);
    expect(init?.redirect, label).toBe(expected.redirect);
    expect(init?.headers, label).toEqual(expected.headers);

    if (expected.body === undefined) {
      expect(init?.body, label).toBeUndefined();
    } else {
      expect(typeof init?.body, label).toBe("string");
      // Parsed comparison keeps the cases independent of JSON property order.
      expect(JSON.parse(String(init?.body)), label).toEqual(expected.body);
    }

    expectTextSplit(expected, init, label);
  });

  expect(liveFetchGuard, testCase.id).not.toHaveBeenCalled();
}

describe("cloud provider request/auth fixture", () => {
  it("declares the language-neutral schema and safe synthetic values", () => {
    expect(fixture.schemaVersion).toBe(1);
    expect(fixture.kind).toBe("leaf.cloud-provider.request-auth-conformance");
    expect(fixture.providers.map(provider => provider.id)).toEqual([...CLOUD_PROVIDERS]);
    expect(fixture.operations).toEqual(["translate", "checkAvailability"]);
    expect(fixture.redirectPolicy).toBe("error");
    expect(fixture.syntheticProbePhrase).toBe("Guten Tag.");
    expect(fixture.syntheticSelectionText.trim()).not.toBe("");
    expect(fixture.syntheticSelectionText).not.toBe(fixture.syntheticProbePhrase);
    expect(Number.isNaN(Date.parse(fixture.fixedClock))).toBe(false);

    for (const [name, configuration] of Object.entries(fixture.syntheticConfigurations)) {
      expect(ProviderConfigurationSchema.safeParse(configuration).success, name).toBe(true);
    }
  });

  it("covers every provider and both operations", () => {
    for (const provider of CLOUD_PROVIDERS) {
      const providerCases = fixture.cases.filter(testCase => testCase.provider === provider);
      expect(providerCases.some(testCase => testCase.operation === "translate"), provider).toBe(true);
      expect(providerCases.some(testCase => testCase.operation === "checkAvailability"), provider).toBe(true);
    }
  });

  it("declares unique cases with one synthetic trigger per expected request", () => {
    const ids = fixture.cases.map(testCase => testCase.id);
    expect(new Set(ids).size).toBe(ids.length);

    for (const testCase of fixture.cases) {
      expect(testCase.expect.requests.length, testCase.id).toBeGreaterThan(0);
      expect(testCase.responses.length, testCase.id).toBe(testCase.expect.requests.length);
    }
  });

  it("keeps selection, fixed probe, and text-free requests distinct", () => {
    for (const testCase of fixture.cases) {
      for (const request of testCase.expect.requests) {
        const serialized = JSON.stringify(request);
        if (request.textKind === "selection") {
          expect(serialized, testCase.id).toContain(fixture.syntheticSelectionText);
          expect(serialized, testCase.id).not.toContain(fixture.syntheticProbePhrase);
        } else if (request.textKind === "probe") {
          expect(serialized, testCase.id).toContain(fixture.syntheticProbePhrase);
          expect(serialized, testCase.id).not.toContain(fixture.syntheticSelectionText);
        } else {
          expect(serialized, testCase.id).not.toContain(fixture.syntheticSelectionText);
          expect(serialized, testCase.id).not.toContain(fixture.syntheticProbePhrase);
        }
      }
    }
  });

  it("pins Lara signing to the fixed clock and synthetic fake keys", () => {
    const date = new Date(fixture.fixedClock).toUTCString();
    expect(date).toBe("Thu, 15 Jan 2026 12:34:56 GMT");

    const lara = fixture.syntheticConfigurations.lara;
    if (lara.provider !== "lara") throw new Error("Lara fixture configuration missing");
    const body = JSON.stringify({ id: lara.accessKeyId });
    const digest = createHash("md5").update(body).digest("base64");
    const signature = createHmac("sha256", lara.accessKeySecret)
      .update(`POST\n/v2/auth\n${digest}\napplication/json\n${date}`)
      .digest("base64");

    const laraRequests = fixture.cases.filter(testCase => testCase.provider === "lara")
      .flatMap(testCase => testCase.expect.requests);
    const authRequests = laraRequests.filter(request => request.url.endsWith("/v2/auth"));
    expect(authRequests.length).toBeGreaterThan(0);
    for (const request of authRequests) {
      expect(request.body).toEqual({ id: lara.accessKeyId });
      expect(request.headers["X-Lara-Date"]).toBe(date);
      expect(request.headers["Content-MD5"]).toBe(digest);
      expect(request.headers.authorization).toBe(`Lara:${signature}`);
    }

    const translateRequests = laraRequests.filter(request => request.url.endsWith("/v2/translate"));
    expect(translateRequests.length).toBeGreaterThan(0);
    for (const request of translateRequests) {
      expect(request.headers["X-No-Trace"]).toBe("true");
      expect(request.headers["X-Lara-Date"]).toBe(date);
    }
  });

  it("does not fall back to the built-in fetch", async () => {
    const testCase = fixture.cases.find(candidate =>
      candidate.provider === "microsoft" && candidate.operation === "translate"
    );
    if (!testCase) throw new Error("Microsoft translate case missing");
    await runCase(testCase);
    expect(liveFetchGuard).not.toHaveBeenCalled();
  });

  it.each(fixture.cases)("$id: $title", async testCase => {
    await runCase(testCase);
  });
});
