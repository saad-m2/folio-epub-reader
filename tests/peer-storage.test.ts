import { describe, expect, it } from "vitest";
import { mkdtemp } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { LibraryRepository } from "../src/main/library";
import { PeerIdentityError, PeerIdentityManager } from "../src/main/peer-identity";
import { TranslationStore, type TranslationEncryption } from "../src/main/translation-store";

async function tempDbPath(name = "library.sqlite"): Promise<string> {
  return path.join(await mkdtemp(path.join(tmpdir(), "leaf-e08-storage-")), name);
}

function makeFakeEncryption(options: { available?: boolean; failDecrypt?: boolean } = {}): TranslationEncryption {
  let available = options.available ?? true;
  let failDecrypt = options.failDecrypt ?? false;
  return {
    isEncryptionAvailable: () => available,
    encryptString: (value: string) => Buffer.from(`enc:${value}`, "utf8"),
    decryptString: (value: Buffer) => {
      if (failDecrypt) throw new Error("DPAPI decrypt failed");
      const str = value.toString("utf8");
      if (!str.startsWith("enc:")) throw new Error("Invalid ciphertext");
      return str.slice(4);
    },
  };
}

describe("Windows SQLite Migration v3 & PeerIdentityManager", () => {
  it("migrates a v2 database cleanly with legacy reading-position backfill and preferred font meta", async () => {
    const dbPath = await tempDbPath();
    // Create a genuine v2 schema database before opening LibraryRepository
    const legacy = new DatabaseSync(dbPath);
    legacy.exec(`
      CREATE TABLE migrations (version INTEGER PRIMARY KEY);
      CREATE TABLE books (
        id TEXT PRIMARY KEY, source_path TEXT NOT NULL, source_size INTEGER NOT NULL,
        source_mtime_ms INTEGER NOT NULL, content_hash TEXT NOT NULL UNIQUE,
        package_id TEXT, title TEXT NOT NULL, author TEXT NOT NULL,
        added_at INTEGER NOT NULL, opened_at INTEGER
      );
      CREATE TABLE reading_positions (
        book_id TEXT PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        href TEXT NOT NULL, cfi TEXT, quote TEXT, quote_prefix TEXT, quote_suffix TEXT,
        nav_id TEXT, nav_progress REAL, resource_progress REAL
      );
      CREATE TABLE preferences (key TEXT PRIMARY KEY, value TEXT NOT NULL);
      CREATE TABLE font_assets (id TEXT PRIMARY KEY, state TEXT NOT NULL);
      CREATE TABLE encrypted_secrets (key TEXT PRIMARY KEY, value BLOB NOT NULL);
      CREATE TABLE cover_cache (book_id TEXT PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE, mime TEXT NOT NULL, data BLOB NOT NULL);
      INSERT INTO migrations(version) VALUES (1), (2);
      INSERT INTO preferences(key, value) VALUES ('readerMode', 'paginated'), ('fontFamily', 'Source Serif 4 Reader');
      INSERT INTO books(id, source_path, source_size, source_mtime_ms, content_hash, package_id, title, author, added_at, opened_at)
      VALUES ('11111111-1111-4111-8111-111111111111', 'C:\\book.epub', 100, 1000, '${"a".repeat(64)}', 'pkg-1', 'Book', 'Author', 5000, 9000);
      INSERT INTO reading_positions(book_id, href, resource_progress)
      VALUES ('11111111-1111-4111-8111-111111111111', 'ch1.xhtml', 0.42);
    `);
    legacy.close();

    const repo = new LibraryRepository(dbPath);
    const syncBooks = repo.listSyncBooks();
    expect(syncBooks).toHaveLength(1);
    expect(syncBooks[0].entry).toMatchObject({
      contentHash: "a".repeat(64),
      overallProgress: 0.42,
      lastOpenedAt: 9000,
      positionUpdatedAt: 9000,
      positionUpdatedBy: null,
      positionSyncInitialized: true,
    });

    const settingsBundle = repo.getSyncedSettingsBundle();
    expect(settingsBundle.mode).toBe("paginated");
    expect(settingsBundle.preferredFontFamily).toBe("Source Serif 4 Reader");
    expect(settingsBundle.updatedAt).toBe(0);
    expect(settingsBundle.updatedBy).toBeNull();
    repo.close();
  });

  it("only bumps position updated_at on meaningful user movement and preserves preferredFontFamily across fallback", async () => {
    const dbPath = await tempDbPath();
    const repo = new LibraryRepository(dbPath);
    const id = repo.add({
      sourcePath: "C:\\book2.epub",
      size: 200,
      mtimeMs: 2000,
      hash: "b".repeat(64),
      title: "Book 2",
      author: "Author",
    });

    // Newly imported book starts with positionSyncInitialized = false
    expect(repo.listSyncBooks()[0].entry.positionSyncInitialized).toBe(false);

    // First save stamps updatedAt and syncInitialized = true
    repo.saveLocation(id, { href: "ch1.xhtml", resourceProgress: 0.25 }, { overallProgress: 0.15, nowMs: 10_000 });
    let state = repo.getLocationSyncState(id);
    expect(state?.updatedAt).toBe(10_000);
    expect(state?.updatedBy).toBe(repo.getDeviceId());
    expect(state?.overallProgress).toBe(0.15);
    expect(state?.syncInitialized).toBe(true);

    // Tiny reflow jitter within tolerance does NOT bump updatedAt
    repo.saveLocation(id, { href: "ch1.xhtml", resourceProgress: 0.2502 }, { overallProgress: 0.1502, nowMs: 20_000 });
    state = repo.getLocationSyncState(id);
    expect(state?.updatedAt).toBe(10_000);

    // Meaningful progress move DOES bump updatedAt
    repo.saveLocation(id, { href: "ch2.xhtml", resourceProgress: 0.1 }, { overallProgress: 0.35, nowMs: 30_000 });
    state = repo.getLocationSyncState(id);
    expect(state?.updatedAt).toBe(30_000);
    expect(state?.overallProgress).toBe(0.35);

    // Synced settings preserve preferredFontFamily separately from local installed fallback
    repo.applySyncedSettings(
      {
        mode: "paginated",
        pageLayout: "single",
        appearance: {
          theme: "sepia",
          fontSize: 20,
          margin: 48,
          lineHeight: 1.6,
          paragraphSpacing: 0.75,
          fontFamily: "Atkinson Hyperlegible Reader",
        },
        preferredFontFamily: "Atkinson Hyperlegible Reader",
        updatedAt: 50_000,
        updatedBy: "22222222-2222-4222-8222-222222222222",
      },
      "Liberation Sans Reader",
    );
    expect(repo.getPreferences().appearance.fontFamily).toBe("Liberation Sans Reader");
    expect(repo.getSyncedSettingsBundle().preferredFontFamily).toBe("Atkinson Hyperlegible Reader");
    repo.close();
  });

  it("seals Iroh identity via safeStorage, fails closed when unreadable, and clears peers on explicit reset", async () => {
    const dbPath = await tempDbPath();
    const repo = new LibraryRepository(dbPath);
    const enc = makeFakeEncryption();
    const identityMgr = new PeerIdentityManager(repo, enc);

    const first = identityMgr.getOrCreateIdentity();
    expect(first.secretKeyBytes.byteLength).toBe(32);
    const second = identityMgr.getOrCreateIdentity();
    expect(second.deviceId).toBe(first.deviceId);
    expect(Buffer.from(second.secretKeyBytes).equals(Buffer.from(first.secretKeyBytes))).toBe(true);

    repo.upsertPairedPeer({
      endpointId: "c".repeat(64),
      deviceId: "33333333-3333-4333-8333-333333333333",
      deviceName: "Pixel 9",
      platform: "android",
      pairedAt: 1_000,
      lastSeenAt: 2_000,
      credentialSyncEnabled: false,
    });
    expect(repo.listPairedPeers()).toHaveLength(1);

    // Migrated profile where DPAPI cannot decrypt -> fails closed, does NOT overwrite or clear peers
    const unreadableMgr = new PeerIdentityManager(repo, makeFakeEncryption({ failDecrypt: true }));
    expect(() => unreadableMgr.getOrCreateIdentity()).toThrow(PeerIdentityError);
    expect(repo.listPairedPeers()).toHaveLength(1);

    // Explicit reset generates fresh deviceId + key and clears paired_peers
    const reset = identityMgr.resetIdentity();
    expect(reset.deviceId).not.toBe(first.deviceId);
    expect(Buffer.from(reset.secretKeyBytes).equals(Buffer.from(first.secretKeyBytes))).toBe(false);
    expect(repo.listPairedPeers()).toHaveLength(0);
    repo.close();
  });

  it("tracks credential_sync_meta version_id and tombstones on TranslationStore saves and removals", async () => {
    const dbPath = await tempDbPath();
    const repo = new LibraryRepository(dbPath);
    const store = new TranslationStore(repo, makeFakeEncryption());

    store.saveConfiguration({ provider: "deepl", apiKey: "key-1:fx" });
    const meta1 = repo.getCredentialSyncMeta("deepl");
    expect(meta1?.tombstone).toBe(false);
    expect(meta1?.updatedBy).toBe(repo.getDeviceId());
    expect(meta1?.versionId).toBeTruthy();

    store.removeConfiguration("deepl");
    const meta2 = repo.getCredentialSyncMeta("deepl");
    expect(meta2?.tombstone).toBe(true);
    expect(meta2?.versionId).not.toBe(meta1?.versionId);
    repo.close();
  });
});
