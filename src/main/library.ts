import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { limits, type Appearance, type LibraryBook, type PageLayout, type ReaderLocation, type ReaderMode } from "../shared/contracts";
import type { PeerBookCatalogItem, PeerPlatform, SyncBookEntry, SyncedSettingsBundle } from "../shared/peer-protocol";
import type { CloudProvider } from "../shared/translation";

export type BookRow = {
  id: string;
  source_path: string;
  source_size: number;
  source_mtime_ms: number;
  content_hash: string;
  package_id: string | null;
  title: string;
  author: string;
  added_at: number;
  opened_at: number | null;
};

export type PairedPeerRecord = {
  endpointId: string;
  deviceId: string;
  deviceName: string;
  platform: PeerPlatform;
  relayUrlHint?: string;
  pairedAt: number;
  lastSeenAt: number;
  credentialSyncEnabled: boolean;
};

export type PeerCatalogBookRecord = PeerBookCatalogItem & {
  peerEndpointId: string;
  syncedAt: number;
  onThisDevice: boolean;
  localBookId?: string;
};

export type LocalCatalogBookSource = {
  bookId: string;
  sourcePath: string;
  sourceSize: number;
  item: PeerBookCatalogItem;
};
export type CredentialSyncMetaRecord = {
  provider: CloudProvider;
  versionId: string;
  updatedAt: number;
  updatedBy: string;
  tombstone: boolean;
};

export type ReaderSettingsMeta = {
  updatedAt: number;
  updatedBy: string | null;
  preferredFontFamily: string;
};

export type SaveLocationOptions = {
  overallProgress?: number;
  nowMs?: number;
  updatedBy?: string | null;
  forceTimestamp?: boolean;
};

type Cover = { mime: "image/jpeg" | "image/png" | "image/webp"; data: string };
const MEANINGFUL_PROGRESS_DELTA = 0.001;

export class SourceValidationError extends Error {
  constructor(readonly code: "MISSING" | "CHANGED" | "UNREADABLE") { super(code); }
}

export function sourceValidationError(error: unknown): SourceValidationError {
  const code = typeof error === "object" && error && "code" in error ? error.code : undefined;
  return new SourceValidationError(code === "ENOENT" || code === "ENOTDIR" ? "MISSING" : "UNREADABLE");
}

export class LibraryRepository {
  private readonly db: DatabaseSync;

  constructor(databasePath: string) {
    this.db = new DatabaseSync(databasePath);
    this.db.exec("PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;");
    this.migrate();
  }

  private migrate(): void {
    this.db.exec("CREATE TABLE IF NOT EXISTS migrations (version INTEGER PRIMARY KEY)");
    const migrations: Array<{ version: number; sql: string }> = [{ version: 1, sql: `
      CREATE TABLE IF NOT EXISTS books (
        id TEXT PRIMARY KEY,
        source_path TEXT NOT NULL,
        source_size INTEGER NOT NULL,
        source_mtime_ms INTEGER NOT NULL,
        content_hash TEXT NOT NULL UNIQUE,
        package_id TEXT,
        title TEXT NOT NULL,
        author TEXT NOT NULL,
        added_at INTEGER NOT NULL,
        opened_at INTEGER
      );
      CREATE TABLE IF NOT EXISTS reading_positions (
        book_id TEXT PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        href TEXT NOT NULL,
        cfi TEXT,
        quote TEXT,
        quote_prefix TEXT,
        quote_suffix TEXT,
        nav_id TEXT,
        nav_progress REAL,
        resource_progress REAL
      );
      CREATE TABLE IF NOT EXISTS preferences (key TEXT PRIMARY KEY, value TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS font_assets (id TEXT PRIMARY KEY, state TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS encrypted_secrets (key TEXT PRIMARY KEY, value BLOB NOT NULL);
      INSERT OR IGNORE INTO preferences(key, value) VALUES ('readerMode', 'continuous');
    ` }, { version: 2, sql: `
      CREATE TABLE IF NOT EXISTS cover_cache (
        book_id TEXT PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        mime TEXT NOT NULL,
        data BLOB NOT NULL
      );
    ` }, { version: 3, sql: `
      ALTER TABLE reading_positions ADD COLUMN overall_progress REAL;
      ALTER TABLE reading_positions ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0;
      ALTER TABLE reading_positions ADD COLUMN updated_by TEXT;
      ALTER TABLE reading_positions ADD COLUMN sync_initialized INTEGER NOT NULL DEFAULT 0;
      UPDATE reading_positions
      SET overall_progress = COALESCE(resource_progress, 0),
          updated_at = COALESCE((SELECT COALESCE(b.opened_at, b.added_at, 0) FROM books b WHERE b.id = reading_positions.book_id), 0),
          updated_by = NULL,
          sync_initialized = 1;
      CREATE TABLE IF NOT EXISTS reader_settings_meta (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        updated_at INTEGER NOT NULL DEFAULT 0,
        updated_by TEXT,
        preferred_font_family TEXT NOT NULL DEFAULT 'Liberation Sans Reader'
      );
      INSERT OR IGNORE INTO reader_settings_meta(id, updated_at, updated_by, preferred_font_family)
      VALUES (1, 0, NULL, COALESCE((SELECT value FROM preferences WHERE key = 'fontFamily'), 'Liberation Sans Reader'));
      CREATE TABLE IF NOT EXISTS paired_peers (
        endpoint_id TEXT PRIMARY KEY,
        device_id TEXT NOT NULL,
        device_name TEXT NOT NULL,
        platform TEXT NOT NULL,
        relay_url_hint TEXT,
        paired_at INTEGER NOT NULL,
        last_seen_at INTEGER NOT NULL DEFAULT 0,
        credential_sync_enabled INTEGER NOT NULL DEFAULT 0
      );
      CREATE TABLE IF NOT EXISTS credential_sync_meta (
        provider TEXT PRIMARY KEY,
        version_id TEXT NOT NULL,
        updated_at INTEGER NOT NULL,
        updated_by TEXT NOT NULL,
        tombstone INTEGER NOT NULL DEFAULT 0
      );
    ` }, { version: 4, sql: `
      CREATE TABLE IF NOT EXISTS peer_book_catalog (
        peer_endpoint_id TEXT NOT NULL REFERENCES paired_peers(endpoint_id) ON DELETE CASCADE,
        content_hash TEXT NOT NULL,
        title TEXT NOT NULL,
        author TEXT NOT NULL DEFAULT '',
        package_id TEXT,
        file_size_bytes INTEGER,
        overall_progress REAL NOT NULL DEFAULT 0,
        last_opened_at INTEGER NOT NULL DEFAULT 0,
        available INTEGER NOT NULL DEFAULT 1,
        synced_at INTEGER NOT NULL,
        PRIMARY KEY (peer_endpoint_id, content_hash)
      );
    ` }];
    const applied = new Set((this.db.prepare("SELECT version FROM migrations").all() as Array<{ version: number }>).map(row => row.version));
    for (const migration of migrations) {
      if (applied.has(migration.version)) continue;
      this.db.exec("BEGIN");
      try {
        this.db.exec(migration.sql);
        this.db.prepare("INSERT INTO migrations(version) VALUES (?)").run(migration.version);
        this.db.exec("COMMIT");
      } catch (error) { this.db.exec("ROLLBACK"); throw error; }
    }
  }

