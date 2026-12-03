import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import type { AgentJob, R1Mode } from "../../shared/protocol.js";

export type VaultFolder = "memos" | "vision" | "memory" | "agents" | "lists" | "daily";

export interface ChecklistItem {
  lineIndex: number;
  text: string;
  checked: boolean;
}

export interface VaultNote {
  id: string;
  relPath: string;
  folder: VaultFolder;
  title: string;
  tags: string[];
  body: string;
  createdAt: string;
  checklist?: ChecklistItem[];
}

export function parseChecklist(body: string): ChecklistItem[] {
  const lines = body.split(/\r?\n/);
  const items: ChecklistItem[] = [];
  for (let i = 0; i < lines.length; i++) {
    const m = lines[i].match(/^\s*-\s+\[([ xX])\]\s+(.+)$/);
    if (m) {
      items.push({
        lineIndex: i,
        checked: m[1].toLowerCase() === "x",
        text: m[2].trim(),
      });
    }
  }
  return items;
}

function slugify(s: string): string {
  return (
    s
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, "-")
      .replace(/^-|-$/g, "")
      .slice(0, 42) || "note"
  );
}

function cosineSim(a: number[], b: number[]): number {
  if (a.length === 0 || a.length !== b.length) return 0;
  let dot = 0;
  let na = 0;
  let nb = 0;
  for (let i = 0; i < a.length; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  const denom = Math.sqrt(na) * Math.sqrt(nb);
  return denom > 0 ? dot / denom : 0;
}

export class VaultStore {
  readonly rootDir: string;
  readonly db: DatabaseSync;
  private onNoteMutated?: (note: VaultNote) => void;

  constructor(rootDir: string) {
    this.rootDir = path.resolve(rootDir);
    for (const sub of ["memos", "vision", "memory", "agents", "lists", "daily", "assets"]) {
      fs.mkdirSync(path.join(this.rootDir, sub), { recursive: true });
    }
    const dbPath = path.join(this.rootDir, ".index.sqlite");
    this.db = new DatabaseSync(dbPath);
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      CREATE TABLE IF NOT EXISTS notes (
        id TEXT PRIMARY KEY,
        rel_path TEXT NOT NULL UNIQUE,
        folder TEXT NOT NULL,
        title TEXT NOT NULL,
        tags TEXT NOT NULL,
        body TEXT NOT NULL,
        created_at TEXT NOT NULL
      );
      CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(
        id UNINDEXED,
        title,
        tags,
        body,
        tokenize = 'porter unicode61'
      );
      CREATE TABLE IF NOT EXISTS note_embeddings (
        id TEXT PRIMARY KEY,
        model TEXT NOT NULL,
        dims INTEGER NOT NULL,
        vec_json TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS offline_receipts (
        capture_id TEXT PRIMARY KEY,
        sha256 TEXT NOT NULL,
        note_path TEXT NOT NULL,
        title TEXT NOT NULL,
        summary TEXT NOT NULL,
        created_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS agent_jobs (
        job_id TEXT PRIMARY KEY,
        payload_json TEXT NOT NULL,
        status TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );
    `);
  }

  /** Register an async callback invoked after any note insert/update (e.g. background embedding indexer). */
  setNoteMutationHook(cb: (note: VaultNote) => void): void {
    this.onNoteMutated = cb;
  }

  // ---- Persistent Distilled User Profile (`memory/profile.md`) --------------

  getProfilePath(): string {
    return path.join(this.rootDir, "memory", "profile.md");
  }

  getProfile(maxChars = 2000): string {
    const p = this.getProfilePath();
    if (!fs.existsSync(p)) return "";
    try {
      return fs.readFileSync(p, "utf8").trim().slice(0, maxChars);
    } catch {
      return "";
    }
  }

  appendProfileFact(fact: string): { path: string; added: boolean } {
    const clean = fact.replace(/^[-*•]\s*/, "").trim();
    const p = this.getProfilePath();
    if (!clean) return { path: "memory/profile.md", added: false };

    let cur = "";
    if (fs.existsSync(p)) {
      cur = fs.readFileSync(p, "utf8");
    } else {
      cur = [
        "---",
        'title: "Personal Profile & Memory"',
        "tags: [\"r1\", \"memory\", \"profile\"]",
        "---",
        "",
        "# Personal Profile",
        "",
      ].join("\n");
    }

    // Deduplicate case-insensitively
    if (cur.toLowerCase().includes(clean.toLowerCase())) {
      return { path: "memory/profile.md", added: false };
    }

    const updated = `${cur.trimEnd()}\n- ${clean}\n`;
    fs.writeFileSync(p, updated, "utf8");
    return { path: "memory/profile.md", added: true };
  }

  // ---- Notes CRUD, Checklists & Append -------------------------------------

  saveNote(opts: {
    folder: VaultFolder;
    title: string;
    body: string;
    tags?: string[];
    createdAt?: string;
    imageBytes?: Buffer;
    sourceMode?: R1Mode;
    fixedRelPath?: string;
  }): VaultNote {
    const id = crypto.randomBytes(6).toString("hex");
    const createdAt = opts.createdAt ?? new Date().toISOString();
    const stamp = createdAt.replace(/[:.]/g, "-").slice(0, 19);
    const slug = slugify(opts.title);

    let imageLink = "";
    if (opts.imageBytes && opts.imageBytes.length > 0) {
      const assetRel = `assets/${stamp}-${id}.jpg`;
      fs.writeFileSync(path.join(this.rootDir, assetRel), opts.imageBytes);
      imageLink = `\n\n![capture](../${assetRel})\n`;
    }

    const tags = Array.from(new Set(["r1", opts.folder, ...(opts.tags ?? [])]));
    const relPath = opts.fixedRelPath ?? `${opts.folder}/${stamp}-${slug}-${id.slice(0, 4)}.md`;
    const bodyClean = opts.body.trim();
    this.writeMarkdownFile(relPath, {
      id,
      title: opts.title,
      createdAt,
      mode: opts.sourceMode ?? opts.folder,
      tags,
      body: bodyClean,
      imageLink,
    });

    const tagsStr = tags.join(" ");
    this.db
      .prepare(
        `INSERT INTO notes (id, rel_path, folder, title, tags, body, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`
      )
      .run(id, relPath, opts.folder, opts.title, tagsStr, bodyClean, createdAt);

    this.db
      .prepare(`INSERT INTO notes_fts (id, title, tags, body) VALUES (?, ?, ?, ?)`)
      .run(id, opts.title, tagsStr, bodyClean);

    const note: VaultNote = {
      id,
      relPath,
      folder: opts.folder,
      title: opts.title,
      tags,
      body: bodyClean,
      createdAt,
      checklist: parseChecklist(bodyClean),
    };
    this.onNoteMutated?.(note);
    return note;
  }

  findNoteByTitle(folder: VaultFolder, title: string): VaultNote | null {
    const wantSlug = slugify(title);
    const rows = this.db
      .prepare(
        `SELECT id, rel_path, folder, title, tags, body, created_at
         FROM notes
         WHERE folder = ?
         ORDER BY created_at DESC
         LIMIT 100`
      )
      .all(folder) as Array<Record<string, string>>;

    const norm = (s: string) =>
      s
        .toLowerCase()
        .replace(/\b(list|notes?|memo)\b/g, "")
        .replace(/[^a-z0-9]+/g, "")
        .trim();
    const wantNorm = norm(title);

    for (const r of rows) {
      if (
        r.title.toLowerCase() === title.toLowerCase() ||
        slugify(r.title) === wantSlug ||
        (wantNorm.length >= 3 && norm(r.title) === wantNorm)
      ) {
        return this.rowToNote(r);
      }
    }
    return null;
  }

  appendToNote(opts: {
    folder: VaultFolder;
    title: string;
    items: string[];
    isChecklist?: boolean;
    tags?: string[];
  }): VaultNote {
    const cleanItems = opts.items.map((s) => s.trim()).filter(Boolean);
    const formatted = cleanItems.map((it) => {
      if (opts.isChecklist) {
        const bare = it.replace(/^[-*•]\s*(\[[ xX]\]\s*)?/, "").trim();
        return `- [ ] ${bare}`;
      }
      return it;
    });

    const existing = this.findNoteByTitle(opts.folder, opts.title);
    if (!existing) {
      return this.saveNote({
        folder: opts.folder,
        title: opts.title,
        body: formatted.join("\n"),
        tags: [...(opts.tags ?? []), ...(opts.isChecklist ? ["checklist"] : [])],
        fixedRelPath: opts.folder === "lists" ? `lists/${slugify(opts.title)}.md` : undefined,
      });
    }

    const newBody = [existing.body.trim(), ...formatted].filter(Boolean).join("\n");
    return this.updateNoteBody(existing, newBody);
  }

  toggleChecklistItem(noteId: string, lineIndex: number): { note: VaultNote; item: ChecklistItem } | null {
    const existing = this.getNote(noteId);
    if (!existing) return null;
    const lines = existing.body.split(/\r?\n/);
    if (lineIndex < 0 || lineIndex >= lines.length) return null;

    const line = lines[lineIndex];
    const m = line.match(/^(\s*-\s+\[)([ xX])(\]\s+)(.+)$/);
    if (!m) return null;

    const nowChecked = m[2].toLowerCase() !== "x";
    lines[lineIndex] = `${m[1]}${nowChecked ? "x" : " "}${m[3]}${m[4]}`;
    const updated = this.updateNoteBody(existing, lines.join("\n"));
    return {
      note: updated,
      item: { lineIndex, text: m[4].trim(), checked: nowChecked },
    };
  }

  upsertDailyDigest(dateStr: string, body: string): VaultNote {
    const relPath = `daily/${dateStr}.md`;
    const row = this.db
      .prepare(
        `SELECT id, rel_path, folder, title, tags, body, created_at
         FROM notes WHERE rel_path = ?`
      )
      .get(relPath) as Record<string, string> | undefined;

    if (row) {
      return this.updateNoteBody(this.rowToNote(row), body.trim());
    }
    return this.saveNote({
      folder: "daily",
      title: `Daily Digest ${dateStr}`,
      body: body.trim(),
      tags: ["daily", "digest"],
      fixedRelPath: relPath,
    });
  }

  private updateNoteBody(existing: VaultNote, newBody: string): VaultNote {
    const now = new Date().toISOString();
    const tagsStr = existing.tags.join(" ");
    // Preserve any trailing embedded image markdown link in the existing file
    let imageLink = "";
    const absPath = path.join(this.rootDir, existing.relPath);
    if (fs.existsSync(absPath)) {
      const raw = fs.readFileSync(absPath, "utf8");
      const m = raw.match(/\n!\[capture\]\([^\)]+\)\s*$/);
      if (m) imageLink = `\n${m[0].trim()}\n`;
    }

    this.writeMarkdownFile(existing.relPath, {
      id: existing.id,
      title: existing.title,
      createdAt: existing.createdAt,
      mode: existing.folder,
      tags: existing.tags,
      body: newBody,
      imageLink,
    });

    this.db
      .prepare(`UPDATE notes SET body = ?, created_at = ? WHERE id = ?`)
      .run(newBody, now, existing.id);
    this.db.prepare(`DELETE FROM notes_fts WHERE id = ?`).run(existing.id);
    this.db
      .prepare(`INSERT INTO notes_fts (id, title, tags, body) VALUES (?, ?, ?, ?)`)
      .run(existing.id, existing.title, tagsStr, newBody);

    const updated: VaultNote = {
      ...existing,
      body: newBody,
      createdAt: now,
      checklist: parseChecklist(newBody),
    };
    this.onNoteMutated?.(updated);
    return updated;
  }

  private writeMarkdownFile(
    relPath: string,
    opts: {
      id: string;
      title: string;
      createdAt: string;
      mode: string;
      tags: string[];
      body: string;
      imageLink: string;
    }
  ): void {
    const md = [
      "---",
      `id: ${opts.id}`,
      `title: ${JSON.stringify(opts.title)}`,
      `created_at: ${opts.createdAt}`,
      `mode: ${opts.mode}`,
      `tags: [${opts.tags.map((t) => JSON.stringify(t)).join(", ")}]`,
      "---",
      "",
      `# ${opts.title}`,
      "",
      opts.body.trim(),
      opts.imageLink,
    ].join("\n");
    const abs = path.join(this.rootDir, relPath);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, md, "utf8");
  }

  // ---- Querying, Embeddings & Hybrid Search --------------------------------

  getNote(id: string): VaultNote | null {
    const row = this.db
      .prepare(`SELECT id, rel_path, folder, title, tags, body, created_at FROM notes WHERE id = ?`)
      .get(id) as Record<string, string> | undefined;
    return row ? this.rowToNote(row) : null;
  }

  editNoteBody(id: string, newBody: string): VaultNote | null {
    const existing = this.getNote(id);
    if (!existing) return null;
    return this.updateNoteBody(existing, newBody);
  }

  listAssets(limit = 30): Array<{ name: string; size: number; mtime: string }> {
    const dir = path.join(this.rootDir, "assets");
    if (!fs.existsSync(dir)) return [];
    const files = fs
      .readdirSync(dir)
      .filter((f) => /\.(jpe?g|png|webp)$/i.test(f))
      .map((name) => {
        const st = fs.statSync(path.join(dir, name));
        return { name, size: st.size, mtime: st.mtime.toISOString() };
      })
      .sort((a, b) => b.mtime.localeCompare(a.mtime));
    return files.slice(0, limit);
  }

  listNotes(opts?: { folder?: string; limit?: number }): VaultNote[] {
    const limit = Math.max(1, Math.min(50, opts?.limit ?? 20));
    const folder = (opts?.folder || "").trim().toLowerCase();
    const rows =
      folder && folder !== "all"
        ? (this.db
            .prepare(
              `SELECT id, rel_path, folder, title, tags, body, created_at
               FROM notes
               WHERE folder = ?
               ORDER BY created_at DESC
               LIMIT ?`
            )
            .all(folder, limit) as Array<Record<string, string>>)
        : (this.db
            .prepare(
              `SELECT id, rel_path, folder, title, tags, body, created_at
               FROM notes
               ORDER BY created_at DESC
               LIMIT ?`
            )
            .all(limit) as Array<Record<string, string>>);
    return rows.map((r) => this.rowToNote(r));
  }

  notesForDate(datePrefix: string): VaultNote[] {
    const rows = this.db
      .prepare(
        `SELECT id, rel_path, folder, title, tags, body, created_at
         FROM notes
         WHERE created_at LIKE ? AND folder != 'daily'
         ORDER BY created_at ASC
         LIMIT 60`
      )
      .all(`${datePrefix}%`) as Array<Record<string, string>>;
    return rows.map((r) => this.rowToNote(r));
  }

  setEmbedding(noteId: string, model: string, vec: number[]): void {
    if (!vec || vec.length === 0) return;
    this.db
      .prepare(
        `INSERT OR REPLACE INTO note_embeddings (id, model, dims, vec_json, updated_at)
         VALUES (?, ?, ?, ?, ?)`
      )
      .run(noteId, model, vec.length, JSON.stringify(vec), new Date().toISOString());
  }

  search(query: string, limit = 5): VaultNote[] {
    const cleaned = query
      .replace(/[^\w\s]/g, " ")
      .trim()
      .split(/\s+/)
      .filter((w) => w.length >= 2)
      .slice(0, 8)
      .map((w) => `"${w}"`)
      .join(" OR ");

    if (!cleaned) {
      return this.recentNotes(limit);
    }

    const rows = this.db
      .prepare(
        `SELECT n.id, n.rel_path, n.folder, n.title, n.tags, n.body, n.created_at
         FROM notes_fts f
         JOIN notes n ON n.id = f.id
         WHERE notes_fts MATCH ?
         ORDER BY bm25(notes_fts)
         LIMIT ?`
      )
      .all(cleaned, limit) as Array<Record<string, string>>;

    if (rows.length === 0) return this.recentNotes(Math.min(limit, 3));
    return rows.map((r) => this.rowToNote(r));
  }

  /**
   * Hybrid FTS5 + cosine semantic similarity search fused with Reciprocal Rank Fusion (RRF).
   */
  hybridSearch(query: string, queryVec: number[] | null, limit = 6): VaultNote[] {
    const ftsHits = this.search(query, Math.max(limit * 2, 10));
    if (!queryVec || queryVec.length === 0) {
      return ftsHits.slice(0, limit);
    }

    const embRows = this.db
      .prepare(`SELECT id, vec_json FROM note_embeddings WHERE dims = ?`)
      .all(queryVec.length) as Array<{ id: string; vec_json: string }>;

    if (embRows.length === 0) {
      return ftsHits.slice(0, limit);
    }

    const vecScored: Array<{ id: string; score: number }> = [];
    for (const row of embRows) {
      try {
        const v = JSON.parse(row.vec_json) as number[];
        const sim = cosineSim(queryVec, v);
        if (sim > 0.28) vecScored.push({ id: row.id, score: sim });
      } catch {}
    }
    vecScored.sort((a, b) => b.score - a.score);

    const rrf = new Map<string, number>();
    ftsHits.forEach((n, idx) => {
      rrf.set(n.id, (rrf.get(n.id) ?? 0) + 1 / (60 + idx + 1));
    });
    vecScored.slice(0, 15).forEach((v, idx) => {
      rrf.set(v.id, (rrf.get(v.id) ?? 0) + 1.15 / (60 + idx + 1));
    });

    const rankedIds = Array.from(rrf.entries())
      .sort((a, b) => b[1] - a[1])
      .slice(0, limit)
      .map(([id]) => id);

    const noteMap = new Map<string, VaultNote>();
    for (const n of ftsHits) noteMap.set(n.id, n);

    const out: VaultNote[] = [];
    for (const id of rankedIds) {
      const hit = noteMap.get(id) ?? this.getNote(id);
      if (hit) out.push(hit);
    }
    return out;
  }

  recentNotes(limit = 5): VaultNote[] {
    const rows = this.db
      .prepare(
        `SELECT id, rel_path, folder, title, tags, body, created_at
         FROM notes
         ORDER BY created_at DESC
         LIMIT ?`
      )
      .all(limit) as Array<Record<string, string>>;
    return rows.map((r) => this.rowToNote(r));
  }

  stats(): { total_notes: number; embedded_notes: number; vault_dir: string } {
    const row = this.db.prepare(`SELECT COUNT(*) AS c FROM notes`).get() as { c: number };
    const emb = this.db.prepare(`SELECT COUNT(*) AS c FROM note_embeddings`).get() as { c: number };
    return {
      total_notes: Number(row?.c ?? 0),
      embedded_notes: Number(emb?.c ?? 0),
      vault_dir: this.rootDir,
    };
  }

  // ---- Offline Receipts & Agent Jobs ---------------------------------------

  getOfflineReceipt(captureId: string): { sha256: string; note_path: string; title: string; summary: string } | null {
    const row = this.db
      .prepare(`SELECT sha256, note_path, title, summary FROM offline_receipts WHERE capture_id = ?`)
      .get(captureId) as { sha256: string; note_path: string; title: string; summary: string } | undefined;
    return row ?? null;
  }

  saveOfflineReceipt(captureId: string, sha256: string, notePath: string, title: string, summary: string): void {
    this.db
      .prepare(
        `INSERT OR REPLACE INTO offline_receipts (capture_id, sha256, note_path, title, summary, created_at)
         VALUES (?, ?, ?, ?, ?, ?)`
      )
      .run(captureId, sha256, notePath, title, summary, new Date().toISOString());
  }

  upsertJob(job: AgentJob): void {
    this.db
      .prepare(
        `INSERT OR REPLACE INTO agent_jobs (job_id, payload_json, status, updated_at)
         VALUES (?, ?, ?, ?)`
      )
      .run(job.job_id, JSON.stringify(job), job.status, job.updated_at);
  }

  listJobs(limit = 20): AgentJob[] {
    const rows = this.db
      .prepare(`SELECT payload_json FROM agent_jobs ORDER BY updated_at DESC LIMIT ?`)
      .all(limit) as Array<{ payload_json: string }>;
    return rows.map((r) => JSON.parse(r.payload_json) as AgentJob);
  }

  getJob(jobId: string): AgentJob | null {
    const row = this.db
      .prepare(`SELECT payload_json FROM agent_jobs WHERE job_id = ?`)
      .get(jobId) as { payload_json: string } | undefined;
    return row ? (JSON.parse(row.payload_json) as AgentJob) : null;
  }

  private rowToNote(r: Record<string, string>): VaultNote {
    const body = r.body ?? "";
    return {
      id: r.id,
      relPath: r.rel_path,
      folder: r.folder as VaultFolder,
      title: r.title,
      tags: (r.tags ?? "").split(/\s+/).filter(Boolean),
      body,
      createdAt: r.created_at,
      checklist: parseChecklist(body),
    };
  }
}
