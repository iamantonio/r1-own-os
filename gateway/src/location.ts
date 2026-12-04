/**
 * Where the user is, for Edison and the Gemini engines.
 *
 * The R1 has a MediaTek GNSS receiver (mnld + android.hardware.gnss 2.1 in
 * vendor) but no Google Play services, so there is no fused/network location
 * on the device. The device answers an `r1.location` skill with whatever it
 * has: a GPS fix if it can get one in time, plus the Wi-Fi access points and
 * cell towers it can see. This module turns that report into one location:
 *
 *   1. a fresh device fix (GPS)
 *   2. Wi-Fi / cell hints resolved by an MLS-compatible geolocation service
 *      (BeaconDB by default; Google's Geolocation API speaks the same JSON)
 *   3. an older device fix, up to STALE_FIX_MAX_S
 *   4. the configured home location (USER_HOME_LAT / USER_HOME_LON)
 *
 * and labels it ("Austin, Texas") with a reverse geocoder (Nominatim by
 * default). Every outside lookup is counted in the egress ledger.
 *
 * LOCATION_SHARING caps what anyone downstream sees:
 *   off     - the device is never asked; nothing is shared.
 *   city    - (default) Gemini prompts and Edison get the place name and
 *             coordinates rounded to ~1 km.
 *   precise - Edison may also ask for the exact fix (the R1 asks the owner).
 */

export type LocationSharing = "off" | "city" | "precise";
export type LocationSource = "gps" | "network" | "wifi" | "cell" | "home";
export type LocationPrecision = "city" | "precise";

export interface DeviceFix {
  lat: number;
  lon: number;
  accuracy_m?: number;
  provider?: string;
  age_s?: number;
}

export interface WifiHint {
  bssid: string;
  rssi?: number;
}

export interface CellHint {
  radio: "gsm" | "wcdma" | "lte";
  mcc: number;
  mnc: number;
  lac: number;
  cid: number;
  rssi?: number;
}

export interface DeviceLocationReport {
  fix?: DeviceFix | null;
  wifi?: WifiHint[];
  cells?: CellHint[];
}

export interface ResolvedLocation {
  lat: number;
  lon: number;
  accuracy_m: number;
  source: LocationSource;
  /** When the position was measured (not when it was resolved). */
  fixed_at: string;
  label?: string;
}

export interface LocationConfig {
  sharing: LocationSharing;
  home: { lat: number; lon: number; label?: string } | null;
  /** MLS-compatible POST endpoint, or null to never send Wi-Fi/cell hints out. */
  geolocateUrl: string | null;
  /** Nominatim-compatible reverse endpoint, or null to skip place names. */
  reverseUrl: string | null;
  userAgent: string;
}

export interface LocationView {
  precision: LocationPrecision;
  label: string | null;
  lat: number;
  lon: number;
  accuracy_m: number;
  source: LocationSource;
  age_s: number;
  fixed_at: string;
}

/** A device fix this recent is used as-is. */
export const FRESH_FIX_MAX_S = 10 * 60;
/** An older device fix still beats the home location up to this age. */
export const STALE_FIX_MAX_S = 24 * 60 * 60;
/** City-level views never claim to be better than this. */
const CITY_ACCURACY_FLOOR_M = 1_000;
/** Cached locations older than this trigger a background refresh. */
export const REFRESH_AFTER_MS = 10 * 60_000;
/** Never ask the device more often than this, even when lookups fail. */
export const MIN_ATTEMPT_GAP_MS = 2 * 60_000;
const LOOKUP_TIMEOUT_MS = 8_000;

const DEFAULT_GEOLOCATE_URL = "https://api.beacondb.net/v1/geolocate";
const DEFAULT_REVERSE_URL = "https://nominatim.openstreetmap.org/reverse";

function disabled(v: string | undefined): boolean {
  return /^(off|none|0|false|disabled)$/i.test((v ?? "").trim());
}