  close(): void { this.db.close(); }

  getDeviceId(): string {
    const existing = this.readPreference("deviceId");
    if (existing) return existing;
    const created = randomUUID();
    this.writePreference("deviceId", created);
    return created;
  }

  resetDeviceId(): string {
    const created = randomUUID();
    this.writePreference("deviceId", created);
    return created;
  }

  readPreference(key: string): string | undefined {
    return (this.db.prepare("SELECT value FROM preferences WHERE key = ?").get(key) as { value: string } | undefined)?.value;
  }

  writePreference(key: string, value: string): void {
    this.db.prepare("INSERT INTO preferences(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value").run(key, value);
  }

  deletePreference(key: string): void {
    this.db.prepare("DELETE FROM preferences WHERE key = ?").run(key);
  }

  readEncryptedSecret(key: string): Buffer | undefined {
    const row = this.db.prepare("SELECT value FROM encrypted_secrets WHERE key = ?").get(key) as { value: Uint8Array } | undefined;
    return row ? Buffer.from(row.value) : undefined;
  }

  writeEncryptedSecret(key: string, value: Buffer): void {
    this.db.prepare("INSERT INTO encrypted_secrets(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value").run(key, value);
  }

  deleteEncryptedSecret(key: string): void {
    this.db.prepare("DELETE FROM encrypted_secrets WHERE key = ?").run(key);
  }

  readTranslationState(): string | undefined {
    return this.readPreference("translationState");
  }

  readTranslationSecret(provider: string): Buffer | undefined {
    return this.readEncryptedSecret(`translation:${provider}`);
  }

  writeTranslationState(state: string, secret?: { provider: string; encrypted: Buffer | null }): void {
    this.db.exec("BEGIN");
    try {
      if (secret?.encrypted) this.writeEncryptedSecret(`translation:${secret.provider}`, secret.encrypted);
      else if (secret) this.deleteEncryptedSecret(`translation:${secret.provider}`);
      this.writePreference("translationState", state);
      this.db.exec("COMMIT");
    } catch (error) { this.db.exec("ROLLBACK"); throw error; }
  }

  list(): LibraryBook[] {
    const rows = this.db.prepare("SELECT b.*, COALESCE(p.overall_progress, p.resource_progress, 0) AS progress FROM books b LEFT JOIN reading_positions p ON p.book_id = b.id ORDER BY b.opened_at IS NULL, b.opened_at DESC, b.added_at DESC").all() as Array<BookRow & { progress: number }>;
    return rows.map(row => {
      const cover = this.db.prepare("SELECT mime, data FROM cover_cache WHERE book_id = ?").get(row.id) as { mime: string; data: Uint8Array } | undefined;
      return { id: row.id, title: row.title, author: row.author, progress: row.progress, missing: false, ...(cover ? { cover: `data:${cover.mime};base64,${Buffer.from(cover.data).toString("base64")}` } : {}) };
    });
  }

