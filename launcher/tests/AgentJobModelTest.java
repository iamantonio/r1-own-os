package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * Unit tests for Page 4 (AGENTS) data logic in AgentJobModel:
 * partitioning, priority ordering, filtering, pagination, relative times, and date buckets.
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
        assertEq("empty pageCount", 1, AgentJobModel.pageCount(0, 3));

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

        // Digest keeps compact 2-part summary
        assertEq("digest", "1 NEEDS PIN · 1 REPLY", snap.buildDigestLine());

        // 3. History filtering (ALL / OK / ERR)
        assertEq("filter all", 4, AgentJobModel.filterHistory(snap.history, AgentJobModel.FILTER_ALL).size());
        List<JSONObject> doneOnly = AgentJobModel.filterHistory(snap.history, AgentJobModel.FILTER_DONE);
        assertEq("filter done count", 2, doneOnly.size());
        assertEq("filter done[0]", "new_done", doneOnly.get(0).optString("job_id"));
        assertEq("filter done[1]", "old_done", doneOnly.get(1).optString("job_id"));

        List<JSONObject> issuesOnly = AgentJobModel.filterHistory(snap.history, AgentJobModel.FILTER_ISSUES);
        assertEq("filter issues count", 2, issuesOnly.size());
        assertEq("filter issues[0]", "fail1", issuesOnly.get(0).optString("job_id"));
        assertEq("filter issues[1]", "int1", issuesOnly.get(1).optString("job_id"));

        // 4. Pagination & clamping (pageSize = 3 across 4 items -> 2 pages: [3, 1])
        assertEq("pageCount(4,3)", 2, AgentJobModel.pageCount(4, 3));
        assertEq("clampPage(-1)", 0, AgentJobModel.clampPage(-1, 4, 3));
        assertEq("clampPage(99)", 1, AgentJobModel.clampPage(99, 4, 3));
        List<JSONObject> p0 = AgentJobModel.pageSlice(snap.history, 0, 3);
        List<JSONObject> p1 = AgentJobModel.pageSlice(snap.history, 1, 3);
        assertEq("page 0 size", 3, p0.size());
        assertEq("page 1 size", 1, p1.size());
        assertEq("page 1 item", "old_done", p1.get(0).optString("job_id"));

        // 5. Attention IDs
        Set<String> att = AgentJobModel.collectAttentionIds(arr);
        assertEq("attention size", 2, att.size());
        assertTrue("att contains apr1", att.contains("apr1"));
        assertTrue("att contains ans1", att.contains("ans1"));

        // 6. Relative time & date buckets (deterministic UTC clock)
        ZoneId utc = ZoneId.of("UTC");
        long now = Instant.parse("2026-12-04T15:00:00Z").toEpochMilli();
        assertEq("30s ago", "NOW",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T14:59:30Z").toEpochMilli(), now, utc));
        assertEq("12m ago", "12M",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T14:48:00Z").toEpochMilli(), now, utc));
        assertEq("3h ago", "3H",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-04T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("yesterday", "YEST",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-03T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("3d ago", "3D",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-12-01T12:00:00Z").toEpochMilli(), now, utc));
        assertEq("old date", "NOV 20",
                AgentJobModel.formatRelativeTime(Instant.parse("2026-11-20T12:00:00Z").toEpochMilli(), now, utc));

        assertEq("bucket today", "TODAY",
                AgentJobModel.dateBucket(Instant.parse("2026-12-04T01:00:00Z").toEpochMilli(), now, utc));
        assertEq("bucket yesterday", "YESTERDAY",
                AgentJobModel.dateBucket(Instant.parse("2026-12-03T23:59:00Z").toEpochMilli(), now, utc));
        assertEq("bucket earlier", "EARLIER",
                AgentJobModel.dateBucket(Instant.parse("2026-12-01T10:00:00Z").toEpochMilli(), now, utc));

        // 7. Log tail preview & source label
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

        System.out.println("AgentJobModelTest: ALL PASS");
    }
}
