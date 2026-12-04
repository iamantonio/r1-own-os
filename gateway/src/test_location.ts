import assert from "node:assert/strict";
import {
  LocationService,
  MIN_ATTEMPT_GAP_MS,
  REFRESH_AFTER_MS,
  asksAboutLocation,
  formatPlace,
  locationConfigFromEnv,
  parseDeviceLocationReport,
  type LocationConfig,
} from "./location.js";

const T0 = Date.parse("2026-12-04T15:00:00Z");

interface Call {
  url: string;
  method: string;
  body?: unknown;
}

function fakeFetch(calls: Call[], opts: { geo?: unknown; geoStatus?: number; reverse?: unknown; reverseStatus?: number } = {}) {
  return (async (input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    calls.push({ url, method, body: init?.body ? JSON.parse(String(init.body)) : undefined });
    const isGeo = method === "POST";
    const status = isGeo ? (opts.geoStatus ?? 200) : (opts.reverseStatus ?? 200);
    const payload = isGeo
      ? (opts.geo ?? { location: { lat: 30.2672, lng: -97.7431 }, accuracy: 40 })
      : (opts.reverse ?? { address: { city: "Austin", state: "Texas", country: "United States", country_code: "us" } });
    return new Response(JSON.stringify(payload), { status });
  }) as typeof fetch;
}

const baseConfig = (over: Partial<LocationConfig> = {}): LocationConfig => ({
  ...locationConfigFromEnv({}),
  ...over,
});

const WIFI = [
  { bssid: "aa:bb:cc:dd:ee:01", rssi: -50 },
  { bssid: "aa:bb:cc:dd:ee:02", rssi: -70 },
];

// --- env parsing ---
{
  const c = locationConfigFromEnv({});
  assert.equal(c.sharing, "city", "city-level is the default");
  assert.equal(c.home, null);
  assert.match(c.geolocateUrl ?? "", /beacondb/);
  assert.match(c.reverseUrl ?? "", /nominatim/);
  const d = locationConfigFromEnv({
    LOCATION_SHARING: "precise",
    USER_HOME_LAT: "41.88",
    USER_HOME_LON: "-87.63",
    USER_HOME_LABEL: "Chicago, Illinois",
    LOCATION_GEOLOCATE_URL: "off",
    LOCATION_REVERSE_URL: "none",
  });
  assert.equal(d.sharing, "precise");
  assert.deepEqual(d.home, { lat: 41.88, lon: -87.63, label: "Chicago, Illinois" });
  assert.equal(d.geolocateUrl, null);
  assert.equal(d.reverseUrl, null);
  assert.equal(locationConfigFromEnv({ LOCATION_SHARING: "bogus" }).sharing, "city", "unknown values fall back to city");
  assert.equal(locationConfigFromEnv({ USER_HOME_LAT: "999", USER_HOME_LON: "0" }).home, null, "invalid home ignored");
}

// --- device payload validation ---
{
  const r = parseDeviceLocationReport({
    fix: { lat: 30.1, lon: -97.1, accuracy_m: 12, provider: "gps", age_s: 5 },
    wifi: [{ bssid: "AA:BB:CC:DD:EE:FF", rssi: -40 }, { bssid: "not-a-mac" }, { ssid: "x" }],
    cells: [
      { radio: "lte", mcc: 310, mnc: 260, lac: 1234, cid: 5678, rssi: -90 },
      { radio: "nr", mcc: 310, mnc: 260, lac: 1, cid: 2 },
      { radio: "lte", mcc: 310, mnc: 260, lac: -1, cid: 2 },
    ],
  });
  assert.equal(r.fix?.lat, 30.1);
  assert.deepEqual(r.wifi, [{ bssid: "aa:bb:cc:dd:ee:ff", rssi: -40 }], "bad BSSIDs dropped, MACs lowercased");
  assert.equal(r.cells?.length, 1, "unsupported radios and invalid ids dropped");
  assert.equal(parseDeviceLocationReport({ fix: { lat: 0, lon: 0 } }).fix, undefined, "null island rejected");
  assert.deepEqual(parseDeviceLocationReport(null), {});
  assert.deepEqual(parseDeviceLocationReport("junk"), {});
}

// --- place labels ---
assert.equal(formatPlace({ city: "Austin", state: "Texas", country: "United States", country_code: "us" }), "Austin, Texas");
assert.equal(formatPlace({ town: "Annecy", state: "Auvergne-Rhône-Alpes", country: "France", country_code: "fr" }), "Annecy, France");
assert.equal(formatPlace({}), null);

