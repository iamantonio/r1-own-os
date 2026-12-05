package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure data model for Page 4 (AGENTS): partitions agent jobs into active vs. history,
 * sorts by urgency and recency, filters and paginates old tasks, and formats relative
 * timestamps / day groups for the pocket UI.
 */
final class AgentJobModel {
    static final String TAB_ACTIVE = "active";
    static final String TAB_HISTORY = "history";

    static final String FILTER_ALL = "all";
    static final String FILTER_DONE = "done";
    static final String FILTER_ISSUES = "issues";

    static final int HISTORY_PAGE_SIZE = 3;

    private static final DateTimeFormatter SHORT_DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d", Locale.US);

    private AgentJobModel() { }

    static final class Snapshot {
        final List<JSONObject> active;
        final List<JSONObject> history;
        final int approvalCount;
        final int answerCount;
        final int runningCount;
        final int queuedCount;
        final int doneCount;
        final int issueCount;
        final int totalCount;

        Snapshot(List<JSONObject> active, List<JSONObject> history,
                 int approvalCount, int answerCount, int runningCount, int queuedCount,
                 int doneCount, int issueCount) {
            this.active = Collections.unmodifiableList(active);
            this.history = Collections.unmodifiableList(history);
            this.approvalCount = approvalCount;
            this.answerCount = answerCount;
            this.runningCount = runningCount;
            this.queuedCount = queuedCount;
            this.doneCount = doneCount;
            this.issueCount = issueCount;
            this.totalCount = active.size() + history.size();
        }

        boolean hasPendingAttention() {
            return approvalCount > 0 || answerCount > 0;
        }

        boolean hasRunningOrQueued() {
            return runningCount > 0 || queuedCount > 0;
        }

        JSONObject latestHistory() {
            return history.isEmpty() ? null : history.get(0);
        }

        String buildDigestLine() {
            if (totalCount == 0) return "READY FOR TASKS";
            List<String> parts = new ArrayList<>();
            if (approvalCount > 0) parts.add(approvalCount + " NEEDS PIN");
            if (answerCount > 0) parts.add(answerCount + (answerCount == 1 ? " REPLY" : " REPLIES"));
            if (runningCount > 0) parts.add(runningCount + " RUNNING");
            if (queuedCount > 0) parts.add(queuedCount + " QUEUED");
            if (!parts.isEmpty()) {
                if (parts.size() > 2) {
                    return parts.get(0) + " · " + parts.get(1);
                }
                return String.join(" · ", parts);
            }
            return "ALL CLEAR · " + history.size() + " PAST";
        }
    }

    private static final class IndexedJob {
        final JSONObject job;
        final int index;
        final int rank;
        final long tsMs;

        IndexedJob(JSONObject job, int index, int rank, long tsMs) {
            this.job = job;
            this.index = index;
            this.rank = rank;
            this.tsMs = tsMs;
        }
    }

    static String statusOf(JSONObject job) {
        return job == null ? "" : job.optString("status", "queued").trim().toLowerCase(Locale.US);
    }

    static boolean isNeedsApproval(JSONObject job) {
        return job != null && "awaiting_approval".equals(statusOf(job));
    }

    static boolean isNeedsAnswer(JSONObject job) {
        return job != null && "awaiting_answer".equals(statusOf(job));
    }

    static boolean isActiveStatus(String status) {
        return "awaiting_approval".equals(status)
                || "awaiting_answer".equals(status)
                || "running".equals(status)
                || "queued".equals(status);
    }

    static boolean isIssueStatus(String status) {
        return "failed".equals(status) || "interrupted".equals(status);
    }

    private static int activePriorityRank(String status) {
        if ("awaiting_approval".equals(status)) return 0;
        if ("awaiting_answer".equals(status)) return 1;
        if ("running".equals(status)) return 2;
        return 3; // queued
    }

    static Snapshot partition(JSONArray jobs) {
        List<IndexedJob> activeIndexed = new ArrayList<>();
        List<IndexedJob> historyIndexed = new ArrayList<>();
        int approvalCount = 0;
        int answerCount = 0;
        int runningCount = 0;
        int queuedCount = 0;
        int doneCount = 0;
        int issueCount = 0;

        if (jobs != null) {
            for (int i = 0; i < jobs.length(); i++) {
                JSONObject job = jobs.optJSONObject(i);
                if (job == null) continue;
                String status = statusOf(job);
                long ts = parseTimestampMs(job);
                if (isActiveStatus(status)) {
                    if ("awaiting_approval".equals(status)) approvalCount++;
                    else if ("awaiting_answer".equals(status)) answerCount++;
                    else if ("running".equals(status)) runningCount++;
                    else queuedCount++;
                    activeIndexed.add(new IndexedJob(job, i, activePriorityRank(status), ts));
                } else {
                    if (isIssueStatus(status)) issueCount++;
                    else doneCount++;
                    historyIndexed.add(new IndexedJob(job, i, 0, ts));
                }
            }
        }

        activeIndexed.sort((a, b) -> {
            if (a.rank != b.rank) return Integer.compare(a.rank, b.rank);
            if (a.tsMs != b.tsMs) return Long.compare(b.tsMs, a.tsMs);
            return Integer.compare(a.index, b.index);
        });

        historyIndexed.sort((a, b) -> {
            if (a.tsMs != b.tsMs) return Long.compare(b.tsMs, a.tsMs);
            return Integer.compare(a.index, b.index);
        });

        List<JSONObject> active = new ArrayList<>(activeIndexed.size());
        for (IndexedJob ij : activeIndexed) active.add(ij.job);
        List<JSONObject> history = new ArrayList<>(historyIndexed.size());
        for (IndexedJob ij : historyIndexed) history.add(ij.job);

        return new Snapshot(active, history,
                approvalCount, answerCount, runningCount, queuedCount, doneCount, issueCount);
    }