  get(id: string): BookRow | undefined { return this.db.prepare("SELECT * FROM books WHERE id = ?").get(id) as BookRow | undefined; }
  findByHash(contentHash: string): BookRow | undefined { return this.db.prepare("SELECT * FROM books WHERE content_hash = ?").get(contentHash) as BookRow | undefined; }
  findByPackageId(packageId: string): BookRow | undefined { return this.db.prepare("SELECT * FROM books WHERE package_id = ?").get(packageId) as BookRow | undefined; }
  findAllByPackageId(packageId: string): BookRow[] { return this.db.prepare("SELECT * FROM books WHERE package_id = ?").all(packageId) as BookRow[]; }

  add(input: { sourcePath: string; size: number; mtimeMs: number; hash: string; title: string; author: string; packageId?: string; cover?: Cover }): string {
    const id = randomUUID();
    this.db.exec("BEGIN");
    try {
      this.db.prepare("INSERT INTO books(id, source_path, source_size, source_mtime_ms, content_hash, package_id, title, author, added_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)").run(id, input.sourcePath, input.size, input.mtimeMs, input.hash, input.packageId ?? null, input.title, input.author, Date.now());
      this.saveCover(id, input.cover);
      this.db.exec("COMMIT");
    } catch (error) { this.db.exec("ROLLBACK"); throw error; }
    return id;
  }

  replace(id: string, input: { sourcePath: string; size: number; mtimeMs: number; hash: string; title: string; author: string; packageId?: string; preserveProgress: boolean; cover?: Cover; resolvedLocation?: ReaderLocation }): void {
    this.db.exec("BEGIN");
    try {
      this.db.prepare("UPDATE books SET source_path = ?, source_size = ?, source_mtime_ms = ?, content_hash = ?, package_id = ?, title = ?, author = ? WHERE id = ?").run(input.sourcePath, input.size, input.mtimeMs, input.hash, input.packageId ?? null, input.title, input.author, id);
      if (!input.preserveProgress) this.db.prepare("DELETE FROM reading_positions WHERE book_id = ?").run(id);
      if (input.resolvedLocation) this.saveLocation(id, input.resolvedLocation, { forceTimestamp: true });
      if (input.cover) this.saveCover(id, input.cover);
      else this.db.prepare("DELETE FROM cover_cache WHERE book_id = ?").run(id);
      this.db.exec("COMMIT");
    } catch (error) { this.db.exec("ROLLBACK"); throw error; }
  }

  remove(id: string): void {
    this.db.exec("BEGIN");
    try { this.db.prepare("DELETE FROM books WHERE id = ?").run(id); this.db.exec("COMMIT"); } catch (error) { this.db.exec("ROLLBACK"); throw error; }
  }
  markOpened(id: string, nowMs = Date.now()): void { this.db.prepare("UPDATE books SET opened_at = MAX(COALESCE(opened_at, 0), ?) WHERE id = ?").run(nowMs, id); }
  updateSourceEvidence(id: string, size: number, mtimeMs: number): void { this.db.prepare("UPDATE books SET source_size = ?, source_mtime_ms = ? WHERE id = ?").run(size, mtimeMs, id); }

  getLocation(bookId: string): ReaderLocation | undefined {
    const row = this.db.prepare("SELECT href, cfi, quote, quote_prefix, quote_suffix, nav_id, nav_progress, resource_progress FROM reading_positions WHERE book_id = ?").get(bookId) as Record<string, unknown> | undefined;
    if (!row || !row.href) return undefined;
    return rowToLocation(row);
  }

  getLocationSyncState(bookId: string): { location: ReaderLocation | null; overallProgress: number; updatedAt: number; updatedBy: string | null; syncInitialized: boolean } | undefined {
    const row = this.db.prepare("SELECT href, cfi, quote, quote_prefix, quote_suffix, nav_id, nav_progress, resource_progress, overall_progress, updated_at, updated_by, sync_initialized FROM reading_positions WHERE book_id = ?").get(bookId) as Record<string, unknown> | undefined;
    if (!row) return undefined;
    const location = typeof row.href === "string" && row.href.length > 0 ? rowToLocation(row) : null;
    const overallProgress = typeof row.overall_progress === "number"
      ? row.overall_progress
      : typeof row.resource_progress === "number" ? row.resource_progress : 0;
    return {
      location,
      overallProgress,
      updatedAt: Number(row.updated_at ?? 0),
      updatedBy: typeof row.updated_by === "string" ? row.updated_by : null,
      syncInitialized: Number(row.sync_initialized ?? 0) !== 0,
    };
  }

