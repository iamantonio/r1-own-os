package com.av.r1.home;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * On-device countdown timer & reminder manager persisted in SharedPreferences.
 * Ticks every second on the main looper and notifies HomeActivity when a timer fires.
 */
public final class TimerManager {
    private static final String PREFS = "r1_timers";
    private static final String KEY_ITEMS = "items";

    public static final class TimerItem {
        public final String id;
        public final String label;
        public final long fireAtMs;

        public TimerItem(String id, String label, long fireAtMs) {
            this.id = id;
            this.label = label;
            this.fireAtMs = fireAtMs;
        }

        public long remainingMs() {
            return Math.max(0L, fireAtMs - System.currentTimeMillis());
        }

        public String formatRemaining() {
            long totalSec = (remainingMs() + 999L) / 1000L;
            long h = totalSec / 3600L;
            long m = (totalSec % 3600L) / 60L;
            long s = totalSec % 60L;
            if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
            return String.format(Locale.US, "%02d:%02d", m, s);
        }
    }

    public interface Listener {
        void onTimersTick(List<TimerItem> active);
        void onTimerFired(TimerItem item);
    }

    private final SharedPreferences prefs;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<TimerItem> timers = new ArrayList<>();
    private boolean running = false;

    private final Runnable tickRunnable = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = System.currentTimeMillis();
            List<TimerItem> fired = new ArrayList<>();
            boolean changed = false;
            Iterator<TimerItem> it = timers.iterator();
            while (it.hasNext()) {
                TimerItem t = it.next();
                if (now >= t.fireAtMs) {
                    fired.add(t);
                    it.remove();
                    changed = true;
                }
            }
            if (changed) save();
            for (TimerItem f : fired) {
                listener.onTimerFired(f);
            }
            listener.onTimersTick(new ArrayList<>(timers));
            if (!timers.isEmpty()) {
                ui.postDelayed(this, 1000L);
            } else {
                running = false;
            }
        }
    };

    public TimerManager(Context ctx, Listener listener) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.listener = listener;
        load();
        if (!timers.isEmpty()) startTicking();
    }

    public List<TimerItem> getActive() {
        return new ArrayList<>(timers);
    }

    public TimerItem getSoonest() {
        TimerItem best = null;
        for (TimerItem t : timers) {
            if (best == null || t.fireAtMs < best.fireAtMs) best = t;
        }
        return best;
    }

    public void addTimer(String id, String label, long fireAtMs) {
        if (id == null || id.isEmpty()) id = "tmr_" + System.currentTimeMillis();
        if (label == null || label.trim().isEmpty()) label = "Timer";
        cancel(id);
        timers.add(new TimerItem(id, label.trim(), fireAtMs));
        save();
        startTicking();
        listener.onTimersTick(new ArrayList<>(timers));
    }

    public void cancel(String id) {
        if (id == null || id.isEmpty()) {
            timers.clear();
        } else {
            for (int i = timers.size() - 1; i >= 0; i--) {
                if (id.equals(timers.get(i).id)) timers.remove(i);
            }
        }
        save();
        listener.onTimersTick(new ArrayList<>(timers));
    }

    public void stop() {
        running = false;
        ui.removeCallbacks(tickRunnable);
    }

    private void startTicking() {
        if (running) return;
        running = true;
        ui.removeCallbacks(tickRunnable);
        ui.post(tickRunnable);
    }

    private void load() {
        timers.clear();
        long now = System.currentTimeMillis();
        try {
            JSONArray arr = new JSONArray(prefs.getString(KEY_ITEMS, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                long fireAt = o.optLong("fireAtMs", 0L);
                if (fireAt > now - 30_000L) {
                    timers.add(new TimerItem(o.optString("id", ""), o.optString("label", "Timer"), fireAt));
                }
            }
        } catch (Exception ignored) { }
    }

    private void save() {
        try {
            JSONArray arr = new JSONArray();
            for (TimerItem t : timers) {
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("label", t.label);
                o.put("fireAtMs", t.fireAtMs);
                arr.put(o);
            }
            prefs.edit().putString(KEY_ITEMS, arr.toString()).apply();
        } catch (Exception ignored) { }
    }
}
