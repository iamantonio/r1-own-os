package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * Unit tests for Page 4 (AGENTS) data logic in AgentJobModel:
 * partitioning, priority ordering, the folded history count, relative times, and markdown cleanup.
 */
public final class AgentJobModelTest {
    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError(label + ": expected true");
    }

    private static JSONObject job(String id, String status, String updatedAt, String prompt, String summary) {
        JSONObject j = new JSONObject();
        j.put("job_id", id);
        j.put("status", status);
        j.put("updated_at", updatedAt);
        j.put("prompt", prompt);
        j.put("summary", summary);
        return j;
    }

    public static void main(String[] args) {
        // 1. Empty / null input safety
        AgentJobModel.Snapshot empty = AgentJobModel.partition(null);
        assertEq("empty total", 0, empty.totalCount);
        assertEq("empty digest", "READY FOR TASKS", empty.buildDigestLine());
        assertEq("empty latest", null, empty.latestHistory());

        // 2. Partitioning + priority sorting (approval -> answer -> running -> queued; history newest first)
        JSONArray arr = new JSONArray();
        arr.put(job("old_done", "done", "2026-12-01T10:00:00Z", "Old refactor", "Finished"));
        arr.put(job("q1", "queued", "2026-12-04T12:00:00Z", "Queued build", "Waiting"));
        arr.put(job("run_old", "running", "2026-12-04T11:50:00Z", "Running older", "Step 1"));
        arr.put(job("run_new", "running", "2026-12-04T12:05:00Z", "Running newer", "Step 2"));
        arr.put(job("fail1", "failed", "2026-12-04T11:30:00Z", "Broken test", "Exit 1"));
        arr.put(job("ans1", "awaiting_answer", "2026-12-04T11:55:00Z", "Pick target", "Waiting reply"));
        arr.put(job("apr1", "awaiting_approval", "2026-12-04T11:40:00Z", "Deploy prod", "Needs PIN"));
        arr.put(job("int1", "interrupted", "2026-12-03T18:00:00Z", "Mac slept", "Interrupted"));
        arr.put(job("new_done", "done", "2026-12-04T12:10:00Z", "Latest done", "All green"));

        AgentJobModel.Snapshot snap = AgentJobModel.partition(arr);
        assertEq("total", 9, snap.totalCount);
        assertEq("active count", 5, snap.active.size());
        assertEq("history count", 4, snap.history.size());
        assertEq("approvalCount", 1, snap.approvalCount);
        assertEq("answerCount", 1, snap.answerCount);
        assertEq("runningCount", 2, snap.runningCount);
        assertEq("queuedCount", 1, snap.queuedCount);
        assertEq("doneCount", 2, snap.doneCount);
        assertEq("issueCount", 2, snap.issueCount);
        assertTrue("hasPendingAttention", snap.hasPendingAttention());
        assertTrue("hasRunningOrQueued", snap.hasRunningOrQueued());

        // Active priority order
        assertEq("active[0]", "apr1", snap.active.get(0).optString("job_id"));
        assertEq("active[1]", "ans1", snap.active.get(1).optString("job_id"));
        assertEq("active[2]", "run_new", snap.active.get(2).optString("job_id"));
        assertEq("active[3]", "run_old", snap.active.get(3).optString("job_id"));
        assertEq("active[4]", "q1", snap.active.get(4).optString("job_id"));

        // History recency order
        assertEq("history[0]", "new_done", snap.history.get(0).optString("job_id"));
        assertEq("history[1]", "fail1", snap.history.get(1).optString("job_id"));
        assertEq("history[2]", "int1", snap.history.get(2).optString("job_id"));
        assertEq("history[3]", "old_done", snap.history.get(3).optString("job_id"));
        assertEq("latestHistory", "new_done", snap.latestHistory().optString("job_id"));

        // Digest: what needs the owner first, then what is working
        assertEq("digest", "2 NEEDS YOU · 3 WORKING", snap.buildDigestLine());
        JSONArray idle = new JSONArray();
        idle.put(job("d1", "done", "2026-12-04T12:10:00Z", "Done", "ok"));
        assertEq("digest idle", "ALL CLEAR", AgentJobModel.partition(idle).buildDigestLine());

        // 3. Folded history: preview rows until expanded; never hide just one task
        assertEq("visible none", 0, AgentJobModel.visibleHistoryCount(0, false));
        assertEq("visible few", 3, AgentJobModel.visibleHistoryCount(3, false));
        assertEq("visible one-over", AgentJobModel.HISTORY_PREVIEW_ROWS + 1,
                AgentJobModel.visibleHistoryCount(AgentJobModel.HISTORY_PREVIEW_ROWS + 1, false));
        assertEq("visible folded", AgentJobModel.HISTORY_PREVIEW_ROWS,
                AgentJobModel.visibleHistoryCount(12, false));
        assertEq("visible expanded", 12, AgentJobModel.visibleHistoryCount(12, true));

        // 4. Attention IDs
        Set<String> att = AgentJobModel.collectAttentionIds(arr);
        assertEq("attention size", 2, att.size());
        assertTrue("att contains apr1", att.contains("apr1"));
        assertTrue("att contains ans1", att.contains("ans1"));

        // 5. Relative time (deterministic UTC clock)
        ZoneId utc = ZoneId.of("UTC");
        long now = Instant.parse("2026-12-04T15:00:00Z").toEpochMilli();
        assertEq("30s ago", "JUST NOW",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T14:59:30Z").toEpochMilli(), now, utc));
        assertEq("12m ago", "12M AGO",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T14:48:00Z").toEpochMilli(), now, utc));
        assertEq("3h ago", "3H AGO",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("yesterday", "YESTERDAY",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-03T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("3d ago", "3D AGO",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-01T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("old date", "NOV 20",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-11-20T12:00:00Z").toEpochMilli(), now, utc));

        // 6. Log tail preview & source label
        JSONObject runningWithLog = job("rlog", "running", "2026-12-04T14:55:00Z", "Run tests", "Working");
        runningWithLog.put("log_tail", "line 1\n  Running 14 unit tests...  \n\n");
        runningWithLog.put("workspace", "rabbit-r1");
        assertEq("compactPreview running uses log_tail", "Running 14 unit tests...",
                AgentJobModel.compactPreview(runningWithLog));
        assertEq("shortSourceLabel workspace", "RABBIT-R1",
                AgentJobModel.shortSourceLabel(runningWithLog));

        JSONObject defaultWorker = job("dw", "done", "2026-12-04T14:55:00Z", "Test", "Done ok");
        defaultWorker.put("worker", "default");
        assertEq("shortSourceLabel default omitted", "", AgentJobModel.shortSourceLabel(defaultWorker));

        // 7. Markdown cleanup for previews and the detail view
        assertEq("inline link + bold + code", "Fixed the wheel trap (HomeActivity.java) in build()",
                AgentJobModel.cleanInline("**Fixed the wheel trap** ([HomeActivity.java](file:///x/Home.java#L1-L2)) in `build()`"));
        assertEq("inline truncated link", "see AgentsScreen.jav",
                AgentJobModel.cleanInline("see [AgentsScreen.jav"));
        assertEq("inline truncated url", "see AgentsScreen.java",
                AgentJobModel.cleanInline("see [AgentsScreen.java](file:///Users/x/Agen"));
        assertEq("inline keeps snake_case and math", "a_b_c 2 * 3 * 4",
                AgentJobModel.cleanInline("a_b_c 2 * 3 * 4"));

        String md = "Page 4 has been redesigned.\n\n### What Changed\n- **Fixed** the trap\n1. Second\n"
                + "```java\nint x = 1;\n```\n---\n> quoted\n| A | B |\n|---|---|\n| 1 | 2 |\n";
        List<AgentJobModel.MdLine> lines = AgentJobModel.parseMarkdown(md);
        StringBuilder kinds = new StringBuilder();
        for (AgentJobModel.MdLine l : lines) kinds.append(l.kind);
        // text, blank, heading, bullet, bullet, code, blank, text(quote), text(row), text(row)
        assertEq("md kinds", "0412234000", kinds.toString());
        assertEq("md heading", "What Changed", lines.get(2).text);
        assertEq("md bullet", "Fixed the trap", lines.get(3).text);
        assertEq("md bullet marker", "•", lines.get(3).marker);
        assertEq("md numbered marker", "1.", lines.get(4).marker);
        assertEq("md code raw", "int x = 1;", lines.get(5).text);
        assertEq("md quote", "quoted", lines.get(7).text);
        assertEq("md table row", "A · B", lines.get(8).text);
        List<AgentJobModel.MdLine> nested = AgentJobModel.parseMarkdown("- top\n  - child\n    1. grandchild\n\t\t\t\t\t- deep");
        assertEq("nest 0", 0, nested.get(0).indent);
        assertEq("nest 1", 1, nested.get(1).indent);
        assertEq("nest 2", 2, nested.get(2).indent);
        assertEq("nest capped", 3, nested.get(3).indent);
        assertEq("md empty", 0, AgentJobModel.parseMarkdown("  \n").size());

        assertEq("preview skips headings and code", "Page 4 has been redesigned. Fixed the trap Second quoted A · B 1 · 2",
                AgentJobModel.plainPreview(md, 240));
        assertEq("preview heading fallback", "Summary · Next",
                AgentJobModel.plainPreview("## Summary\n\n## Next", 240));
        JSONObject mdJob = job("md", "done", "2026-12-04T14:55:00Z", "Redesign", "Done.\n### Notes\n- `x` **ok**");
        assertEq("compactPreview cleans markdown", "Done. x ok", AgentJobModel.compactPreview(mdJob));

        System.out.println("AgentJobModelTest: ALL PASS");
    }
}