  private saveCover(bookId: string, cover: Cover | undefined): void {
    if (!cover) return;
    this.db.prepare("INSERT INTO cover_cache(book_id, mime, data) VALUES (?, ?, ?) ON CONFLICT(book_id) DO UPDATE SET mime = excluded.mime, data = excluded.data").run(bookId, cover.mime, Buffer.from(cover.data, "base64"));
  }

  saveLocation(bookId: string, location: ReaderLocation, options: SaveLocationOptions = {}): void {
    const existing = this.getLocationSyncState(bookId);
    const nowMs = options.nowMs ?? Date.now();
    const overallProgress = options.overallProgress ?? location.resourceProgress ?? existing?.overallProgress ?? 0;
    const meaningfulChange = options.forceTimestamp
      || !existing
      || !existing.location
      || existing.location.href !== location.href
      || Math.abs(overallProgress - existing.overallProgress) > MEANINGFUL_PROGRESS_DELTA
      || Math.abs((location.resourceProgress ?? 0) - (existing.location.resourceProgress ?? 0)) > MEANINGFUL_PROGRESS_DELTA;

    const updatedAt = meaningfulChange ? nowMs : existing.updatedAt;
    const updatedBy = meaningfulChange ? (options.updatedBy !== undefined ? options.updatedBy : this.getDeviceId()) : existing.updatedBy;
    const syncInitialized = meaningfulChange ? 1 : (existing?.syncInitialized ? 1 : 0);

    this.db.prepare(
      "INSERT INTO reading_positions(book_id, href, cfi, quote, quote_prefix, quote_suffix, nav_id, nav_progress, resource_progress, overall_progress, updated_at, updated_by, sync_initialized) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(book_id) DO UPDATE SET href = excluded.href, cfi = excluded.cfi, quote = excluded.quote, quote_prefix = excluded.quote_prefix, quote_suffix = excluded.quote_suffix, nav_id = excluded.nav_id, nav_progress = excluded.nav_progress, resource_progress = excluded.resource_progress, overall_progress = excluded.overall_progress, updated_at = excluded.updated_at, updated_by = excluded.updated_by, sync_initialized = excluded.sync_initialized",
    ).run(
      bookId,
      location.href,
      location.cfi ?? null,
      location.quote ?? null,
      location.quotePrefix ?? null,
      location.quoteSuffix ?? null,
      location.navId ?? null,
      location.navProgress ?? null,
      location.resourceProgress ?? null,
      overallProgress,
      updatedAt,
      updatedBy,
      syncInitialized,
    );
  }

