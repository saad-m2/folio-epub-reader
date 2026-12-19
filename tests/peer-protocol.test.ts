import { describe, expect, it } from "vitest";
import {
  decodeFramedJson,
  encodeFramedJson,
  formatPairingTicket,
  FrameDecodeError,
  PairMessageSchema,
  parsePairingTicket,
  PEER_LIMITS,
  PEER_PROTOCOL_VERSION,
  readFramedJsonFromStream,
  readFrameLengthHeader,
  RpcRequestSchema,
  RpcResponseSchema,
} from "../src/shared/peer-protocol";
import {
  computeInitiatorProof,
  computeResponderProof,
  derivePairingSas,
  generatePairingSecret,
  verifyHexProofConstantTime,
} from "../src/main/peer-crypto";

// Deterministic cross-platform test vectors shared with PeerProtocolConformanceTest.java
const VECTOR_SECRET = new Uint8Array(Array.from({ length: 32 }, (_, idx) => idx));
const VECTOR_SECRET_B64U = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
const VECTOR_DESKTOP_ID = "a".repeat(64);
const VECTOR_ANDROID_ID = "b".repeat(64);
const VECTOR_RELAY_URL = "https://use1-1.relay.n0.iroh.link./";
const VECTOR_INIT_PROOF = "8f66893529afa4fbacce25382ffe9fc9f86e28fa3a5be3c986cb9e6f4a4c57af";
const VECTOR_RESP_PROOF = "61c954bd1b085eed1fc174c8d127069dc803d61db8f074f2cff2925bd7a649f3";
const VECTOR_SAS = "120683";

describe("E08 peer wire framing", () => {
  it("encodes and decodes uint32be + UTF-8 JSON frames", () => {
    const payload = { type: "pair_confirm", protocolVersion: 1, accepted: true };
    const encoded = encodeFramedJson(payload, PEER_LIMITS.maxControlFrameBytes);
    expect(encoded.byteLength).toBeGreaterThan(4);
    expect(readFrameLengthHeader(encoded.subarray(0, 4), PEER_LIMITS.maxControlFrameBytes)).toBe(encoded.byteLength - 4);
    expect(decodeFramedJson(encoded, PEER_LIMITS.maxControlFrameBytes)).toEqual(payload);
  });

  it("rejects oversized length headers BEFORE reading body bytes", async () => {
    const oversizedHeader = new Uint8Array([0x00, 0x01, 0x00, 0x01]); // 65537 > 65536
    let readCount = 0;
    await expect(
      readFramedJsonFromStream(async (size) => {
        readCount += 1;
        if (readCount === 1) {
          expect(size).toBe(4);
          return oversizedHeader;
        }
        throw new Error("Should never allocate or read oversized body");
      }, PEER_LIMITS.maxControlFrameBytes),
    ).rejects.toMatchObject({ code: "FRAME_TOO_LARGE" });
    expect(readCount).toBe(1);
  });

  it("rejects zero-length, truncated, oversized, and invalid UTF-8 frames", () => {
    expect(() => readFrameLengthHeader(new Uint8Array([0, 0, 0, 0]), 1024)).toThrow(FrameDecodeError);
    expect(() => decodeFramedJson(new Uint8Array([0, 0, 0, 10, 0x7b, 0x7d]), 1024)).toThrow(FrameDecodeError);
    expect(() => encodeFramedJson({ data: "x".repeat(200) }, 64)).toThrow(FrameDecodeError);

    const invalidUtf8 = new Uint8Array([0, 0, 0, 2, 0xff, 0xfe]);
    try {
      decodeFramedJson(invalidUtf8, 1024);
      throw new Error("Expected decodeFramedJson to reject invalid UTF-8");
    } catch (error) {
      expect(error).toBeInstanceOf(FrameDecodeError);
      expect((error as FrameDecodeError).code).toBe("INVALID_UTF8");
    }
  });
});

