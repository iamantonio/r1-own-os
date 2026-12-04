package com.av.r1.home;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Answers the gateway's {@code r1.location} skill: a GPS fix if one arrives in
 * time, plus the Wi-Fi access points and cell towers in view, so the gateway
 * can resolve a position when GPS can't (indoors, cold start).
 *
 * There is no Play services here, so no fused or network provider; GPS comes
 * from the MediaTek GNSS HAL through {@link LocationManager#GPS_PROVIDER}.
 * Nothing is collected until the gateway asks, and the radio is not kept on
 * between requests.
 */
final class LocationTracker {
    private static final String TAG = "R1Location";
    /** A last-known fix this recent and accurate is good enough; skip powering GPS. */
    private static final long GOOD_ENOUGH_AGE_MS = 2 * 60_000L;
    private static final float GOOD_ENOUGH_ACCURACY_M = 100f;
    private static final int MAX_WIFI = 15;
    private static final int MAX_CELLS = 6;

    interface Callback { void onReport(JSONObject report); }

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());

    LocationTracker(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Collects a report and calls back once on the main thread, within about {@code fixTimeoutMs}. */
    void collect(long fixTimeoutMs, Callback cb) {
        final long timeout = Math.max(2_000L, Math.min(fixTimeoutMs, 45_000L));
        if (!hasPermission()) {
            JSONObject out = new JSONObject();
            try { out.put("error", "location_permission_missing"); } catch (Exception ignored) { }
            cb.onReport(out);
            return;
        }
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        try {
            // Refreshes the cache for the report below and the next one; Android throttles this itself.
            if (wm != null) wm.startScan();
        } catch (Exception ignored) { }

        final LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        final Location lastKnown = bestLastKnown(lm);
        final AtomicBoolean done = new AtomicBoolean(false);

        if (lastKnown != null && ageMs(lastKnown) <= GOOD_ENOUGH_AGE_MS
                && lastKnown.hasAccuracy() && lastKnown.getAccuracy() <= GOOD_ENOUGH_ACCURACY_M) {
            finish(done, lastKnown, cb);
            return;
        }
        boolean gpsOn = false;
        try { gpsOn = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) { }
        if (!gpsOn) {
            Log.w(TAG, "GPS provider disabled; reporting last fix and radio hints only");
            finish(done, lastKnown, cb);
            return;
        }

        final CancellationSignal cancel = new CancellationSignal();
        ui.postDelayed(() -> {
            if (done.get()) return;
            cancel.cancel();
            finish(done, lastKnown, cb);
        }, timeout);
        try {
            lm.getCurrentLocation(LocationManager.GPS_PROVIDER, cancel, ctx.getMainExecutor(), loc -> {
                Location best = loc != null ? loc : lastKnown;
                finish(done, best, cb);
            });
        } catch (Exception e) {
            Log.w(TAG, "getCurrentLocation failed: " + e);
            finish(done, lastKnown, cb);
        }
    }

    private void finish(AtomicBoolean done, Location fix, Callback cb) {
        if (!done.compareAndSet(false, true)) return;
        JSONObject out = new JSONObject();
        try {
            if (fix != null) {
                JSONObject f = new JSONObject();
                f.put("lat", fix.getLatitude());
                f.put("lon", fix.getLongitude());
                if (fix.hasAccuracy()) f.put("accuracy_m", Math.round(fix.getAccuracy()));
                f.put("provider", fix.getProvider() != null ? fix.getProvider() : "gps");
                f.put("age_s", ageMs(fix) / 1000L);
                out.put("fix", f);
            } else {
                out.put("fix", JSONObject.NULL);
            }
            out.put("wifi", wifiHints());
            out.put("cells", cellHints());
        } catch (Exception e) {
            Log.w(TAG, "report build failed: " + e);
        }
        cb.onReport(out);
    }

    private Location bestLastKnown(LocationManager lm) {
        if (lm == null) return null;
        Location best = null;
        for (String p : new String[] { LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER,
                LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER }) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || ageMs(l) < ageMs(best))) best = l;
            } catch (Exception ignored) { }
        }
        return best;
    }

    private static long ageMs(Location l) {
        long nanos = SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos();
        return Math.max(0L, nanos / 1_000_000L);
    }

    private JSONArray wifiHints() {
        JSONArray arr = new JSONArray();
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return arr;
            List<ScanResult> results = new ArrayList<>(wm.getScanResults());
            Collections.sort(results, (a, b) -> Integer.compare(b.level, a.level));
            for (ScanResult r : results) {
                if (arr.length() >= MAX_WIFI) break;
                String ssid = r.SSID != null ? r.SSID : "";
                // Owners opt their AP out of location databases with these suffixes; respect that.
                if (ssid.endsWith("_nomap") || ssid.contains("_optout")) continue;
                if (r.BSSID == null || r.BSSID.isEmpty()) continue;
                JSONObject w = new JSONObject();
                w.put("bssid", r.BSSID);
                w.put("rssi", r.level);
                arr.put(w);
            }
        } catch (Exception e) {
            Log.w(TAG, "wifi hints failed: " + e);
        }
        return arr;
    }

    private JSONArray cellHints() {
        JSONArray arr = new JSONArray();
        try {
            TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return arr;
            List<CellInfo> cells = tm.getAllCellInfo();
            if (cells == null) return arr;
            for (CellInfo ci : cells) {
                if (arr.length() >= MAX_CELLS) break;
                JSONObject c = null;
                if (ci instanceof CellInfoLte) {
                    CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                    c = cell("lte", id.getMccString(), id.getMncString(), id.getTac(), id.getCi(),
                            ((CellInfoLte) ci).getCellSignalStrength().getDbm());
                } else if (ci instanceof CellInfoWcdma) {
                    CellIdentityWcdma id = ((CellInfoWcdma) ci).getCellIdentity();
                    c = cell("wcdma", id.getMccString(), id.getMncString(), id.getLac(), id.getCid(),
                            ((CellInfoWcdma) ci).getCellSignalStrength().getDbm());
                } else if (ci instanceof CellInfoGsm) {
                    CellIdentityGsm id = ((CellInfoGsm) ci).getCellIdentity();
                    c = cell("gsm", id.getMccString(), id.getMncString(), id.getLac(), id.getCid(),
                            ((CellInfoGsm) ci).getCellSignalStrength().getDbm());
                }
                if (c != null) arr.put(c);
            }
        } catch (Exception e) {
            Log.w(TAG, "cell hints failed: " + e);
        }
        return arr;
    }

    /** Neighbour cells often lack MCC/MNC or ids (reported as MAX_VALUE); those can't be looked up. */
    private static JSONObject cell(String radio, String mcc, String mnc, int lac, long cid, int dbm) throws Exception {
        if (mcc == null || mnc == null || lac <= 0 || lac == Integer.MAX_VALUE
                || cid <= 0 || cid == Integer.MAX_VALUE || cid == Long.MAX_VALUE) {
            return null;
        }
        JSONObject c = new JSONObject();
        c.put("radio", radio);
        c.put("mcc", Integer.parseInt(mcc));
        c.put("mnc", Integer.parseInt(mnc));
        c.put("lac", lac);
        c.put("cid", cid);
        if (dbm != Integer.MAX_VALUE && dbm < 0) c.put("rssi", dbm);
        return c;
    }
}