export function locationConfigFromEnv(env: NodeJS.ProcessEnv): LocationConfig {
  const rawSharing = (env.LOCATION_SHARING || "city").trim().toLowerCase();
  const sharing: LocationSharing = rawSharing === "off" || rawSharing === "precise" ? rawSharing : "city";
  const lat = Number(env.USER_HOME_LAT);
  const lon = Number(env.USER_HOME_LON);
  const home =
    env.USER_HOME_LAT && env.USER_HOME_LON && isValidLatLon(lat, lon)
      ? { lat, lon, label: env.USER_HOME_LABEL?.trim() || undefined }
      : null;
  return {
    sharing,
    home,
    geolocateUrl: disabled(env.LOCATION_GEOLOCATE_URL) ? null : env.LOCATION_GEOLOCATE_URL?.trim() || DEFAULT_GEOLOCATE_URL,
    reverseUrl: disabled(env.LOCATION_REVERSE_URL) ? null : env.LOCATION_REVERSE_URL?.trim() || DEFAULT_REVERSE_URL,
    userAgent: env.LOCATION_USER_AGENT?.trim() || "r1-gateway/0.1 (self-hosted personal assistant)",
  };
}

export function isValidLatLon(lat: number, lon: number): boolean {
  return Number.isFinite(lat) && Number.isFinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180 && !(lat === 0 && lon === 0);
}

const num = (v: unknown): number | undefined => (typeof v === "number" && Number.isFinite(v) ? v : undefined);

/** Validates the device's `r1.location` payload; anything malformed is dropped, not trusted. */
export function parseDeviceLocationReport(payload: unknown): DeviceLocationReport {
  const p = (payload && typeof payload === "object" ? payload : {}) as Record<string, unknown>;
  const out: DeviceLocationReport = {};

  const f = p.fix as Record<string, unknown> | null | undefined;
  if (f && typeof f === "object") {
    const lat = num(f.lat);
    const lon = num(f.lon);
    if (lat !== undefined && lon !== undefined && isValidLatLon(lat, lon)) {
      out.fix = {
        lat,
        lon,
        accuracy_m: num(f.accuracy_m),
        provider: typeof f.provider === "string" ? f.provider.slice(0, 16) : undefined,
        age_s: Math.max(0, num(f.age_s) ?? 0),
      };
    }
  }

  if (Array.isArray(p.wifi)) {
    out.wifi = p.wifi
      .map((w) => w as Record<string, unknown>)
      .filter((w) => typeof w?.bssid === "string" && /^([0-9a-f]{2}:){5}[0-9a-f]{2}$/i.test(w.bssid as string))
      .slice(0, 20)
      .map((w) => ({ bssid: (w.bssid as string).toLowerCase(), rssi: num(w.rssi) }));
  }

  if (Array.isArray(p.cells)) {
    out.cells = p.cells
      .map((c) => c as Record<string, unknown>)
      .filter(
        (c) =>
          (c?.radio === "gsm" || c?.radio === "wcdma" || c?.radio === "lte") &&
          [c.mcc, c.mnc, c.lac, c.cid].every((v) => num(v) !== undefined && (v as number) >= 0)
      )
      .slice(0, 8)
      .map((c) => ({
        radio: c.radio as CellHint["radio"],
        mcc: c.mcc as number,
        mnc: c.mnc as number,
        lac: c.lac as number,
        cid: c.cid as number,
        rssi: num(c.rssi),
      }));
  }
  return out;
}

const round = (v: number, places: number) => Math.round(v * 10 ** places) / 10 ** places;

export interface LocationServiceDeps {
  fetchFn?: typeof fetch;
  now?: () => number;
  /** Called once per outside request so it shows on the R1's Privacy page. */
  onEgress?: (provider: string, host: string, textChars: number) => void;
}

export class LocationService {
  private latest: ResolvedLocation | null = null;
  private lastAttemptMs = 0;
  private readonly labelCache = new Map<string, string | null>();
  private readonly fetchFn: typeof fetch;
  private readonly now: () => number;

  constructor(readonly config: LocationConfig, private readonly deps: LocationServiceDeps = {}) {
    this.fetchFn = deps.fetchFn ?? fetch;
    this.now = deps.now ?? Date.now;
  }

  get sharing(): LocationSharing {
    return this.config.sharing;
  }

  current(): ResolvedLocation | null {
    return this.latest;
  }

  /** True when a background device query is worth making now. */
  shouldRefresh(): boolean {
    if (this.config.sharing === "off") return false;
    const now = this.now();
    if (now - this.lastAttemptMs < MIN_ATTEMPT_GAP_MS) return false;
    if (!this.latest || this.latest.source === "home") return true;
    return now - Date.parse(this.latest.fixed_at) > REFRESH_AFTER_MS;
  }

  markAttempt(): void {
    this.lastAttemptMs = this.now();
  }