    static List<JSONObject> filterHistory(List<JSONObject> history, String filter) {
        if (history == null || history.isEmpty()) return Collections.emptyList();
        if (FILTER_DONE.equals(filter)) {
            List<JSONObject> out = new ArrayList<>();
            for (JSONObject j : history) {
                if ("done".equals(statusOf(j))) out.add(j);
            }
            return out;
        }
        if (FILTER_ISSUES.equals(filter)) {
            List<JSONObject> out = new ArrayList<>();
            for (JSONObject j : history) {
                if (isIssueStatus(statusOf(j))) out.add(j);
            }
            return out;
        }
        return history;
    }

    static int pageCount(int itemCount, int pageSize) {
        if (itemCount <= 0 || pageSize <= 0) return 1;
        return (itemCount + pageSize - 1) / pageSize;
    }

    static int clampPage(int page, int itemCount, int pageSize) {
        int maxPage = Math.max(0, pageCount(itemCount, pageSize) - 1);
        return Math.max(0, Math.min(page, maxPage));
    }

    static List<JSONObject> pageSlice(List<JSONObject> items, int page, int pageSize) {
        if (items == null || items.isEmpty() || pageSize <= 0) return Collections.emptyList();
        int safePage = clampPage(page, items.size(), pageSize);
        int start = safePage * pageSize;
        int end = Math.min(items.size(), start + pageSize);
        return items.subList(start, end);
    }

    static Set<String> collectAttentionIds(JSONArray jobs) {
        Set<String> ids = new HashSet<>();
        if (jobs == null) return ids;
        for (int i = 0; i < jobs.length(); i++) {
            JSONObject job = jobs.optJSONObject(i);
            if (job == null) continue;
            String st = statusOf(job);
            if ("awaiting_approval".equals(st) || "awaiting_answer".equals(st)) {
                String id = job.optString("job_id", "");
                if (!id.isEmpty()) ids.add(id);
            }
        }
        return ids;
    }

    static long parseTimestampMs(JSONObject job) {
        if (job == null) return -1L;
        long updated = parseIsoMs(job.optString("updated_at", ""));
        if (updated > 0L) return updated;
        return parseIsoMs(job.optString("created_at", ""));
    }

    static long parseIsoMs(String iso) {
        if (iso == null) return -1L;
        String trimmed = iso.trim();
        if (trimmed.isEmpty()) return -1L;
        try {
            return Instant.parse(trimmed).toEpochMilli();
        } catch (Exception ignored) {
            return -1L;
        }
    }

    static String formatRelativeTime(JSONObject job) {
        return formatRelativeTime(parseTimestampMs(job), System.currentTimeMillis(), ZoneId.systemDefault());
    }

    static String formatRelativeTime(long tsMs, long nowMs, ZoneId zone) {
        if (tsMs <= 0L) return "";
        long diffSec = Math.max(0L, (nowMs - tsMs) / 1000L);
        if (diffSec < 60L) return "NOW";
        long mins = diffSec / 60L;
        if (mins < 60L) return mins + "M";
        long hours = mins / 60L;
        if (hours < 24L) return hours + "H";

        ZoneId z = zone != null ? zone : ZoneId.systemDefault();
        LocalDate jobDate = Instant.ofEpochMilli(tsMs).atZone(z).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(z).toLocalDate();
        if (jobDate.equals(today.minusDays(1))) return "YEST";

        long days = hours / 24L;
        if (days < 7L) return days + "D";
        return SHORT_DATE_FMT.format(jobDate).toUpperCase(Locale.US);
    }

    static String dateBucket(JSONObject job, long nowMs, ZoneId zone) {
        return dateBucket(parseTimestampMs(job), nowMs, zone);
    }

    static String dateBucket(long tsMs, long nowMs, ZoneId zone) {
        if (tsMs <= 0L) return "RECENT";
        ZoneId z = zone != null ? zone : ZoneId.systemDefault();
        LocalDate jobDate = Instant.ofEpochMilli(tsMs).atZone(z).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(z).toLocalDate();
        if (!jobDate.isBefore(today)) return "TODAY";
        if (jobDate.equals(today.minusDays(1))) return "YESTERDAY";
        return "EARLIER";
    }

    static String shortSourceLabel(JSONObject job) {
        if (job == null) return "";
        String ws = job.optString("workspace", "").trim();
        if (!ws.isEmpty()) return ws.toUpperCase(Locale.US);
        String worker = job.optString("worker", "").trim();
        if (!worker.isEmpty() && !"default".equalsIgnoreCase(worker)) {
            return worker.toUpperCase(Locale.US);
        }
        return "";
    }

    static String extractLastLogLine(String logTail) {
        if (logTail == null || logTail.isEmpty()) return "";
        String[] lines = logTail.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String trimmed = lines[i].trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return "";
    }

    static String compactPreview(JSONObject job) {
        if (job == null) return "";
        String status = statusOf(job);
        if ("running".equals(status)) {
            String lastLog = extractLastLogLine(job.optString("log_tail", ""));
            if (!lastLog.isEmpty()) return lastLog;
        }
        String summary = job.optString("summary", "").trim();
        if (!summary.isEmpty()) return summary.replaceAll("\\s+", " ");
        String full = job.optString("result_full", "").trim();
        if (!full.isEmpty()) return full.replaceAll("\\s+", " ");
        return "";
    }
}
