import fs from "node:fs";
import path from "node:path";

/**
 * What left the device today, and where it went. The R1 shows this on its
 * Privacy page: every request that carries the user's audio, images or words
 * to an outside service is counted here, per provider. Counts only, never
 * content. Persisted per day so a restart doesn't reset the picture.
 */
export interface ProviderEgress {
  requests: number;
  audio_seconds: number;
  images: number;
  text_chars: number;
  /** Hostnames contacted (web fetches), most recent last, capped. */
  hosts: string[];
}

export interface DailyEgress {
  date: string;
  providers: Record<string, ProviderEgress>;
}

const MAX_HOSTS = 30;

export class EgressLedger {
  private day: DailyEgress;

  constructor(private readonly file: string, private readonly dateKey: () => string) {
    this.day = this.load();
  }

  record(
    provider: string,
    usage: { audioBytes16k?: number; audioSeconds?: number; images?: number; textChars?: number; host?: string }
  ): void {
    this.rollIfNewDay();
    const p = (this.day.providers[provider] ??= { requests: 0, audio_seconds: 0, images: 0, text_chars: 0, hosts: [] });
    p.requests += 1;
    if (usage.audioBytes16k) p.audio_seconds += usage.audioBytes16k / 32_000; // 16 kHz mono PCM16
    if (usage.audioSeconds) p.audio_seconds += usage.audioSeconds;
    if (usage.images) p.images += usage.images;
    if (usage.textChars) p.text_chars += usage.textChars;
    if (usage.host) {
      p.hosts = [...p.hosts.filter((h) => h !== usage.host), usage.host].slice(-MAX_HOSTS);
    }
    this.save();
  }

  today(): DailyEgress {
    this.rollIfNewDay();
    const providers: Record<string, ProviderEgress> = {};
    for (const [name, p] of Object.entries(this.day.providers)) {
      providers[name] = { ...p, audio_seconds: Math.round(p.audio_seconds * 10) / 10, hosts: [...p.hosts] };
    }
    return { date: this.day.date, providers };
  }

  private rollIfNewDay(): void {
    const key = this.dateKey();
    if (this.day.date !== key) {
      this.day = { date: key, providers: {} };
      this.save();
    }
  }

  private load(): DailyEgress {
    try {
      const raw = JSON.parse(fs.readFileSync(this.file, "utf8")) as DailyEgress;
      if (raw && raw.date === this.dateKey() && raw.providers) return raw;
    } catch {}
    return { date: this.dateKey(), providers: {} };
  }

  private save(): void {
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true });
      fs.writeFileSync(this.file, JSON.stringify(this.day), { mode: 0o600 });
    } catch {}
  }
}