  /** Turns a device report into one location (see the order at the top of this file). */
  async resolve(report: DeviceLocationReport): Promise<ResolvedLocation | null> {
    if (this.config.sharing === "off") return null;
    const now = this.now();
    const fix = report.fix;
    const fixLoc = (f: DeviceFix): ResolvedLocation => ({
      lat: f.lat,
      lon: f.lon,
      accuracy_m: Math.round(f.accuracy_m ?? 50),
      source: f.provider === "network" ? "network" : "gps",
      fixed_at: new Date(now - (f.age_s ?? 0) * 1000).toISOString(),
    });

    let loc: ResolvedLocation | null = null;
    if (fix && (fix.age_s ?? 0) <= FRESH_FIX_MAX_S) {
      loc = fixLoc(fix);
    }
    if (!loc) {
      loc = await this.geolocate(report.wifi ?? [], report.cells ?? []);
    }
    if (!loc && fix && (fix.age_s ?? 0) <= STALE_FIX_MAX_S) {
      loc = fixLoc(fix);
    }
    if (!loc && this.latest && this.latest.source !== "home" && now - Date.parse(this.latest.fixed_at) <= STALE_FIX_MAX_S * 1000) {
      // Device had nothing new; keep what we last knew rather than jump home.
      return this.latest;
    }
    if (!loc && this.config.home) {
      const h = this.config.home;
      loc = { lat: h.lat, lon: h.lon, accuracy_m: CITY_ACCURACY_FLOOR_M, source: "home", fixed_at: new Date(now).toISOString(), label: h.label };
    }
    if (!loc) return null;

    if (!loc.label) {
      const label = await this.reverseGeocode(loc.lat, loc.lon);
      if (label) loc.label = label;
    }
    this.latest = loc;
    return loc;
  }

  /** What a caller is allowed to see, capped by LOCATION_SHARING. */
  view(loc: ResolvedLocation, want: LocationPrecision): LocationView {
    const precision: LocationPrecision = want === "precise" && this.config.sharing === "precise" ? "precise" : "city";
    const ageS = Math.max(0, Math.round((this.now() - Date.parse(loc.fixed_at)) / 1000));
    return {
      precision,
      label: loc.label ?? null,
      lat: precision === "precise" ? round(loc.lat, 6) : round(loc.lat, 2),
      lon: precision === "precise" ? round(loc.lon, 6) : round(loc.lon, 2),
      accuracy_m: precision === "precise" ? loc.accuracy_m : Math.max(loc.accuracy_m, CITY_ACCURACY_FLOOR_M),
      source: loc.source,
      age_s: ageS,
      fixed_at: loc.fixed_at,
    };
  }

  /**
   * A bracketed line to put in front of a message to Edison (Meta Muse), whose
   * system prompt we don't control. City level only, same as r1.location gives
   * him without asking. Empty when sharing is off or nothing is known.
   */
  museContextLine(): string {
    if (this.config.sharing === "off" || !this.latest) return "";
    const v = this.view(this.latest, "city");
    const place = v.label ? `${v.label} (about ${v.lat}, ${v.lon})` : `about ${v.lat}, ${v.lon}`;
    const how = v.source === "home" ? "the owner's home location; they may be elsewhere" : `${sourceName(v.source)}, ${formatAge(v.age_s)}`;
    return `[Rabbit R1 location, city level: ${place}, from ${how}. Call r1.location for a fresh reading.]`;
  }

  /** One line for an LLM system prompt; empty when sharing is off or nothing is known. */
  promptLine(): string {
    if (this.config.sharing === "off" || !this.latest) return "";
    const v = this.view(this.latest, "city");
    const place = v.label ? v.label : `near ${v.lat}, ${v.lon}`;
    const how =
      v.source === "home"
        ? "the user's configured home location; they may be elsewhere"
        : `from the R1's ${v.source === "gps" ? "GPS" : v.source === "network" ? "network location" : v.source === "wifi" ? "Wi-Fi scan" : "cell towers"}, ${formatAge(v.age_s)}`;
    return `User's approximate current location: ${place} (${how}). Use it for weather, local time, nearby places and directions unless the user names another place.`;
  }

