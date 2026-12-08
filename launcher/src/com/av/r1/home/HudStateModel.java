package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable snapshot of the gateway's Living Ambient HUD state ({@code hud_state}).
 * Pure Java (no Android framework dependencies) so it can be unit-tested on the host JVM.
 */
public final class HudStateModel {

    public static final class HudTask {
        public final String id;
        public final String title;
        public final String dueLabel;
        public final String project;
        public final int priority;
        public final boolean done;

        public HudTask(String id, String title, String dueLabel, String project, int priority, boolean done) {
            this.id = id;
            this.title = title;
            this.dueLabel = dueLabel;
            this.project = project;
            this.priority = priority;
            this.done = done;
        }
    }

    public static final class HudHabit {
        public final String id;
        public final String name;
        public final boolean doneToday;
        public final int streak;

        public HudHabit(String id, String name, boolean doneToday, int streak) {
            this.id = id;
            this.name = name;
            this.doneToday = doneToday;
            this.streak = streak;
        }
    }

    public static final class HudTimer {
        public final String id;
        public final String label;
        public final long fireAtMs;
        public final int durationSec;

        public HudTimer(String id, String label, long fireAtMs, int durationSec) {
            this.id = id;
            this.label = label;
            this.fireAtMs = fireAtMs;
            this.durationSec = durationSec;
        }
    }

    public static final class HudFocus {
        public final String id;
        public final String label;
        public final long endsAtMs;
        public final int durationSec;

        public HudFocus(String id, String label, long endsAtMs, int durationSec) {
            this.id = id;
            this.label = label;
            this.endsAtMs = endsAtMs;
            this.durationSec = durationSec;
        }
    }

    public static final class HudInsight {
        public final String id;
        public final String kind;
        public final String title;
        public final String body;
        public final String emotion;

        public HudInsight(String id, String kind, String title, String body, String emotion) {
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.body = body;
            this.emotion = emotion;
        }
    }

    public final boolean loaded;
    public final String updatedAt;
    public final String greeting;
    public final String headline;
    public final String briefingSummary;
    public final HudInsight insight;
    public final List<HudTask> tasks;
    public final int openTaskCount;
    public final List<HudHabit> habits;
    public final int habitsDoneToday;
    public final HudFocus focus;
    public final List<HudTimer> timers;
    public final int pendingApprovals;
    public final int runningAgents;
    public final int memoryCount;
    public final int vaultNoteCount;

    private static final HudStateModel EMPTY = new HudStateModel(
            false, "", "", "", "", null,
            Collections.emptyList(), 0,
            Collections.emptyList(), 0,
            null, Collections.emptyList(),
            0, 0, 0, 0
    );

    public HudStateModel(
            boolean loaded,
            String updatedAt,
            String greeting,
            String headline,
            String briefingSummary,
            HudInsight insight,
            List<HudTask> tasks,
            int openTaskCount,
            List<HudHabit> habits,
            int habitsDoneToday,
            HudFocus focus,
            List<HudTimer> timers,
            int pendingApprovals,
            int runningAgents,
            int memoryCount,
            int vaultNoteCount
    ) {
        this.loaded = loaded;
        this.updatedAt = updatedAt;
        this.greeting = greeting;
        this.headline = headline;
        this.briefingSummary = briefingSummary;
        this.insight = insight;
        this.tasks = tasks;
        this.openTaskCount = openTaskCount;
        this.habits = habits;
        this.habitsDoneToday = habitsDoneToday;
        this.focus = focus;
        this.timers = timers;
        this.pendingApprovals = pendingApprovals;
        this.runningAgents = runningAgents;
        this.memoryCount = memoryCount;
        this.vaultNoteCount = vaultNoteCount;
    }

    public static HudStateModel empty() {
        return EMPTY;
    }

