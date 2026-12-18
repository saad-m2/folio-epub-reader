import crypto from "node:crypto";
import { ENDPOINT_ID_REGEX, HEX_64_REGEX } from "../shared/peer-protocol";

const INIT_PREFIX = "leaf-pair-v1:init:";
const RESP_PREFIX = "leaf-pair-v1:resp:";
const SAS_INFO = Buffer.from("leaf-pair-v1:sas", "utf8");

function assertInputs(pairingSecret: Uint8Array, firstEndpointId: string, secondEndpointId: string): void {
  if (pairingSecret.byteLength !== 32) {
    throw new Error("Pairing secret must be 32 bytes");
  }
  if (!ENDPOINT_ID_REGEX.test(firstEndpointId) || !ENDPOINT_ID_REGEX.test(secondEndpointId)) {
    throw new Error("Endpoint IDs must be 64-character lowercase hex strings");
  }
}

export function generatePairingSecret(): Uint8Array {
  return new Uint8Array(crypto.randomBytes(32));
}

export function computeInitiatorProof(
  pairingSecret: Uint8Array,
  androidEndpointId: string,
  desktopEndpointId: string,
): string {
  assertInputs(pairingSecret, androidEndpointId, desktopEndpointId);
  return crypto
    .createHmac("sha256", pairingSecret)
    .update(`${INIT_PREFIX}${androidEndpointId}:${desktopEndpointId}`, "utf8")
    .digest("hex");
}

export function computeResponderProof(
  pairingSecret: Uint8Array,
  desktopEndpointId: string,
  androidEndpointId: string,
): string {
  assertInputs(pairingSecret, desktopEndpointId, androidEndpointId);
  return crypto
    .createHmac("sha256", pairingSecret)
    .update(`${RESP_PREFIX}${desktopEndpointId}:${androidEndpointId}`, "utf8")
    .digest("hex");
}

export function verifyHexProofConstantTime(expectedHex: string, actualHex: string): boolean {
  if (!HEX_64_REGEX.test(expectedHex) || !HEX_64_REGEX.test(actualHex)) {
    return false;
  }
  const expected = Buffer.from(expectedHex, "hex");
  const actual = Buffer.from(actualHex, "hex");
  if (expected.byteLength !== 32 || actual.byteLength !== 32) {
    return false;
  }
  return crypto.timingSafeEqual(expected, actual);
}

export function derivePairingSas(
  pairingSecret: Uint8Array,
  androidEndpointId: string,
  desktopEndpointId: string,
): string {
  assertInputs(pairingSecret, androidEndpointId, desktopEndpointId);
  const salt = Buffer.from(`${androidEndpointId}:${desktopEndpointId}`, "utf8");
  const derived = Buffer.from(crypto.hkdfSync("sha256", pairingSecret, salt, SAS_INFO, 4));
  const value = derived.readUInt32BE(0) % 1_000_000;
  return value.toString().padStart(6, "0");
}
