import crypto from "node:crypto";
import os from "node:os";
import { z } from "zod";
import { DeviceNameSchema, RelayUrlSchema } from "../shared/peer-protocol";
import type { LibraryRepository } from "./library";
import type { TranslationEncryption } from "./translation-store";

const PEER_SECRET_KEY_SLOT = "iroh:node_secret_key";
const PEER_SETTINGS_PREF_KEY = "peerCompanionSettings";

const SealedIdentitySchema = z.object({
  version: z.literal(1),
  secretKeyHex: z.string().regex(/^[0-9a-f]{64}$/),
}).strict();

export const PeerCompanionSettingsSchema = z.object({
  librarySyncEnabled: z.boolean().default(false),
  credentialSyncEnabled: z.boolean().default(false),
  remoteOllamaEnabled: z.boolean().default(false),
  remoteAnkiEnabled: z.boolean().default(false),
  preventIdleSleepOnAc: z.boolean().default(false),
  customRelayUrl: RelayUrlSchema.optional(),
  deviceName: DeviceNameSchema.optional(),
  receivedBooksDir: z.string().trim().min(1).max(500).optional(),
}).strict();
export type PeerCompanionSettings = z.infer<typeof PeerCompanionSettingsSchema>;

export class PeerIdentityError extends Error {
  constructor(readonly code: "PEER_IDENTITY_UNREADABLE") {
    super(code);
    this.name = "PeerIdentityError";
  }
}

export type LocalPeerIdentity = {
  deviceId: string;
  secretKeyBytes: Uint8Array;
};

export class PeerIdentityManager {
  constructor(
    private readonly repository: LibraryRepository,
    private readonly encryption: TranslationEncryption,
  ) {}

  hasSealedIdentity(): boolean {
    return this.repository.readEncryptedSecret(PEER_SECRET_KEY_SLOT) !== undefined;
  }

  getDeviceId(): string {
    return this.repository.getDeviceId();
  }

  getOrCreateIdentity(): LocalPeerIdentity {
    const existing = this.repository.readEncryptedSecret(PEER_SECRET_KEY_SLOT);
    if (!existing) {
      return this.provisionFreshIdentity(false);
    }
    if (!this.encryption.isEncryptionAvailable() || existing.byteLength === 0 || existing.byteLength > 4_096) {
      throw new PeerIdentityError("PEER_IDENTITY_UNREADABLE");
    }
    try {
      const plaintext = this.encryption.decryptString(existing);
      const parsed = SealedIdentitySchema.parse(JSON.parse(plaintext));
      const secretKeyBytes = new Uint8Array(Buffer.from(parsed.secretKeyHex, "hex"));
      if (secretKeyBytes.byteLength !== 32) {
        throw new PeerIdentityError("PEER_IDENTITY_UNREADABLE");
      }
      return { deviceId: this.repository.getDeviceId(), secretKeyBytes };
    } catch (error) {
      if (error instanceof PeerIdentityError) throw error;
      throw new PeerIdentityError("PEER_IDENTITY_UNREADABLE");
    }
  }

  resetIdentity(): LocalPeerIdentity {
    return this.provisionFreshIdentity(true);
  }

  getSettings(): PeerCompanionSettings {
    const raw = this.repository.readPreference(PEER_SETTINGS_PREF_KEY);
    if (!raw) {
      return {
        librarySyncEnabled: false,
        credentialSyncEnabled: false,
        remoteOllamaEnabled: false,
        remoteAnkiEnabled: false,
        preventIdleSleepOnAc: false,
        deviceName: defaultDesktopDeviceName(),
      };
    }
    try {
      const parsed = PeerCompanionSettingsSchema.parse(JSON.parse(raw));
      return {
        ...parsed,
        deviceName: parsed.deviceName ?? defaultDesktopDeviceName(),
      };
    } catch {
      return {
        librarySyncEnabled: false,
        credentialSyncEnabled: false,
        remoteOllamaEnabled: false,
        remoteAnkiEnabled: false,
        preventIdleSleepOnAc: false,
        deviceName: defaultDesktopDeviceName(),
      };
    }
  }

  updateSettings(patch: Partial<PeerCompanionSettings>): PeerCompanionSettings {
    const current = this.getSettings();
    const merged: Record<string, unknown> = {
      librarySyncEnabled: patch.librarySyncEnabled ?? current.librarySyncEnabled,
      credentialSyncEnabled: patch.credentialSyncEnabled ?? current.credentialSyncEnabled,
      remoteOllamaEnabled: patch.remoteOllamaEnabled ?? current.remoteOllamaEnabled,
      remoteAnkiEnabled: patch.remoteAnkiEnabled ?? current.remoteAnkiEnabled,
      preventIdleSleepOnAc: patch.preventIdleSleepOnAc ?? current.preventIdleSleepOnAc,
      deviceName: patch.deviceName ?? current.deviceName ?? defaultDesktopDeviceName(),
    };
    if (patch.customRelayUrl === undefined) {
      if (current.customRelayUrl) merged.customRelayUrl = current.customRelayUrl;
    } else if (patch.customRelayUrl) {
      merged.customRelayUrl = patch.customRelayUrl;
    }
    if (patch.receivedBooksDir === undefined) {
      if (current.receivedBooksDir) merged.receivedBooksDir = current.receivedBooksDir;
    } else if (patch.receivedBooksDir) {
      merged.receivedBooksDir = patch.receivedBooksDir;
    }
    const validated = PeerCompanionSettingsSchema.parse(merged);
    this.repository.writePreference(PEER_SETTINGS_PREF_KEY, JSON.stringify(validated));
    return validated;
  }

  clearCustomRelayUrl(): PeerCompanionSettings {
    const current = this.getSettings();
    const { customRelayUrl: _ignored, ...rest } = current;
    const validated = PeerCompanionSettingsSchema.parse(rest);
    this.repository.writePreference(PEER_SETTINGS_PREF_KEY, JSON.stringify(validated));
    return validated;
  }

  private provisionFreshIdentity(resetExisting: boolean): LocalPeerIdentity {
    if (!this.encryption.isEncryptionAvailable()) {
      throw new PeerIdentityError("PEER_IDENTITY_UNREADABLE");
    }
    const secretKeyBytes = new Uint8Array(crypto.randomBytes(32));
    const envelope = JSON.stringify({
      version: 1,
      secretKeyHex: Buffer.from(secretKeyBytes).toString("hex"),
    });
    const encrypted = this.encryption.encryptString(envelope);
    if (!Buffer.isBuffer(encrypted) || encrypted.byteLength === 0 || encrypted.byteLength > 4_096) {
      throw new PeerIdentityError("PEER_IDENTITY_UNREADABLE");
    }
    const deviceId = resetExisting ? this.repository.resetDeviceId() : this.repository.getDeviceId();
    if (resetExisting) {
      this.repository.clearPairedPeers();
    }
    this.repository.writeEncryptedSecret(PEER_SECRET_KEY_SLOT, encrypted);
    return { deviceId, secretKeyBytes };
  }
}

function defaultDesktopDeviceName(): string {
  const host = os.hostname().trim();
  const candidate = host ? `${host} (Windows)` : "Windows Laptop";
  return candidate.slice(0, 80);
}