    public static HudStateModel fromJson(JSONObject obj) {
        if (obj == null) return EMPTY;

        String updatedAt = safeStr(obj, "updated_at", "");
        String greeting = safeStr(obj, "greeting", "");
        String headline = safeStr(obj, "headline", "");
        String briefingSummary = safeStr(obj, "briefing_summary", "");

        HudInsight insight = null;
        JSONObject insObj = obj.optJSONObject("insight");
        if (insObj != null) {
            String title = safeStr(insObj, "title", "");
            String body = safeStr(insObj, "body", "");
            if (!title.isEmpty() || !body.isEmpty()) {
                insight = new HudInsight(
                        safeStr(insObj, "id", ""),
                        safeStr(insObj, "kind", "nudge"),
                        title,
                        body,
                        safeStr(insObj, "emotion", "neutral")
                );
            }
        }

        List<HudTask> tasks = new ArrayList<>();
        int computedOpenTasks = 0;
        JSONArray tasksArr = obj.optJSONArray("tasks");
        if (tasksArr != null) {
            for (int i = 0; i < tasksArr.length(); i++) {
                JSONObject t = tasksArr.optJSONObject(i);
                if (t == null) continue;
                String id = safeStr(t, "id", "");
                String title = safeStr(t, "title", "");
                if (title.isEmpty()) continue;
                int prio = t.optInt("priority", 2);
                if (prio < 1 || prio > 3) prio = 2;
                boolean done = t.optBoolean("done", false);
                if (!done) computedOpenTasks++;
                tasks.add(new HudTask(
                        id,
                        title,
                        safeStr(t, "due_label", ""),
                        safeStr(t, "project", ""),
                        prio,
                        done
                ));
            }
        }
        int openTaskCount = obj.has("open_task_count")
                ? Math.max(0, obj.optInt("open_task_count", computedOpenTasks))
                : computedOpenTasks;

        List<HudHabit> habits = new ArrayList<>();
        int computedHabitsDone = 0;
        JSONArray habitsArr = obj.optJSONArray("habits");
        if (habitsArr != null) {
            for (int i = 0; i < habitsArr.length(); i++) {
                JSONObject h = habitsArr.optJSONObject(i);
                if (h == null) continue;
                String id = safeStr(h, "id", "");
                String name = safeStr(h, "name", "");
                if (name.isEmpty()) continue;
                boolean doneToday = h.optBoolean("done_today", false);
                if (doneToday) computedHabitsDone++;
                int streak = Math.max(0, h.optInt("streak", 0));
                habits.add(new HudHabit(id, name, doneToday, streak));
            }
        }
        int habitsDoneToday = obj.has("habits_done_today")
                ? Math.max(0, obj.optInt("habits_done_today", computedHabitsDone))
                : computedHabitsDone;

        HudFocus focus = null;
        JSONObject focusObj = obj.optJSONObject("focus");
        if (focusObj != null) {
            long endsAtMs = focusObj.optLong("ends_at_ms", 0L);
            if (endsAtMs > 0L) {
                focus = new HudFocus(
                        safeStr(focusObj, "id", ""),
                        safeStr(focusObj, "label", "Focus"),
                        endsAtMs,
                        Math.max(0, focusObj.optInt("duration_sec", 0))
                );
            }
        }

        List<HudTimer> timers = new ArrayList<>();
        JSONArray timersArr = obj.optJSONArray("timers");
        if (timersArr != null) {
            for (int i = 0; i < timersArr.length(); i++) {
                JSONObject tm = timersArr.optJSONObject(i);
                if (tm == null) continue;
                long fireAtMs = tm.optLong("fire_at_ms", 0L);
                if (fireAtMs <= 0L) continue;
                timers.add(new HudTimer(
                        safeStr(tm, "id", ""),
                        safeStr(tm, "label", "Timer"),
                        fireAtMs,
                        Math.max(0, tm.optInt("duration_sec", 0))
                ));
            }
        }

        int pendingApprovals = Math.max(0, obj.optInt("pending_approvals", 0));
        int runningAgents = Math.max(0, obj.optInt("running_agents", 0));
        int memoryCount = Math.max(0, obj.optInt("memory_count", 0));
        int vaultNoteCount = Math.max(0, obj.optInt("vault_note_count", 0));

        return new HudStateModel(
                true,
                updatedAt,
                greeting,
                headline,
                briefingSummary,
                insight,
                Collections.unmodifiableList(tasks),
                openTaskCount,
                Collections.unmodifiableList(habits),
                habitsDoneToday,
                focus,
                Collections.unmodifiableList(timers),
                pendingApprovals,
                runningAgents,
                memoryCount,
                vaultNoteCount
        );
    }

    /** Returns the first non-completed task, or null if all are done / list is empty. */
    public HudTask firstOpenTask() {
        for (HudTask t : tasks) {
            if (!t.done) return t;
        }
        return null;
    }

    /** Returns true if a focus session exists and has not yet expired relative to {@code nowMs}. */
    public boolean isFocusActive(long nowMs) {
        return focus != null && focus.endsAtMs > nowMs;
    }

    /** Returns the soonest unexpired server-tracked timer, or null. */
    public HudTimer nextActiveTimer(long nowMs) {
        HudTimer best = null;
        for (HudTimer t : timers) {
            if (t.fireAtMs > nowMs && (best == null || t.fireAtMs < best.fireAtMs)) {
                best = t;
            }
        }
        return best;
    }

    private static String safeStr(JSONObject o, String key, String def) {
        if (o == null || o.isNull(key)) return def;
        String v = o.optString(key, def);
        if (v == null || "null".equals(v)) return def;
        return v.trim();
    }
}