  private async geolocate(wifi: WifiHint[], cells: CellHint[]): Promise<ResolvedLocation | null> {
    const url = this.config.geolocateUrl;
    // MLS-style services refuse a single access point (it could be a phone hotspot).
    const useWifi = wifi.length >= 2;
    if (!url || (!useWifi && cells.length === 0)) return null;
    const body = JSON.stringify({
      considerIp: false,
      ...(useWifi ? { wifiAccessPoints: wifi.map((w) => ({ macAddress: w.bssid, ...(w.rssi !== undefined ? { signalStrength: w.rssi } : {}) })) } : {}),
      ...(cells.length
        ? {
            cellTowers: cells.map((c) => ({
              radioType: c.radio,
              mobileCountryCode: c.mcc,
              mobileNetworkCode: c.mnc,
              locationAreaCode: c.lac,
              cellId: c.cid,
              ...(c.rssi !== undefined ? { signalStrength: c.rssi } : {}),
            })),
          }
        : {}),
    });
    try {
      this.deps.onEgress?.("Location lookup", hostOf(url), body.length);
      const res = await this.fetchFn(url, {
        method: "POST",
        headers: { "content-type": "application/json", "user-agent": this.config.userAgent },
        body,
        signal: AbortSignal.timeout(LOOKUP_TIMEOUT_MS),
      });
      if (!res.ok) return null;
      const j = (await res.json()) as { location?: { lat?: unknown; lng?: unknown }; accuracy?: unknown };
      const lat = num(j.location?.lat);
      const lon = num(j.location?.lng);
      if (lat === undefined || lon === undefined || !isValidLatLon(lat, lon)) return null;
      return {
        lat,
        lon,
        accuracy_m: Math.round(num(j.accuracy) ?? 500),
        source: useWifi ? "wifi" : "cell",
        fixed_at: new Date(this.now()).toISOString(),
      };
    } catch {
      return null;
    }
  }

  private async reverseGeocode(lat: number, lon: number): Promise<string | null> {
    const url = this.config.reverseUrl;
    if (!url) return null;
    // ~1 km grid: keeps Nominatim traffic tiny (their policy is 1 req/s max) and reveals no more than the label.
    const key = `${round(lat, 2)},${round(lon, 2)}`;
    if (this.labelCache.has(key)) return this.labelCache.get(key) ?? null;
    const q = new URL(url);
    q.searchParams.set("format", "jsonv2");
    q.searchParams.set("lat", String(round(lat, 2)));
    q.searchParams.set("lon", String(round(lon, 2)));
    q.searchParams.set("zoom", "10");
    q.searchParams.set("addressdetails", "1");
    try {
      this.deps.onEgress?.("Location lookup", q.hostname, key.length);
      const res = await this.fetchFn(q, {
        headers: { "user-agent": this.config.userAgent, accept: "application/json" },
        signal: AbortSignal.timeout(LOOKUP_TIMEOUT_MS),
      });
      if (!res.ok) return null; // not cached: a transient failure shouldn't stick
      const j = (await res.json()) as { address?: Record<string, string> };
      const label = formatPlace(j.address ?? {});
      this.labelCache.set(key, label);
      if (this.labelCache.size > 200) this.labelCache.delete(this.labelCache.keys().next().value as string);
      return label;
    } catch {
      return null;
    }
  }
}

/** "Austin, Texas" in the US, "Lyon, France" elsewhere. */
export function formatPlace(a: Record<string, string>): string | null {
  const locality = a.city || a.town || a.village || a.hamlet || a.municipality || a.suburb || a.county;
  const region = (a.country_code || "").toLowerCase() === "us" ? a.state : a.country;
  const parts = [locality, region].filter((s): s is string => Boolean(s && s.trim()));
  return parts.length ? parts.join(", ") : null;
}

/**
 * True when a question probably needs to know where the user is. Only these
 * questions carry the location to Edison, so ordinary chat doesn't send it to Meta.
 */
export function asksAboutLocation(text: string): boolean {
  return /\b(where|locat\w*|whereabouts|find (me|us)|weather|forecast|temperature|rain(ing)?|snow(ing)?|nearby|near (me|here)|around here|close by|closest|nearest|local|directions?|how far|distance|address|city|town|neighbou?rhood|zip|time zone|sunset|sunrise|open now|gps)\b/i.test(text);
}

function sourceName(source: LocationSource): string {
  return source === "gps" ? "the R1's GPS" : source === "network" ? "the R1's network location" : source === "wifi" ? "the R1's Wi-Fi scan" : "the R1's cell towers";
}

function formatAge(ageS: number): string {
  if (ageS < 90) return "just now";
  if (ageS < 90 * 60) return `${Math.round(ageS / 60)} min ago`;
  return `${Math.round(ageS / 3600)} h ago`;
}

function hostOf(url: string): string {
  try {
    return new URL(url).hostname;
  } catch {
    return "unknown";
  }
}
