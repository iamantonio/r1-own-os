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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure data model for Page 4 (AGENTS): partitions agent jobs into active vs. finished,
 * sorts by urgency and recency, decides how many finished tasks show before "show older",
 * turns markdown agent output into readable text, and formats relative timestamps.
 */
final class AgentJobModel {
    /** Finished tasks listed before the rest fold behind a "show older" button. */
    static final int HISTORY_PREVIEW_ROWS = 4;

    static final int MD_TEXT = 0;
    static final int MD_HEADING = 1;
    static final int MD_BULLET = 2;
    static final int MD_CODE = 3;
    static final int MD_BLANK = 4;

    /** One display line of agent output after markdown cleanup. */
    static final class MdLine {
        final int kind;
        final String marker; // bullet lines only: "•" or "1."
        final int indent;    // bullet lines only: nesting depth, 0 to 3
        final String text;

        MdLine(int kind, String marker, String text) {
            this(kind, marker, 0, text);
        }

        MdLine(int kind, String marker, int indent, String text) {
            this.kind = kind;
            this.marker = marker;
            this.indent = indent;
            this.text = text;
        }
    }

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
            int needsYou = approvalCount + answerCount;
            int working = runningCount + queuedCount;
            if (needsYou > 0 && working > 0) return needsYou + " NEEDS YOU · " + working + " WORKING";
            if (needsYou > 0) return needsYou + (needsYou == 1 ? " NEEDS YOU" : " NEED YOU");
            if (runningCount > 0 && queuedCount > 0) return runningCount + " RUNNING · " + queuedCount + " QUEUED";
            if (runningCount > 0) return runningCount + " RUNNING";
            if (queuedCount > 0) return queuedCount + " QUEUED";
            return "ALL CLEAR";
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

    /**
     * How many of {@code count} finished tasks to list. Everything shows when expanded, and
     * also when only one would be hidden (a "show 1 older" button costs as much room as the row).
     */
    static int visibleHistoryCount(int count, boolean expanded) {
        if (count <= 0) return 0;
        if (expanded || count <= HISTORY_PREVIEW_ROWS + 1) return count;
        return HISTORY_PREVIEW_ROWS;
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
        if (diffSec < 60L) return "JUST NOW";
        long mins = diffSec / 60L;
        if (mins < 60L) return mins + "M AGO";
        long hours = mins / 60L;
        if (hours < 24L) return hours + "H AGO";

        ZoneId z = zone != null ? zone : ZoneId.systemDefault();
        LocalDate jobDate = Instant.ofEpochMilli(tsMs).atZone(z).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(z).toLocalDate();
        if (jobDate.equals(today.minusDays(1))) return "YESTERDAY";

        long days = hours / 24L;
        if (days < 7L) return days + "D AGO";
        return SHORT_DATE_FMT.format(jobDate).toUpperCase(Locale.US);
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
        String summary = plainPreview(job.optString("summary", ""), 240);
        if (!summary.isEmpty()) return summary;
        return plainPreview(job.optString("result_full", ""), 240);
    }

    // ---- Markdown -> readable text -------------------------------------------

    private static final Pattern MD_FENCE = Pattern.compile("^\\s*(```|~~~).*$");
    private static final Pattern MD_HEADING_RE = Pattern.compile("^\\s{0,3}#{1,6}\\s+(.*?)\\s*#*\\s*$");
    private static final Pattern MD_RULE = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");
    private static final Pattern MD_BULLET_RE = Pattern.compile("^\\s*[-*+•]\\s+(.*)$");
    private static final Pattern MD_NUMBERED = Pattern.compile("^\\s*(\\d{1,3})[.)]\\s+(.*)$");
    private static final Pattern MD_TABLE_RULE = Pattern.compile("^\\s*\\|?[\\s:|-]*-[\\s:|-]*\\|?\\s*$");

