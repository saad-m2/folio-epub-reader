import { randomUUID } from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import type { AnkiCardJob } from "../../shared/anki";
import type { NormalizedCardInput } from "./deck-store";

function parseRow(row?: Record<string, unknown>): AnkiCardJob | undefined {
  return row ? (JSON.parse(String(row.payload)) as AnkiCardJob) : undefined;
}

export class AnkiJobQueue {
  private readonly db: DatabaseSync;
  private readonly owner = randomUUID();
  private closed = false;

  constructor(filename: string) {
    this.db = new DatabaseSync(filename);
    this.db.exec(`
      PRAGMA busy_timeout = 5000;
      PRAGMA journal_mode = WAL;
      CREATE TABLE IF NOT EXISTS jobs (
        id TEXT PRIMARY KEY,
        payload TEXT NOT NULL,
        due INTEGER,
        owner TEXT,
        lease INTEGER NOT NULL DEFAULT 0
      );
      CREATE INDEX IF NOT EXISTS pending ON jobs(due);
    `);
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.db.close();
  }

  enqueue(
    data: NormalizedCardInput,
    deckId: string,
    targetDeckName: string,
    id: string = randomUUID(),
    ankiProfile?: string,
  ): AnkiCardJob {
    const now = new Date().toISOString();
    const job: AnkiCardJob = {
      id,
      deckId,
      ...(ankiProfile ? { ankiProfile } : {}),
      targetDeckName,
      word: data.word,
      context: data.context ?? null,
      notes: data.notes ?? null,
      tags: data.tags ?? [],
      source: data.source ?? "Leaf",
      allowDuplicate: data.allowDuplicate ?? false,
      status: "queued",
      generated: null,
      ankiNoteId: null,
      attempts: 0,
      createdAt: now,
      updatedAt: now,
      retryAt: 0,
      error: null,
    };
    this.db
      .prepare("INSERT INTO jobs(id,payload,due) VALUES(?,?,0) ON CONFLICT DO NOTHING")
      .run(id, JSON.stringify(job));
    return this.get(id)!;
  }

  get(id: string): AnkiCardJob | undefined {
    return parseRow(
      this.db.prepare("SELECT payload FROM jobs WHERE id=?").get(id) as Record<string, unknown> | undefined,
    );
  }

  list(limit = 30): AnkiCardJob[] {
    return (
      this.db.prepare("SELECT payload FROM jobs ORDER BY rowid DESC LIMIT ?").all(limit) as Record<string, unknown>[]
    ).map((row) => parseRow(row)!);
  }

  claim(now = Date.now()): AnkiCardJob | undefined {
    const row = this.db
      .prepare(`
        UPDATE jobs SET owner=?, lease=? WHERE rowid=(
          SELECT rowid FROM jobs WHERE due<=? AND NOT EXISTS
            (SELECT 1 FROM jobs WHERE lease>?)
          ORDER BY due, rowid LIMIT 1
        ) RETURNING payload
      `)
      .get(this.owner, now + 60_000, now, now) as Record<string, unknown> | undefined;
    const job = parseRow(row);
    if (job) {
      job.attempts += 1;
      job.error = null;
      job.retryAt = 0;
    }
    return job;
  }

  renew(id: string): boolean {
    return (
      this.db
        .prepare("UPDATE jobs SET lease=? WHERE id=? AND owner=?")
        .run(Date.now() + 60_000, id, this.owner).changes === 1
    );
  }

  save(job: AnkiCardJob, release = false): void {
    job.updatedAt = new Date().toISOString();
    const done = ["failed", "completed", "duplicate"].includes(job.status);
    const result = this.db
      .prepare("UPDATE jobs SET payload=?,due=?,owner=?,lease=? WHERE id=? AND owner=?")
      .run(
        JSON.stringify(job),
        done ? null : job.retryAt,
        release ? null : this.owner,
        release ? 0 : Date.now() + 60_000,
        job.id,
        this.owner,
      );
    if (!result.changes) throw new Error("Job lease lost");
  }

  retry(id: string, regenerate = false): AnkiCardJob {
    const job = this.get(id);
    if (!job || job.status !== "failed") {
      throw new Error("Only failed jobs can be retried");
    }
    if (regenerate && !job.ankiNoteId) job.generated = null;
    job.status = job.ankiNoteId
      ? job.placementChecked
        ? "syncing"
        : "placing"
      : job.generated
        ? "ready_for_anki"
        : "queued";
    job.error = null;
    job.retryAt = 0;
    job.updatedAt = new Date().toISOString();
    const result = this.db
      .prepare(`UPDATE jobs SET payload=?,due=0 WHERE id=? AND due IS NULL AND json_extract(payload,'$.status')='failed'`)
      .run(JSON.stringify(job), id);
    if (!result.changes) throw new Error("Job was already retried");
    return job;
  }
}