describe("E08 pairing ticket & mutual HMAC/HKDF SAS crypto", () => {
  it("matches deterministic cross-platform ticket and crypto vectors", () => {
    const ticket = formatPairingTicket(VECTOR_DESKTOP_ID, VECTOR_SECRET, VECTOR_RELAY_URL);
    expect(ticket).toBe(`leaf-pair:v1:${VECTOR_DESKTOP_ID}:${VECTOR_SECRET_B64U}:${VECTOR_RELAY_URL}`);

    const parsed = parsePairingTicket(`  ${ticket}\n`);
    expect(parsed).not.toBeNull();
    expect(parsed?.version).toBe(1);
    expect(parsed?.desktopEndpointId).toBe(VECTOR_DESKTOP_ID);
    expect(parsed?.pairingSecretBase64Url).toBe(VECTOR_SECRET_B64U);
    expect(Buffer.from(parsed!.pairingSecretBytes).equals(Buffer.from(VECTOR_SECRET))).toBe(true);
    expect(parsed?.relayUrlHint).toBe(VECTOR_RELAY_URL);

    const initProof = computeInitiatorProof(VECTOR_SECRET, VECTOR_ANDROID_ID, VECTOR_DESKTOP_ID);
    const respProof = computeResponderProof(VECTOR_SECRET, VECTOR_DESKTOP_ID, VECTOR_ANDROID_ID);
    const sas = derivePairingSas(VECTOR_SECRET, VECTOR_ANDROID_ID, VECTOR_DESKTOP_ID);

    expect(initProof).toBe(VECTOR_INIT_PROOF);
    expect(respProof).toBe(VECTOR_RESP_PROOF);
    expect(sas).toBe(VECTOR_SAS);
    expect(verifyHexProofConstantTime(VECTOR_INIT_PROOF, initProof)).toBe(true);
    expect(verifyHexProofConstantTime(VECTOR_INIT_PROOF, VECTOR_RESP_PROOF)).toBe(false);
    expect(verifyHexProofConstantTime(VECTOR_INIT_PROOF, "not-hex")).toBe(false);
  });

  it("supports tickets without relay URL hint and rejects malformed or insecure tickets", () => {
    const ticketNoRelay = formatPairingTicket(VECTOR_DESKTOP_ID, VECTOR_SECRET);
    const parsed = parsePairingTicket(ticketNoRelay);
    expect(parsed?.relayUrlHint).toBeUndefined();

    expect(parsePairingTicket("")).toBeNull();
    expect(parsePairingTicket(`leaf-pair:v2:${VECTOR_DESKTOP_ID}:${VECTOR_SECRET_B64U}`)).toBeNull();
    expect(parsePairingTicket(`leaf-pair:v1:${"A".repeat(64)}:${VECTOR_SECRET_B64U}`)).toBeNull();
    expect(parsePairingTicket(`leaf-pair:v1:${VECTOR_DESKTOP_ID}:${VECTOR_SECRET_B64U}:http://insecure.example/`)).toBeNull();
    expect(parsePairingTicket(`leaf-pair:v1:${VECTOR_DESKTOP_ID}:${VECTOR_SECRET_B64U}:https://user:pass@relay.example/`)).toBeNull();
    expect(parsePairingTicket(`leaf-pair:v1:${VECTOR_DESKTOP_ID}:shortsecret`)).toBeNull();
  });

  it("generates random 32-byte pairing secrets", () => {
    const a = generatePairingSecret();
    const b = generatePairingSecret();
    expect(a.byteLength).toBe(32);
    expect(b.byteLength).toBe(32);
    expect(Buffer.from(a).equals(Buffer.from(b))).toBe(false);
  });
});

