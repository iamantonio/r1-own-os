package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Unit tests for HudStateModel JSON parsing, defensive null/missing handling, and helpers.
 */
public final class HudStateModelTest {
    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError(label + ": expected true");
    }

    public static void main(String[] args) {
        // 1. Empty factory and null JSON safety
        HudStateModel empty = HudStateModel.empty();
        assertEq("empty.loaded", false, empty.loaded);
        assertEq("empty.tasks", 0, empty.tasks.size());
        assertEq("empty.habits", 0, empty.habits.size());
        assertEq("empty.timers", 0, empty.timers.size());
        assertEq("empty.focus", null, empty.focus);
        assertEq("empty.insight", null, empty.insight);
        assertEq("empty.firstOpenTask", null, empty.firstOpenTask());

        HudStateModel fromNull = HudStateModel.fromJson(null);
        assertEq("fromNull.loaded", false, fromNull.loaded);

        // 2. Minimal / sparse JSON object
        HudStateModel sparse = HudStateModel.fromJson(new JSONObject());
        assertEq("sparse.loaded", true, sparse.loaded);
        assertEq("sparse.greeting", "", sparse.greeting);
        assertEq("sparse.openTaskCount", 0, sparse.openTaskCount);
        assertEq("sparse.pendingApprovals", 0, sparse.pendingApprovals);

        // 3. Full payload parsing
        JSONObject payload = new JSONObject();
        payload.put("updated_at", "2026-12-08T08:00:00Z");
        payload.put("greeting", "Good morning");
        payload.put("headline", "2 high-priority tasks · 14m focus left");
        payload.put("briefing_summary", "Ship Jarvis HUD.\nReview PRs.");

        JSONObject ins = new JSONObject();
        ins.put("id", "ins-1");
        ins.put("kind", "streak");
        ins.put("title", "Protect your streak");
        ins.put("body", "Read 20m is at 5 days.");
        ins.put("emotion", "happy");
        payload.put("insight", ins);

        JSONArray tasks = new JSONArray();
        tasks.put(new JSONObject()
                .put("id", "t1")
                .put("title", "Finish Jarvis Core")
                .put("priority", 1)
                .put("done", false)
                .put("due_label", "Today")
                .put("project", "R1"));
        tasks.put(new JSONObject()
                .put("id", "t2")
                .put("title", "Morning run")
                .put("priority", 2)
                .put("done", true)
                .put("due_label", null)
                .put("project", "Health"));
        tasks.put(new JSONObject().put("id", "bad_empty_title").put("title", "")); // skipped
        payload.put("tasks", tasks);
        payload.put("open_task_count", 4);

        JSONArray habits = new JSONArray();
        habits.put(new JSONObject().put("id", "h1").put("name", "Read 20m").put("done_today", false).put("streak", 5));
        habits.put(new JSONObject().put("id", "h2").put("name", "Hydrate").put("done_today", true).put("streak", 12));
        payload.put("habits", habits);
        payload.put("habits_done_today", 1);

        JSONObject focus = new JSONObject();
        focus.put("id", "f1");
        focus.put("label", "Deep Work");
        focus.put("ends_at_ms", 2000_000L);
        focus.put("duration_sec", 1500);
        payload.put("focus", focus);

        JSONArray timers = new JSONArray();
        timers.put(new JSONObject().put("id", "tm1").put("label", "Pasta").put("fire_at_ms", 3000_000L).put("duration_sec", 300));
        timers.put(new JSONObject().put("id", "tm2").put("label", "Tea").put("fire_at_ms", 1500_000L).put("duration_sec", 180));
        timers.put(new JSONObject().put("id", "tm_expired").put("label", "Old").put("fire_at_ms", 500_000L).put("duration_sec", 60));
        payload.put("timers", timers);

        payload.put("pending_approvals", 2);
        payload.put("running_agents", 1);
        payload.put("memory_count", 19);
        payload.put("vault_note_count", 42);

        HudStateModel m = HudStateModel.fromJson(payload);
        assertEq("loaded", true, m.loaded);
        assertEq("updatedAt", "2026-12-08T08:00:00Z", m.updatedAt);
        assertEq("greeting", "Good morning", m.greeting);
        assertEq("headline", "2 high-priority tasks · 14m focus left", m.headline);
        assertEq("briefingSummary", "Ship Jarvis HUD.\nReview PRs.", m.briefingSummary);

        assertTrue("insight non-null", m.insight != null);
        assertEq("insight.id", "ins-1", m.insight.id);
        assertEq("insight.kind", "streak", m.insight.kind);
        assertEq("insight.title", "Protect your streak", m.insight.title);
        assertEq("insight.emotion", "happy", m.insight.emotion);

        assertEq("tasks.size", 2, m.tasks.size());
        assertEq("tasks[0].title", "Finish Jarvis Core", m.tasks.get(0).title);
        assertEq("tasks[0].priority", 1, m.tasks.get(0).priority);
        assertEq("tasks[0].dueLabel", "Today", m.tasks.get(0).dueLabel);
        assertEq("tasks[1].done", true, m.tasks.get(1).done);
        assertEq("tasks[1].dueLabel", "", m.tasks.get(1).dueLabel);
        assertEq("openTaskCount", 4, m.openTaskCount);
        assertEq("firstOpenTask.id", "t1", m.firstOpenTask().id);

        assertEq("habits.size", 2, m.habits.size());
        assertEq("habits[0].streak", 5, m.habits.get(0).streak);
        assertEq("habits[1].doneToday", true, m.habits.get(1).doneToday);
        assertEq("habitsDoneToday", 1, m.habitsDoneToday);

        assertTrue("focus non-null", m.focus != null);
        assertEq("focus.label", "Deep Work", m.focus.label);
        assertTrue("focus active at 1000s", m.isFocusActive(1000_000L));
        assertTrue("focus expired at 2500s", !m.isFocusActive(2500_000L));

        assertEq("timers.size", 3, m.timers.size());
        HudStateModel.HudTimer next = m.nextActiveTimer(1000_000L);
        assertTrue("nextActiveTimer non-null", next != null);
        assertEq("nextActiveTimer.id", "tm2", next.id);

        assertEq("pendingApprovals", 2, m.pendingApprovals);
        assertEq("runningAgents", 1, m.runningAgents);
        assertEq("memoryCount", 19, m.memoryCount);
        assertEq("vaultNoteCount", 42, m.vaultNoteCount);

        // 4. Fallback counts when open_task_count / habits_done_today omitted
        JSONObject noCounts = new JSONObject();
        noCounts.put("tasks", tasks);
        noCounts.put("habits", habits);
        HudStateModel m2 = HudStateModel.fromJson(noCounts);
        assertEq("computed openTaskCount", 1, m2.openTaskCount);
        assertEq("computed habitsDoneToday", 1, m2.habitsDoneToday);

        System.out.println("HudStateModelTest: ALL PASS");
    }
}