  applySyncedLocation(
    bookId: string,
    location: ReaderLocation | null,
    overallProgress: number,
    updatedAt: number,
    updatedBy: string | null,
    remoteLastOpenedAt: number,
  ): void {
    this.db.exec("BEGIN");
    try {
      if (remoteLastOpenedAt > 0) {
        this.db.prepare("UPDATE books SET opened_at = MAX(COALESCE(opened_at, 0), ?) WHERE id = ?").run(remoteLastOpenedAt, bookId);
      }
      if (location) {
        this.db.prepare(
          "INSERT INTO reading_positions(book_id, href, cfi, quote, quote_prefix, quote_suffix, nav_id, nav_progress, resource_progress, overall_progress, updated_at, updated_by, sync_initialized) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1) ON CONFLICT(book_id) DO UPDATE SET href = excluded.href, cfi = excluded.cfi, quote = excluded.quote, quote_prefix = excluded.quote_prefix, quote_suffix = excluded.quote_suffix, nav_id = excluded.nav_id, nav_progress = excluded.nav_progress, resource_progress = excluded.resource_progress, overall_progress = excluded.overall_progress, updated_at = excluded.updated_at, updated_by = excluded.updated_by, sync_initialized = 1",
        ).run(
          bookId,
          location.href,
          location.cfi ?? null,
          location.quote ?? null,
          location.quotePrefix ?? null,
          location.quoteSuffix ?? null,
          location.navId ?? null,
          location.navProgress ?? null,
          location.resourceProgress ?? null,
          overallProgress,
          updatedAt,
          updatedBy,
        );
      } else {
        this.db.prepare(
          "INSERT INTO reading_positions(book_id, href, cfi, quote, quote_prefix, quote_suffix, nav_id, nav_progress, resource_progress, overall_progress, updated_at, updated_by, sync_initialized) VALUES (?, '', NULL, NULL, NULL, NULL, NULL, NULL, 0, 0, ?, ?, 1) ON CONFLICT(book_id) DO UPDATE SET href = '', cfi = NULL, quote = NULL, quote_prefix = NULL, quote_suffix = NULL, nav_id = NULL, nav_progress = NULL, resource_progress = 0, overall_progress = 0, updated_at = excluded.updated_at, updated_by = excluded.updated_by, sync_initialized = 1",
        ).run(bookId, updatedAt, updatedBy);
      }
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }

  markPositionKeepFresh(bookId: string, nowMs = Date.now()): void {
    this.applySyncedLocation(bookId, null, 0, nowMs, this.getDeviceId(), 0);
  }

  stampLegacyPositionOwner(bookId: string, nowMs = Date.now()): void {
    const existing = this.getLocationSyncState(bookId);
    if (!existing) return;
    this.applySyncedLocation(bookId, existing.location, existing.overallProgress, Math.max(existing.updatedAt, nowMs), this.getDeviceId(), 0);
  }

  listSyncBooks(): Array<{ bookId: string; entry: SyncBookEntry }> {
    const rows = this.db.prepare(
      "SELECT b.id, b.content_hash, b.package_id, b.title, b.opened_at, p.href, p.cfi, p.quote, p.quote_prefix, p.quote_suffix, p.nav_id, p.nav_progress, p.resource_progress, p.overall_progress, p.updated_at, p.updated_by, p.sync_initialized FROM books b LEFT JOIN reading_positions p ON p.book_id = b.id ORDER BY b.content_hash ASC",
    ).all() as Array<Record<string, unknown>>;
    return rows.map((row) => {
      const hasLocation = typeof row.href === "string" && row.href.length > 0;
      const location = hasLocation ? rowToLocation(row) : null;
      const overallProgress = typeof row.overall_progress === "number"
        ? row.overall_progress
        : typeof row.resource_progress === "number" ? row.resource_progress : 0;
      return {
        bookId: row.id as string,
        entry: {
          contentHash: row.content_hash as string,
          ...(typeof row.package_id === "string" && row.package_id.length > 0 ? { packageId: row.package_id } : {}),
          title: row.title as string,
          location,
          overallProgress: Math.max(0, Math.min(1, overallProgress)),
          lastOpenedAt: Number(row.opened_at ?? 0),
          positionUpdatedAt: Number(row.updated_at ?? 0),
          positionUpdatedBy: typeof row.updated_by === "string" ? row.updated_by : null,
          positionSyncInitialized: Number(row.sync_initialized ?? 0) !== 0,
        },
      };
    });
  }

  getPreferences(): { mode: ReaderMode; pageLayout: PageLayout; appearance: Appearance } {
    const values = new Map((this.db.prepare("SELECT key, value FROM preferences").all() as Array<{ key: string; value: string }>).map(row => [row.key, row.value]));
    const number = (key: string, fallback: number): number => Number(values.get(key) ?? fallback);
    const storedColor = values.get("readerBackgroundColor");
    const backgroundColor = storedColor && /^#[0-9a-fA-F]{6}$/.test(storedColor) ? storedColor : undefined;
    const storedFontColor = values.get("readerFontColor");
    const fontColor = storedFontColor && /^#[0-9a-fA-F]{6}$/.test(storedFontColor) ? storedFontColor : undefined;
    const storedTheme = values.get("readerTheme");
    const theme = storedTheme === "custom" ? (backgroundColor ? "custom" : "system") : storedTheme === "light" || storedTheme === "dark" || storedTheme === "sepia" ? storedTheme : "system";
    return { mode: values.get("readerMode") === "paginated" ? "paginated" : "continuous", pageLayout: values.get("pageLayout") === "double" ? "double" : "single", appearance: { theme, ...(backgroundColor ? { backgroundColor } : {}), ...(fontColor ? { fontColor } : {}), fontSize: number("fontSize", 18), margin: number("readerMargin", 48), lineHeight: number("lineHeight", 1.55), paragraphSpacing: number("paragraphSpacing", 0.75), fontFamily: values.get("fontFamily") ?? "Liberation Sans Reader" } };
  }

  getSettingsMeta(): ReaderSettingsMeta {
    const row = this.db.prepare("SELECT updated_at, updated_by, preferred_font_family FROM reader_settings_meta WHERE id = 1").get() as { updated_at: number; updated_by: string | null; preferred_font_family: string } | undefined;
    if (!row) {
      return { updatedAt: 0, updatedBy: null, preferredFontFamily: this.getPreferences().appearance.fontFamily };
    }
    return {
      updatedAt: Number(row.updated_at ?? 0),
      updatedBy: row.updated_by ?? null,
      preferredFontFamily: row.preferred_font_family || "Liberation Sans Reader",
    };
  }

  getSyncedSettingsBundle(): SyncedSettingsBundle {
    const prefs = this.getPreferences();
    const meta = this.getSettingsMeta();
    return {
      mode: prefs.mode,
      pageLayout: prefs.pageLayout,
      appearance: prefs.appearance,
      preferredFontFamily: meta.preferredFontFamily,
      updatedAt: meta.updatedAt,
      updatedBy: meta.updatedBy,
    };
  }

  savePreferences(
    input: Partial<{ mode: ReaderMode; pageLayout: PageLayout; appearance: Appearance }>,
    options: { nowMs?: number; updatedBy?: string | null; preferredFontFamily?: string } = {},
  ): void {
    const update = (key: string, value: string): void => { this.db.prepare("INSERT INTO preferences(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value").run(key, value); };
    const nowMs = options.nowMs ?? Date.now();
    const updatedBy = options.updatedBy !== undefined ? options.updatedBy : this.getDeviceId();
    const existingMeta = this.getSettingsMeta();
    const preferredFontFamily = options.preferredFontFamily ?? input.appearance?.fontFamily ?? existingMeta.preferredFontFamily;
    this.db.exec("BEGIN");
    try {
      if (input.mode) update("readerMode", input.mode);
      if (input.pageLayout) update("pageLayout", input.pageLayout);
      if (input.appearance?.backgroundColor) update("readerBackgroundColor", input.appearance.backgroundColor);
      if (input.appearance) {
        if (input.appearance.fontColor) update("readerFontColor", input.appearance.fontColor);
        else this.db.prepare("DELETE FROM preferences WHERE key = ?").run("readerFontColor");
      }
      if (input.appearance) for (const [key, value] of Object.entries({ readerTheme: input.appearance.theme, fontSize: input.appearance.fontSize, readerMargin: input.appearance.margin, lineHeight: input.appearance.lineHeight, paragraphSpacing: input.appearance.paragraphSpacing, fontFamily: input.appearance.fontFamily })) update(key, String(value));
      this.db.prepare(
        "INSERT INTO reader_settings_meta(id, updated_at, updated_by, preferred_font_family) VALUES (1, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET updated_at = excluded.updated_at, updated_by = excluded.updated_by, preferred_font_family = excluded.preferred_font_family",
      ).run(nowMs, updatedBy, preferredFontFamily);
      this.db.exec("COMMIT");
    } catch (error) { this.db.exec("ROLLBACK"); throw error; }
  }

  applySyncedSettings(bundle: SyncedSettingsBundle, resolvedFontFamily: string): void {
    this.savePreferences(
      {
        mode: bundle.mode,
        pageLayout: bundle.pageLayout,
        appearance: { ...bundle.appearance, fontFamily: resolvedFontFamily },
      },
      {
        nowMs: bundle.updatedAt,
        updatedBy: bundle.updatedBy,
        preferredFontFamily: bundle.preferredFontFamily,
      },
    );
  }

  // --- Paired peers & credential sync metadata ---

  listPairedPeers(): PairedPeerRecord[] {
    const rows = this.db.prepare("SELECT * FROM paired_peers ORDER BY paired_at DESC").all() as Array<Record<string, unknown>>;
    return rows.map(rowToPairedPeer);
  }

  getPairedPeer(endpointId: string): PairedPeerRecord | undefined {
    const row = this.db.prepare("SELECT * FROM paired_peers WHERE endpoint_id = ?").get(endpointId) as Record<string, unknown> | undefined;
    return row ? rowToPairedPeer(row) : undefined;
  }

  upsertPairedPeer(peer: PairedPeerRecord): void {
    this.db.prepare(
      "INSERT INTO paired_peers(endpoint_id, device_id, device_name, platform, relay_url_hint, paired_at, last_seen_at, credential_sync_enabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(endpoint_id) DO UPDATE SET device_id = excluded.device_id, device_name = excluded.device_name, platform = excluded.platform, relay_url_hint = excluded.relay_url_hint, last_seen_at = excluded.last_seen_at, credential_sync_enabled = excluded.credential_sync_enabled",
    ).run(
      peer.endpointId,
      peer.deviceId,
      peer.deviceName,
      peer.platform,
      peer.relayUrlHint ?? null,
      peer.pairedAt,
      peer.lastSeenAt,
      peer.credentialSyncEnabled ? 1 : 0,
    );
  }

  updatePeerLastSeen(endpointId: string, lastSeenAt: number, relayUrlHint?: string): void {
    if (relayUrlHint !== undefined) {
      this.db.prepare("UPDATE paired_peers SET last_seen_at = ?, relay_url_hint = ? WHERE endpoint_id = ?").run(lastSeenAt, relayUrlHint, endpointId);
    } else {
      this.db.prepare("UPDATE paired_peers SET last_seen_at = ? WHERE endpoint_id = ?").run(lastSeenAt, endpointId);
    }
  }

  removePairedPeer(endpointId: string): boolean {
    const info = this.db.prepare("DELETE FROM paired_peers WHERE endpoint_id = ?").run(endpointId);
    return Number(info.changes) > 0;
  }

  clearPairedPeers(): void {
    this.db.prepare("DELETE FROM paired_peers").run();
  }

  listLocalCatalogBooks(): LocalCatalogBookSource[] {
    const rows = this.db.prepare(
      "SELECT b.id, b.source_path, b.source_size, b.content_hash, b.package_id, b.title, b.author, b.opened_at, COALESCE(p.overall_progress, p.resource_progress, 0) AS overall_progress FROM books b LEFT JOIN reading_positions p ON p.book_id = b.id ORDER BY b.opened_at IS NULL, b.opened_at DESC, b.added_at DESC",
    ).all() as Array<Record<string, unknown>>;
    return rows.map((row) => {
      const size = Number(row.source_size ?? 0);
      return {
        bookId: row.id as string,
        sourcePath: row.source_path as string,
        sourceSize: size,
        item: {
          contentHash: row.content_hash as string,
          title: (row.title as string) || "Untitled book",
          author: typeof row.author === "string" ? row.author : "",
          ...(typeof row.package_id === "string" && row.package_id.length > 0 ? { packageId: row.package_id } : {}),
          ...(size >= 0 && size <= limits.maxTrustedArchiveBytes ? { fileSizeBytes: size } : {}),
          overallProgress: Math.max(0, Math.min(1, Number(row.overall_progress ?? 0))),
          lastOpenedAt: Math.max(0, Number(row.opened_at ?? 0)),
          available: true,
        },
      };
    });
  }

  replacePeerBookCatalog(peerEndpointId: string, books: PeerBookCatalogItem[], syncedAt = Date.now()): void {
    this.db.exec("BEGIN");
    try {
      this.db.prepare("DELETE FROM peer_book_catalog WHERE peer_endpoint_id = ?").run(peerEndpointId);
      const insert = this.db.prepare(
        "INSERT INTO peer_book_catalog(peer_endpoint_id, content_hash, title, author, package_id, file_size_bytes, overall_progress, last_opened_at, available, synced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      );
      for (const book of books) {
        insert.run(
          peerEndpointId,
          book.contentHash,
          book.title.slice(0, 500),
          book.author.slice(0, 300),
          book.packageId ?? null,
          book.fileSizeBytes ?? null,
          Math.max(0, Math.min(1, book.overallProgress)),
          Math.max(0, book.lastOpenedAt),
          book.available ? 1 : 0,
          syncedAt,
        );
      }
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }

  mergeSyncEntriesIntoPeerCatalog(peerEndpointId: string, entries: SyncBookEntry[], syncedAt = Date.now()): void {
    if (!this.getPairedPeer(peerEndpointId)) return;
    const existing = new Map(
      (this.db.prepare("SELECT content_hash, author, file_size_bytes, available FROM peer_book_catalog WHERE peer_endpoint_id = ?").all(peerEndpointId) as Array<Record<string, unknown>>)
        .map((row) => [row.content_hash as string, row]),
    );
    this.db.exec("BEGIN");
    try {
      const upsert = this.db.prepare(
        "INSERT INTO peer_book_catalog(peer_endpoint_id, content_hash, title, author, package_id, file_size_bytes, overall_progress, last_opened_at, available, synced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(peer_endpoint_id, content_hash) DO UPDATE SET title = excluded.title, package_id = COALESCE(excluded.package_id, peer_book_catalog.package_id), overall_progress = excluded.overall_progress, last_opened_at = excluded.last_opened_at, synced_at = excluded.synced_at",
      );
      for (const entry of entries) {
        const prev = existing.get(entry.contentHash);
        upsert.run(
          peerEndpointId,
          entry.contentHash,
          (entry.title ?? "Untitled book").slice(0, 500),
          typeof prev?.author === "string" ? prev.author : "",
          entry.packageId ?? null,
          typeof prev?.file_size_bytes === "number" ? prev.file_size_bytes : null,
          Math.max(0, Math.min(1, entry.overallProgress)),
          Math.max(0, entry.lastOpenedAt),
          prev ? Number(prev.available ?? 1) : 1,
          syncedAt,
        );
      }
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }

  listPeerBookCatalog(peerEndpointId: string): { books: PeerCatalogBookRecord[]; lastSyncedAt: number | null } {
    const rows = this.db.prepare(
      "SELECT c.*, b.id AS local_book_id FROM peer_book_catalog c LEFT JOIN books b ON b.content_hash = c.content_hash WHERE c.peer_endpoint_id = ? ORDER BY c.last_opened_at DESC, c.title COLLATE NOCASE ASC",
    ).all(peerEndpointId) as Array<Record<string, unknown>>;
    let lastSyncedAt: number | null = null;
    const books: PeerCatalogBookRecord[] = rows.map((row) => {
      const syncedAt = Number(row.synced_at ?? 0);
      if (syncedAt > 0 && (lastSyncedAt === null || syncedAt > lastSyncedAt)) lastSyncedAt = syncedAt;
      const localBookId = typeof row.local_book_id === "string" && row.local_book_id.length > 0 ? row.local_book_id : undefined;
      return {
        peerEndpointId,
        contentHash: row.content_hash as string,
        title: row.title as string,
        author: typeof row.author === "string" ? row.author : "",
        ...(typeof row.package_id === "string" && row.package_id.length > 0 ? { packageId: row.package_id } : {}),
        ...(typeof row.file_size_bytes === "number" ? { fileSizeBytes: row.file_size_bytes } : {}),
        overallProgress: Math.max(0, Math.min(1, Number(row.overall_progress ?? 0))),
        lastOpenedAt: Math.max(0, Number(row.last_opened_at ?? 0)),
        available: Number(row.available ?? 1) !== 0,
        syncedAt,
        onThisDevice: Boolean(localBookId),
        ...(localBookId ? { localBookId } : {}),
      };
    });
    return { books, lastSyncedAt };
  }

  updatePeerDeviceName(endpointId: string, deviceName: string): void {
    this.db.prepare("UPDATE paired_peers SET device_name = ? WHERE endpoint_id = ?").run(deviceName, endpointId);
  }

  listCredentialSyncMeta(): CredentialSyncMetaRecord[] {
    const rows = this.db.prepare("SELECT provider, version_id, updated_at, updated_by, tombstone FROM credential_sync_meta ORDER BY provider ASC").all() as Array<Record<string, unknown>>;
    return rows.map(rowToCredentialSyncMeta);
  }

  getCredentialSyncMeta(provider: CloudProvider): CredentialSyncMetaRecord | undefined {
    const row = this.db.prepare("SELECT provider, version_id, updated_at, updated_by, tombstone FROM credential_sync_meta WHERE provider = ?").get(provider) as Record<string, unknown> | undefined;
    return row ? rowToCredentialSyncMeta(row) : undefined;
  }

  upsertCredentialSyncMeta(meta: CredentialSyncMetaRecord): void {
    this.db.prepare(
      "INSERT INTO credential_sync_meta(provider, version_id, updated_at, updated_by, tombstone) VALUES (?, ?, ?, ?, ?) ON CONFLICT(provider) DO UPDATE SET version_id = excluded.version_id, updated_at = excluded.updated_at, updated_by = excluded.updated_by, tombstone = excluded.tombstone",
    ).run(meta.provider, meta.versionId, meta.updatedAt, meta.updatedBy, meta.tombstone ? 1 : 0);
  }
}

function rowToLocation(row: Record<string, unknown>): ReaderLocation {
  return {
    href: row.href as string,
    ...(row.cfi ? { cfi: row.cfi as string } : {}),
    ...(row.quote ? { quote: row.quote as string } : {}),
    ...(row.quote_prefix ? { quotePrefix: row.quote_prefix as string } : {}),
    ...(row.quote_suffix ? { quoteSuffix: row.quote_suffix as string } : {}),
    ...(row.nav_id ? { navId: row.nav_id as string } : {}),
    ...(typeof row.nav_progress === "number" ? { navProgress: row.nav_progress } : {}),
    ...(typeof row.resource_progress === "number" ? { resourceProgress: row.resource_progress } : {}),
  };
}

function rowToPairedPeer(row: Record<string, unknown>): PairedPeerRecord {
  return {
    endpointId: row.endpoint_id as string,
    deviceId: row.device_id as string,
    deviceName: row.device_name as string,
    platform: row.platform as PeerPlatform,
    ...(typeof row.relay_url_hint === "string" && row.relay_url_hint.length > 0 ? { relayUrlHint: row.relay_url_hint } : {}),
    pairedAt: Number(row.paired_at ?? 0),
    lastSeenAt: Number(row.last_seen_at ?? 0),
    credentialSyncEnabled: Number(row.credential_sync_enabled ?? 0) !== 0,
  };
}

function rowToCredentialSyncMeta(row: Record<string, unknown>): CredentialSyncMetaRecord {
  return {
    provider: row.provider as CloudProvider,
    versionId: row.version_id as string,
    updatedAt: Number(row.updated_at ?? 0),
    updatedBy: row.updated_by as string,
    tombstone: Number(row.tombstone ?? 0) !== 0,
  };
}

export async function revalidateSource(book: BookRow, repository: LibraryRepository): Promise<void> {
  let stat: Awaited<ReturnType<typeof fs.stat>>;
  try { stat = await fs.stat(book.source_path); } catch (error) { throw sourceValidationError(error); }
  if (!stat.isFile()) throw new SourceValidationError("MISSING");
  if (stat.size > limits.maxTrustedArchiveBytes) throw new SourceValidationError("UNREADABLE");
  let bytes: Buffer;
  try { bytes = await fs.readFile(book.source_path); } catch (error) { throw sourceValidationError(error); }
  const hash = createHash("sha256").update(bytes).digest("hex");
  if (hash !== book.content_hash) throw new SourceValidationError("CHANGED");
  if (stat.size !== book.source_size || stat.mtimeMs !== book.source_mtime_ms) repository.updateSourceEvidence(book.id, stat.size, stat.mtimeMs);
}

export async function inspectLocalEpub(sourcePath: string): Promise<{ sourcePath: string; size: number; mtimeMs: number; hash: string; title: string; author: string }> {
  const sourcePathResolved = path.resolve(sourcePath);
  const stat = await fs.stat(sourcePathResolved);
  const bytes = await fs.readFile(sourcePathResolved);
  const hash = createHash("sha256").update(bytes).digest("hex");
  // EPUB metadata extraction is performed by ReaderAdapter in Epic 3. Filename is the explicit interim library fallback.
  const title = path.basename(sourcePathResolved, path.extname(sourcePathResolved));
  return { sourcePath: sourcePathResolved, size: stat.size, mtimeMs: stat.mtimeMs, hash, title: title || "Untitled book", author: "Unknown author" };
}