    /**
     * Strips inline markdown so text reads cleanly on the device: links and images keep only
     * their label, and bold / italic / code markers are dropped.
     */
    static String cleanInline(String s) {
        if (s == null) return "";
        String t = s;
        t = t.replaceAll("!?\\[([^\\]]*)\\]\\([^)]*\\)", "$1");   // [label](url), ![alt](url)
        t = t.replaceAll("!?\\[([^\\]]*)\\]\\([^)]*$", "$1");      // link cut off mid-URL
        t = t.replaceAll("!?\\[([^\\]]*)$", "$1");                  // link cut off mid-label
        t = t.replaceAll("`+([^`]*)`+", "$1");
        t = t.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
        t = t.replaceAll("__(.+?)__", "$1");
        t = t.replaceAll("(?<![*\\w])\\*(?!\\s)([^*]+?)(?<!\\s)\\*(?![*\\w])", "$1");
        t = t.replaceAll("~~(.+?)~~", "$1");
        t = t.replace("**", "").replace("`", "");                 // markers left open by truncation
        return t.replaceAll("[ \\t]+", " ").trim();
    }

    /** Splits agent output into display lines, classifying headings, bullets and code. */
    static List<MdLine> parseMarkdown(String src) {
        List<MdLine> out = new ArrayList<>();
        if (src == null || src.trim().isEmpty()) return out;
        boolean inCode = false;
        for (String raw : src.split("\\r?\\n")) {
            if (MD_FENCE.matcher(raw).matches()) {
                inCode = !inCode;
                continue;
            }
            if (inCode) {
                out.add(new MdLine(MD_CODE, "", raw.replace("\t", "  ")));
                continue;
            }
            String line = raw.replaceFirst("^\\s{0,3}>\\s?", "");  // blockquote
            if (line.trim().isEmpty() || MD_RULE.matcher(line).matches()) {
                addBlank(out);
                continue;
            }
            Matcher m = MD_HEADING_RE.matcher(line);
            if (m.matches()) {
                String h = cleanInline(m.group(1));
                if (!h.isEmpty()) {
                    addBlank(out);
                    out.add(new MdLine(MD_HEADING, "", h));
                }
                continue;
            }
            m = MD_BULLET_RE.matcher(line);
            if (m.matches()) {
                String b = cleanInline(m.group(1).replaceFirst("^\\[[ xX]\\]\\s+", ""));
                if (!b.isEmpty()) out.add(new MdLine(MD_BULLET, "•", bulletDepth(line), b));
                continue;
            }
            m = MD_NUMBERED.matcher(line);
            if (m.matches()) {
                String b = cleanInline(m.group(2));
                if (!b.isEmpty()) out.add(new MdLine(MD_BULLET, m.group(1) + ".", bulletDepth(line), b));
                continue;
            }
            if (line.trim().startsWith("|")) {
                if (MD_TABLE_RULE.matcher(line).matches()) continue;
                String row = line.trim().replaceAll("^\\|\\s*|\\s*\\|$", "").replaceAll("\\s*\\|\\s*", " · ");
                row = cleanInline(row);
                if (!row.isEmpty()) out.add(new MdLine(MD_TEXT, "", row));
                continue;
            }
            String t = cleanInline(line);
            if (!t.isEmpty()) out.add(new MdLine(MD_TEXT, "", t));
        }
        while (!out.isEmpty() && out.get(out.size() - 1).kind == MD_BLANK) out.remove(out.size() - 1);
        return out;
    }

    /** Nesting depth of a list item from its leading whitespace (two spaces or a tab per level). */
    private static int bulletDepth(String line) {
        int width = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') width++;
            else if (c == '\t') width += 2;
            else break;
        }
        return Math.min(3, width / 2);
    }

    private static void addBlank(List<MdLine> out) {
        if (!out.isEmpty() && out.get(out.size() - 1).kind != MD_BLANK) {
            out.add(new MdLine(MD_BLANK, "", ""));
        }
    }

    /**
     * One-line preview of agent output: prose and bullets up to roughly {@code maxChars},
     * skipping headings and code. Falls back to the headings when there is nothing else.
     */
    static String plainPreview(String src, int maxChars) {
        List<MdLine> lines = parseMarkdown(src);
        StringBuilder sb = new StringBuilder();
        for (MdLine l : lines) {
            if (l.kind != MD_TEXT && l.kind != MD_BULLET) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(l.text);
            if (sb.length() >= maxChars) break;
        }
        if (sb.length() == 0) {
            for (MdLine l : lines) {
                if (l.kind != MD_HEADING) continue;
                if (sb.length() > 0) sb.append(" · ");
                sb.append(l.text);
                if (sb.length() >= maxChars) break;
            }
        }
        return sb.toString();
    }
}
