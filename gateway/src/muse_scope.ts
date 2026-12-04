/**
 * Which vault folders Meta's Muse cloud may search and read (M5). Everything
 * Muse reads leaves for Meta's servers, so it sees only the folders the owner
 * shares: MUSE_VAULT_FOLDERS, a comma list ("*" for all, "none" for nothing).
 * The default keeps personal memory, agent output and photo notes private.
 *
 * "daily" holds the digests, which summarise every folder, so Muse may read
 * it only when every folder is shared ("*").
 */
export const DEFAULT_MUSE_VAULT_FOLDERS = "lists,memos";

export class MuseVaultScope {
  private readonly all: boolean;
  private readonly folders: Set<string>;

  constructor(raw: string | undefined) {
    const v = (raw ?? DEFAULT_MUSE_VAULT_FOLDERS).trim().toLowerCase();
    this.all = v === "*";
    this.folders = new Set(
      v === "*" || v === "none" ? [] : v.split(",").map((s) => s.trim()).filter(Boolean)
    );
  }

  allows(folder: string): boolean {
    const f = String(folder).toLowerCase();
    if (f === "daily") return this.all; // digests summarise private folders too
    return this.all || this.folders.has(f);
  }

  /** For the Privacy page and logs. */
  describe(): string {
    if (this.all) return "every vault folder";
    const shared = [...this.folders].filter((f) => f !== "daily");
    if (shared.length === 0) return "no vault folders";
    return shared.join(", ");
  }
}