describe("E08 leaf-pair/v1 and leaf-rpc/v1 schemas", () => {
  it("validates pairing and RPC messages strictly", () => {
    const pairInit = PairMessageSchema.parse({
      type: "pair_init",
      protocolVersion: PEER_PROTOCOL_VERSION,
      deviceId: "11111111-1111-4111-8111-111111111111",
      deviceName: "Pixel 9",
      platform: "android",
      initiatorProof: VECTOR_INIT_PROOF,
    });
    expect(pairInit.type).toBe("pair_init");

    const translateReq = RpcRequestSchema.parse({
      type: "ollama_translate_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "22222222-2222-4222-8222-222222222222",
      text: "Guten Morgen, Welt!",
    });
    expect(translateReq.type).toBe("ollama_translate_request");

    expect(() =>
      RpcRequestSchema.parse({
        type: "ollama_translate_request",
        protocolVersion: PEER_PROTOCOL_VERSION,
        requestId: "22222222-2222-4222-8222-222222222222",
        text: "x".repeat(5_001),
      }),
    ).toThrow();

    const deltaResp = RpcResponseSchema.parse({
      type: "ollama_translate_delta",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "22222222-2222-4222-8222-222222222222",
      seq: 0,
      delta: "Good morning",
    });
    expect(deltaResp.type).toBe("ollama_translate_delta");

    const ankiStatusReq = RpcRequestSchema.parse({
      type: "anki_status_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "33333333-3333-4333-8333-333333333333",
    });
    expect(ankiStatusReq.type).toBe("anki_status_request");

    const catalogReq = RpcRequestSchema.parse({
      type: "book_catalog_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "44444444-4444-4444-8444-444444444444",
      senderDeviceId: "11111111-1111-4111-8111-111111111111",
      senderDeviceName: "Pixel 9",
      senderRelayUrl: VECTOR_RELAY_URL,
    });
    expect(catalogReq.type).toBe("book_catalog_request");

    const catalogResp = RpcResponseSchema.parse({
      type: "book_catalog_response",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "44444444-4444-4444-8444-444444444444",
      ok: true,
      serverDeviceId: "11111111-1111-4111-8111-111111111111",
      serverDeviceName: "Laptop",
      serverPlatform: "windows",
      books: [{
        contentHash: "a".repeat(64),
        title: "Sample Book",
        author: "Sample Author",
        fileSizeBytes: 12345,
        overallProgress: 0.25,
        lastOpenedAt: 1000,
        available: true,
      }],
    });
    expect(catalogResp.type).toBe("book_catalog_response");

    const transferReq = RpcRequestSchema.parse({
      type: "book_transfer_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "55555555-5555-4555-8555-555555555555",
      contentHash: "a".repeat(64),
    });
    expect(transferReq.type).toBe("book_transfer_request");

    const transferStart = RpcResponseSchema.parse({
      type: "book_transfer_start",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "55555555-5555-4555-8555-555555555555",
      contentHash: "a".repeat(64),
      title: "Sample Book",
      author: "Sample Author",
      fileSizeBytes: 12345,
      fileName: "Sample Book.epub",
    });
    expect(transferStart.type).toBe("book_transfer_start");

    const transferErr = RpcResponseSchema.parse({
      type: "book_transfer_error",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "55555555-5555-4555-8555-555555555555",
      code: "NOT_FOUND",
    });
    expect(transferErr.type).toBe("book_transfer_error");

    const ankiSubmitReq = RpcRequestSchema.parse({
      type: "anki_submit_request",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "44444444-4444-4444-8444-444444444444",
      idempotencyKey: "55555555-5555-4555-8555-555555555555",
      word: "Vorschläge",
      context: "Haben Sie weitere Vorschläge?",
      source: "Leaf Android",
    });
    expect(ankiSubmitReq.type).toBe("anki_submit_request");

    const ankiStatusResp = RpcResponseSchema.parse({
      type: "anki_status_response",
      protocolVersion: PEER_PROTOCOL_VERSION,
      requestId: "33333333-3333-4333-8333-333333333333",
      ok: true,
      activeDeckId: "german",
      profiles: [],
      jobs: [],
    });
    expect(ankiStatusResp.type).toBe("anki_status_response");
  });
});
