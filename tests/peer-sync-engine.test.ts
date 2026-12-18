import { describe, expect, it } from "vitest";
import { buildSyncReconciliationPlan } from "../src/shared/peer-sync";
import { generateQrSvg, generateQrSvgDataUri } from "../src/main/qr-svg";

const HASH_1 = "1".repeat(64);
const HASH_2 = "2".repeat(64);
const HASH_3 = "3".repeat(64);
const DEV_DESKTOP = "11111111-1111-4111-8111-111111111111";
const DEV_ANDROID = "22222222-2222-4222-8222-222222222222";
const BOOK_ID_1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const BOOK_ID_2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

describe("E08 cross-device sync reconciliation engine", () => {
  it("protects freshly imported / re-added confirmed-deletion books at 0% instead of auto-applying remote progress", () => {
    const plan = buildSyncReconciliationPlan({
      localNowMs: 100_000,
      peerNowMs: 100_500,
      credentialSyncBothEnabled: false,
      localBooks: [
        {
          bookId: BOOK_ID_1,
          entry: {
            contentHash: HASH_1,
            title: "Der Prozess",
            location: null,
            overallProgress: 0,
            lastOpenedAt: 0,
            positionUpdatedAt: 0,
            positionUpdatedBy: null,
            positionSyncInitialized: false,
          },
        },
      ],
      remoteBooks: [
        {
          contentHash: HASH_1,
          title: "Der Prozess",
          location: { href: "ch5.xhtml", resourceProgress: 0.62 },
          overallProgress: 0.62,
          lastOpenedAt: 90_000,
          positionUpdatedAt: 85_000,
          positionUpdatedBy: DEV_DESKTOP,
          positionSyncInitialized: true,
        },
      ],
    });

    expect(plan.positionsToApply).toHaveLength(0);
    expect(plan.freshImportPrompts).toHaveLength(1);
    expect(plan.freshImportPrompts[0]).toMatchObject({
      bookId: BOOK_ID_1,
      remoteProgress: 0.62,
    });
  });

  it("detects first-sync legacy conflicts when both sides have updatedBy == null and differing positions", () => {
    const plan = buildSyncReconciliationPlan({
      localNowMs: 100_000,
      peerNowMs: 100_000,
      credentialSyncBothEnabled: false,
      localBooks: [
        {
          bookId: BOOK_ID_1,
          entry: {
            contentHash: HASH_1,
            title: "Book A",
            location: { href: "ch1.xhtml", resourceProgress: 0.2 },
            overallProgress: 0.2,
            lastOpenedAt: 50_000,
            positionUpdatedAt: 50_000,
            positionUpdatedBy: null,
            positionSyncInitialized: true,
          },
        },
      ],
      remoteBooks: [
        {
          contentHash: HASH_1,
          title: "Book A",
          location: { href: "ch4.xhtml", resourceProgress: 0.7 },
          overallProgress: 0.7,
          lastOpenedAt: 60_000,
          positionUpdatedAt: 60_000,
          positionUpdatedBy: null,
          positionSyncInitialized: true,
        },
      ],
    });

    expect(plan.positionsToApply).toHaveLength(0);
    expect(plan.legacyConflicts).toHaveLength(1);
    expect(plan.legacyConflicts[0]).toMatchObject({
      bookId: BOOK_ID_1,
      localProgress: 0.2,
      remoteProgress: 0.7,
    });
  });

  it("stages active-session updates into a banner, auto-applies inactive newer books, and surfaces edition candidates without CFI", () => {
    const plan = buildSyncReconciliationPlan({
      localNowMs: 200_000,
      peerNowMs: 201_000,
      activeOpenBookId: BOOK_ID_1,
      credentialSyncBothEnabled: false,
      localBooks: [
        {
          bookId: BOOK_ID_1,
          entry: {
            contentHash: HASH_1,
            title: "Active Book",
            location: { href: "ch1.xhtml", resourceProgress: 0.2 },
            overallProgress: 0.2,
            lastOpenedAt: 100_000,
            positionUpdatedAt: 100_000,
            positionUpdatedBy: DEV_ANDROID,
            positionSyncInitialized: true,
          },
        },
        {
          bookId: BOOK_ID_2,
          entry: {
            contentHash: HASH_2,
            packageId: "urn:uuid:shared-edition",
            title: "Edition Book",
            location: { href: "ch1.xhtml", resourceProgress: 0.1 },
            overallProgress: 0.1,
            lastOpenedAt: 50_000,
            positionUpdatedAt: 50_000,
            positionUpdatedBy: DEV_ANDROID,
            positionSyncInitialized: true,
          },
        },
      ],
      remoteBooks: [
        {
          contentHash: HASH_1,
          title: "Active Book",
          location: { href: "ch3.xhtml", cfi: "epubcfi(/6/6!/4/2)", resourceProgress: 0.55 },
          overallProgress: 0.55,
          lastOpenedAt: 150_000,
          positionUpdatedAt: 150_000,
          positionUpdatedBy: DEV_DESKTOP,
          positionSyncInitialized: true,
        },
        {
          contentHash: HASH_3,
          packageId: "urn:uuid:shared-edition",
          title: "Edition Book (revised)",
          location: { href: "ch6.xhtml", cfi: "epubcfi(/6/12!/4/2)", quote: "Hallo", resourceProgress: 0.8 },
          overallProgress: 0.8,
          lastOpenedAt: 180_000,
          positionUpdatedAt: 180_000,
          positionUpdatedBy: DEV_DESKTOP,
          positionSyncInitialized: true,
        },
        {
          contentHash: "4".repeat(64),
          title: "Remote Only",
          location: { href: "ch1.xhtml", resourceProgress: 0.5 },
          overallProgress: 0.5,
          lastOpenedAt: 190_000,
          positionUpdatedAt: 190_000,
          positionUpdatedBy: DEV_DESKTOP,
          positionSyncInitialized: true,
        },
      ],
    });

    expect(plan.positionsToApply).toHaveLength(0);
    expect(plan.activeSessionUpdates).toHaveLength(1);
    expect(plan.activeSessionUpdates[0].overallProgress).toBe(0.55);
    expect(plan.editionMatchCandidates).toHaveLength(1);
    expect(plan.editionMatchCandidates[0].portableLocation.cfi).toBeUndefined();
    expect(plan.editionMatchCandidates[0].portableLocation.quote).toBe("Hallo");
    expect(plan.skippedRemoteOnlyCount).toBe(1);
  });

  it("blocks automatic LWW merges when clock skew exceeds 60 seconds", () => {
    const plan = buildSyncReconciliationPlan({
      localNowMs: 100_000,
      peerNowMs: 250_000,
      credentialSyncBothEnabled: false,
      localBooks: [
        {
          bookId: BOOK_ID_1,
          entry: {
            contentHash: HASH_1,
            title: "Book",
            location: { href: "ch1.xhtml", resourceProgress: 0.1 },
            overallProgress: 0.1,
            lastOpenedAt: 10_000,
            positionUpdatedAt: 10_000,
            positionUpdatedBy: DEV_ANDROID,
            positionSyncInitialized: true,
          },
        },
      ],
      remoteBooks: [
        {
          contentHash: HASH_1,
          title: "Book",
          location: { href: "ch2.xhtml", resourceProgress: 0.5 },
          overallProgress: 0.5,
          lastOpenedAt: 90_000,
          positionUpdatedAt: 90_000,
          positionUpdatedBy: DEV_DESKTOP,
          positionSyncInitialized: true,
        },
      ],
    });

    expect(plan.clockSkewBlocked).toBe(true);
    expect(plan.clockSkewMs).toBe(150_000);
    expect(plan.positionsToApply).toHaveLength(0);
  });

  it("reconciles opt-in credentials by LWW and applies availability only when version_id matches", () => {
    const verA = "33333333-3333-4333-8333-333333333333";
    const verB = "44444444-4444-4444-8444-444444444444";
    const plan = buildSyncReconciliationPlan({
      localNowMs: 200_000,
      peerNowMs: 200_100,
      credentialSyncBothEnabled: true,
      localBooks: [],
      remoteBooks: [],
      localCredentials: [
        {
          provider: "deepl",
          configured: true,
          unreadable: false,
          versionId: verA,
          updatedAt: 50_000,
          updatedBy: DEV_DESKTOP,
          tombstone: false,
          availability: { state: "available" },
        },
        {
          provider: "microsoft",
          configured: true,
          unreadable: false,
          versionId: verB,
          updatedAt: 100_000,
          updatedBy: DEV_DESKTOP,
          tombstone: false,
          availability: { state: "available" },
        },
      ],
      remoteCredentials: [
        // Same version_id: exhaustion propagates cleanly
        {
          provider: "deepl",
          versionId: verA,
          updatedAt: 50_000,
          updatedBy: DEV_DESKTOP,
          tombstone: false,
          configuration: { provider: "deepl", apiKey: "k1:fx" },
          availability: { state: "exhausted" },
        },
        // Older key version_id: its exhaustion must NEVER taint local newer key
        {
          provider: "microsoft",
          versionId: "55555555-5555-4555-8555-555555555555",
          updatedAt: 40_000,
          updatedBy: DEV_ANDROID,
          tombstone: false,
          configuration: { provider: "microsoft", apiKey: "old-key" },
          availability: { state: "exhausted" },
        },
        // New provider added remotely
        {
          provider: "traduck",
          versionId: "66666666-6666-4666-8666-666666666666",
          updatedAt: 120_000,
          updatedBy: DEV_ANDROID,
          tombstone: false,
          configuration: { provider: "traduck", apiKey: "traduck-key" },
        },
      ],
    });

    expect(plan.credentialActions).toEqual([
      { action: "update_availability", provider: "deepl", versionId: verA, availability: { state: "exhausted" } },
      {
        action: "save",
        provider: "traduck",
        configuration: { provider: "traduck", apiKey: "traduck-key" },
        versionId: "66666666-6666-4666-8666-666666666666",
        updatedAt: 120_000,
        updatedBy: DEV_ANDROID,
      },
    ]);
  });

  it("generates a valid offline SVG QR data URI for pairing tickets", () => {
    const ticket = `leaf-pair:v1:${"a".repeat(64)}:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8:https://use1-1.relay.n0.iroh.link./`;
    const svg = generateQrSvg(ticket);
    expect(svg.startsWith('<svg xmlns="http://www.w3.org/2000/svg"')).toBe(true);
    expect(svg.includes("</svg>")).toBe(true);
    const uri = generateQrSvgDataUri(ticket);
    expect(uri.startsWith("data:image/svg+xml;base64,")).toBe(true);
  });
});
