/**
 * Which vault folders Meta's Muse cloud may search and read (M5). Everything
 * Muse reads leaves for Meta's servers, so it sees only the folders the owner
 * shares: MUSE_VAULT_FOLDERS, a comma list ("*" for all, "none" for nothing).
 * The default keeps personal memory, agent output and photo notes private.
 */
export const DEFAULT_MUSE_VAULT_FOLDERS = "lists,memos,daily";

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
    return this.all || this.folders.has(String(folder).toLowerCase());
  }

  /** For the Privacy page and logs. */
  describe(): string {
    if (this.all) return "every vault folder";
    if (this.folders.size === 0) return "no vault folders";
    return [...this.folders].join(", ");
  }
}