// --- 1. fresh GPS fix wins; no geolocation lookup, one reverse lookup ---
{
  const calls: Call[] = [];
  const egress: string[] = [];
  const svc = new LocationService(baseConfig(), {
    fetchFn: fakeFetch(calls),
    now: () => T0,
    onEgress: (p, host) => egress.push(`${p}@${host}`),
  });
  const loc = await svc.resolve({ fix: { lat: 30.26721, lon: -97.74306, accuracy_m: 8, provider: "gps", age_s: 30 }, wifi: WIFI });
  assert.equal(loc?.source, "gps");
  assert.equal(loc?.label, "Austin, Texas");
  assert.equal(calls.length, 1, "only the reverse geocode left the gateway");
  assert.equal(calls[0].method, "GET");
  assert.match(calls[0].url, /lat=30\.27&lon=-97\.74/, "reverse geocoder only ever sees ~1 km coordinates");
  assert.deepEqual(egress, ["Location lookup@nominatim.openstreetmap.org"], "outside lookups are counted");

  // Same ~1 km cell: label comes from cache, no second request.
  await svc.resolve({ fix: { lat: 30.2673, lon: -97.7432, accuracy_m: 8, provider: "gps", age_s: 0 } });
  assert.equal(calls.length, 1, "reverse geocode cached per ~1 km cell");

  // City view rounds and floors accuracy; precise is capped by LOCATION_SHARING=city.
  const city = svc.view(svc.current()!, "city");
  assert.deepEqual([city.lat, city.lon, city.accuracy_m, city.precision], [30.27, -97.74, 1000, "city"]);
  const capped = svc.view(svc.current()!, "precise");
  assert.equal(capped.precision, "city", "precise requests downgrade when sharing=city");
  assert.match(svc.promptLine(), /Austin, Texas \(from the R1's GPS, just now\)/);
}

// --- 2. no fix: Wi-Fi hints resolved via geolocation service ---
{
  const calls: Call[] = [];
  const svc = new LocationService(baseConfig({ sharing: "precise" }), { fetchFn: fakeFetch(calls), now: () => T0 });
  const loc = await svc.resolve({
    fix: null,
    wifi: WIFI,
    cells: [{ radio: "lte", mcc: 310, mnc: 260, lac: 1, cid: 2 }],
  });
  assert.equal(loc?.source, "wifi");
  assert.equal(loc?.accuracy_m, 40);
  const post = calls.find((c) => c.method === "POST")!;
  const body = post.body as Record<string, unknown>;
  assert.equal(body.considerIp, false, "never geolocate the gateway's own IP");
  assert.equal((body.wifiAccessPoints as unknown[]).length, 2);
  assert.equal((body.cellTowers as unknown[]).length, 1);
  const precise = svc.view(loc!, "precise");
  assert.equal(precise.precision, "precise");
  assert.equal(precise.lat, 30.2672);
}

// --- 3. a single AP is not sent (could be a hotspot); cells alone are ---
{
  const calls: Call[] = [];
  const svc = new LocationService(baseConfig({ reverseUrl: null }), { fetchFn: fakeFetch(calls), now: () => T0 });
  assert.equal(await svc.resolve({ wifi: [WIFI[0]] }), null, "one AP, no cells, no home: unknown");
  assert.equal(calls.length, 0);
  const loc = await svc.resolve({ wifi: [WIFI[0]], cells: [{ radio: "gsm", mcc: 1, mnc: 1, lac: 1, cid: 1 }] });
  assert.equal(loc?.source, "cell");
  assert.equal((calls[0].body as Record<string, unknown>).wifiAccessPoints, undefined);
}

// --- 4. lookup fails: stale fix, then home ---
{
  const calls: Call[] = [];
  const svc = new LocationService(baseConfig({ home: { lat: 41.88, lon: -87.63, label: "Home" } }), {
    fetchFn: fakeFetch(calls, { geoStatus: 404 }),
    now: () => T0,
  });
  const stale = await svc.resolve({ fix: { lat: 30.1, lon: -97.1, age_s: 3 * 3600 }, wifi: WIFI });
  assert.equal(stale?.source, "gps", "a 3 h old fix beats home when the lookup fails");
  assert.equal(stale?.fixed_at, new Date(T0 - 3 * 3600 * 1000).toISOString(), "fixed_at reflects when it was measured");

  const fresh = new LocationService(baseConfig({ home: { lat: 41.88, lon: -87.63, label: "Home" }, reverseUrl: null }), {
    fetchFn: fakeFetch([], { geoStatus: 500 }),
    now: () => T0,
  });
  const home = await fresh.resolve({});
  assert.equal(home?.source, "home");
  assert.equal(home?.label, "Home", "configured label used, no reverse lookup");
  assert.match(fresh.promptLine(), /configured home location; they may be elsewhere/);
}

// --- 5. device has nothing new: keep the last real location instead of jumping home ---
{
  let now = T0;
  const svc = new LocationService(baseConfig({ home: { lat: 41.88, lon: -87.63 }, reverseUrl: null }), {
    fetchFn: fakeFetch([]),
    now: () => now,
  });
  await svc.resolve({ fix: { lat: 30.1, lon: -97.1, age_s: 0 } });
  now += 60 * 60_000;
  const kept = await svc.resolve({});
  assert.equal(kept?.source, "gps");
  assert.equal(kept?.lat, 30.1);
}

// --- 6. sharing=off: nothing is resolved, nothing leaves, no prompt line ---
{
  const calls: Call[] = [];
  const svc = new LocationService(baseConfig({ sharing: "off", home: { lat: 41.88, lon: -87.63 } }), { fetchFn: fakeFetch(calls), now: () => T0 });
  assert.equal(await svc.resolve({ fix: { lat: 30.1, lon: -97.1 }, wifi: WIFI }), null);
  assert.equal(svc.shouldRefresh(), false);
  assert.equal(svc.promptLine(), "");
  assert.equal(calls.length, 0);
}

// --- 7. refresh pacing ---
{
  let now = T0;
  const svc = new LocationService(baseConfig({ reverseUrl: null }), { fetchFn: fakeFetch([]), now: () => now });
  assert.equal(svc.shouldRefresh(), true, "nothing known yet");
  svc.markAttempt();
  assert.equal(svc.shouldRefresh(), false, "attempts are rate limited");
  now += MIN_ATTEMPT_GAP_MS + 1;
  await svc.resolve({ fix: { lat: 30.1, lon: -97.1, age_s: 0 } });
  svc.markAttempt();
  now += MIN_ATTEMPT_GAP_MS + 1;
  assert.equal(svc.shouldRefresh(), false, "a recent fix needs no refresh");
  now += REFRESH_AFTER_MS;
  assert.equal(svc.shouldRefresh(), true, "an old fix does");
}

// --- 8. reverse geocode failure is not cached ---
{
  const calls: Call[] = [];
  const svc = new LocationService(baseConfig(), { fetchFn: fakeFetch(calls, { reverseStatus: 503 }), now: () => T0 });
  const loc = await svc.resolve({ fix: { lat: 30.1, lon: -97.1, age_s: 0 } });
  assert.equal(loc?.label, undefined);
  await svc.resolve({ fix: { lat: 30.1, lon: -97.1, age_s: 0 } });
  assert.equal(calls.length, 2, "retries the label after a transient failure");
  assert.match(svc.promptLine(), /near 30\.1, -97\.1/);
}

// --- 9. Edison gets the location only for location questions, city level ---
{
  for (const q of ["Do you know the location of the device?", "Where am I?", "what's the weather like", "any coffee nearby", "Where is the R1 right now?", "Can you locate us now?", "Can you locate the R1 device?"]) {
    assert.ok(asksAboutLocation(q), `location question: ${q}`);
  }
  for (const q of ["tell me a joke", "set a timer for five minutes", "who won the game last night"]) {
    assert.ok(!asksAboutLocation(q), `not a location question: ${q}`);
  }
  const svc = new LocationService(baseConfig(), { fetchFn: fakeFetch([]), now: () => T0 });
  assert.equal(svc.museContextLine(), "", "nothing known yet");
  await svc.resolve({ fix: { lat: 30.267153, lon: -97.743057, accuracy_m: 8, age_s: 30 } });
  const line = svc.museContextLine();
  assert.match(line, /^\[Rabbit R1 location, city level: .*about 30\.27, -97\.74\), from the R1's GPS, just now\. Call r1\.location/);
  assert.ok(!line.includes("30.267"), "never the exact fix");
  const off = new LocationService({ ...baseConfig(), sharing: "off" }, { fetchFn: fakeFetch([]), now: () => T0 });
  await off.resolve({ fix: { lat: 30.2, lon: -97.7, age_s: 0 } });
  assert.equal(off.museContextLine(), "", "sharing off sends nothing");
}

console.log("LOCATION TEST PASSED");
