package com.av.r1.home;

import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Page 4 (04 AGENT): one readable list on the 480x640 R1 display.
 *
 * Top to bottom: a one-line status, tasks that need the owner (PIN approval or an answer, with
 * the buttons on the card), tasks that are running or queued, the latest result written out,
 * then earlier tasks as two-line rows. Older tasks fold behind one "show older" button.
 *
 * Type is sized to be read at arm's length: titles 15sp, body 13sp, labels 10.5sp or more, and
 * nothing the owner has to read is drawn in the dim grey. The list scrolls by touch; the
 * hardware wheel is left alone so 03 MEMO / 04 AGENT / 05 TRANS stay one detent apart.
 */
final class AgentsScreen {
    private static final int CORAL_BORDER = 0xFF4A201A;
    /** Secondary labels: lighter than HomeActivity.DIM so 10.5sp text keeps its contrast. */
    private static final int LABEL = 0xFF969084;

    /** Body text size of the detail sheet; renderMarkdown measures bullet indents against it. */
    static final float DETAIL_BODY_SP = 14.5f;

    private final HomeActivity host;

    private boolean historyExpanded = false;
    private ScrollView scroll;
    private int savedScrollY = 0;
    private String renderedSignature = "";
    private final Set<String> knownAttentionIds = new HashSet<>();

    AgentsScreen(HomeActivity host) {
        this.host = host;
    }

    /** Called when switching onto Page 4: start at the top with older tasks folded. */
    void onEnter(JSONArray jobs) {
        historyExpanded = false;
        scroll = null;
        savedScrollY = 0;
        renderedSignature = "";
        knownAttentionIds.clear();
        knownAttentionIds.addAll(AgentJobModel.collectAttentionIds(jobs));
    }

    /**
     * Called when the gateway pushes jobs. Returns false when the push changes nothing on screen,
     * so the caller can skip a rebuild. A new approval or question brings the list back to the top.
     */
    boolean onJobsUpdated(JSONArray jobs, boolean bridgeOnline) {
        Set<String> incoming = AgentJobModel.collectAttentionIds(jobs);
        boolean newAttention = !knownAttentionIds.containsAll(incoming);
        knownAttentionIds.clear();
        knownAttentionIds.addAll(incoming);

        if (jobs == null || jobs.length() == 0) historyExpanded = false;
        if (newAttention) {
            savedScrollY = 0;
            scroll = null;
        }
        return newAttention || !signatureOf(jobs, bridgeOnline).equals(renderedSignature);
    }

    private static String signatureOf(JSONArray jobs, boolean bridgeOnline) {
        return (bridgeOnline ? "1" : "0") + String.valueOf(jobs);
    }

    View build() {
        AgentJobModel.Snapshot snap = AgentJobModel.partition(host.agentJobs);
        renderedSignature = signatureOf(host.agentJobs, host.bridgeOnline);
        if (scroll != null) savedScrollY = scroll.getScrollY();
        scroll = null;

        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(14), host.dp(2), host.dp(22), 0);

        col.addView(buildStatusRow(snap));
        if (!"idle".equals(host.turnState)) {
            col.addView(buildLiveTurnStrip());
        }

        if (snap.totalCount == 0) {
            buildEmptyState(col);
            return col;
        }

        // Never bound to host.activeScrollView: the wheel always switches pages from here.
        final ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.setFadingEdgeLength(host.dp(18));

        LinearLayout list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, 0, 0, host.dp(10));

        for (JSONObject job : snap.active) {
            String status = AgentJobModel.statusOf(job);
            if ("awaiting_approval".equals(status) && job.optJSONObject("approval") != null) {
                list.addView(buildApprovalCard(job));
            } else if ("awaiting_answer".equals(status) && job.optJSONObject("question") != null) {
                list.addView(buildQuestionCard(job));
            } else {
                list.addView(buildWorkingCard(job));
            }
        }

        // With nothing in flight, the latest result is what the owner came for: write it out.
        List<JSONObject> history = snap.history;
        int firstRow = 0;
        if (snap.active.isEmpty() && !history.isEmpty()) {
            list.addView(buildLatestCard(history.get(0)));
            firstRow = 1;
        }

        int rest = history.size() - firstRow;
        if (rest > 0) {
            list.addView(sectionLabel(firstRow == 1 ? "EARLIER" : "FINISHED"));
            int visible = AgentJobModel.visibleHistoryCount(rest, historyExpanded);
            for (int i = 0; i < visible; i++) {
                list.addView(buildHistoryRow(history.get(firstRow + i)));
            }
            if (visible < rest) {
                list.addView(buildFoldButton("SHOW " + (rest - visible) + " OLDER", true));
            } else if (historyExpanded && rest > AgentJobModel.HISTORY_PREVIEW_ROWS + 1) {
                list.addView(buildFoldButton("SHOW FEWER", false));
            }
        }

        sv.addView(list);
        col.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        scroll = sv;
        if (savedScrollY > 0) {
            final int y = savedScrollY;
            sv.post(() -> sv.scrollTo(0, y));
        }
        return col;
    }

    // ---- Status row ---------------------------------------------------------

    private View buildStatusRow(AgentJobModel.Snapshot snap) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(host.dp(36));
        row.setOnClickListener(v -> triggerRefresh());

        TextView digest = mono(snap.buildDigestLine(), 12f,
                snap.hasPendingAttention() ? host.ACCENT
                        : (snap.hasRunningOrQueued() ? HomeActivity.FG : HomeActivity.FG_SOFT));
        digest.setSingleLine(true);
        digest.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(digest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // The top strip already shows the Mac link; only spell it out when tasks cannot run.
        if (!host.bridgeOnline) {
            TextView off = mono("MAC OFFLINE", 10.5f, host.ACCENT);
            off.setPadding(host.dp(6), 0, 0, 0);
            row.addView(off);
        }

        TextView refresh = new TextView(host);
        refresh.setText("↻");
        refresh.setGravity(Gravity.CENTER);
        refresh.setTextColor(HomeActivity.FG_SOFT);
        refresh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        refresh.setPadding(host.dp(10), 0, host.dp(2), host.dp(2));
        row.addView(refresh);
        return row;
    }

    private void triggerRefresh() {
        host.buzz(VibrationEffect.EFFECT_TICK);
        if (host.sound != null) host.sound.playWheelTick();
        if (host.activePlushAvatar != null) host.activePlushAvatar.triggerPoke();
        if (host.gateway != null && host.gateway.isConnected()) {
            host.gateway.requestAgentList();
            host.showToastHud("SYNCING AGENTS");
        } else {
            host.showToastHud("OFFLINE");
        }
    }

    private View buildLiveTurnStrip() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = host.dp(8);
        box.setLayoutParams(blp);

        host.activeVis = new InstrumentVisualizerView(host);
        host.activeVis.setState(host.turnState);
        box.addView(host.activeVis, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(26)));

        if (host.liveTranscript != null && !host.liveTranscript.trim().isEmpty()) {
            TextView tv = sans("“" + host.liveTranscript.trim() + "”", 13f, HomeActivity.FG_SOFT, false);
            tv.setMaxLines(2);
            tv.setEllipsize(TextUtils.TruncateAt.START);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(host.dp(4), host.dp(3), host.dp(4), 0);
            box.addView(tv);
        }
        return box;
    }

    // ---- Empty state --------------------------------------------------------

    private void buildEmptyState(LinearLayout col) {
        MusePlush3DView workMuse = host.obtainHeroPlush();
        if (host.config != null) workMuse.setOutfitIndex(host.config.getEdisonOutfit());
        workMuse.setThemeAccentColor(host.ACCENT);
        workMuse.setActivityProp(MusePlush3DView.PROP_LAPTOP);
        workMuse.setState("idle".equals(host.turnState) ? "idle" : host.turnState);
        workMuse.setInteractionListener(bigJump -> host.ui.post(() -> {
            host.buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (host.sound != null) host.sound.playWheelTick();
        }));
        host.activePlushAvatar = workMuse;
        LinearLayout.LayoutParams wmlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        wmlp.bottomMargin = host.dp(6);
        col.addView(workMuse, wmlp);

        LinearLayout card = card(HomeActivity.SURFACE, HomeActivity.BORDER);
        card.addView(mono("NO TASKS YET", 11f, HomeActivity.FG));
        TextView hint = sans("Hold the side button and say what you need done. "
                + "Risky steps wait here for your PIN.", 13.5f, HomeActivity.FG_SOFT, false);
        hint.setLineSpacing(host.dp(2), 1f);
        hint.setPadding(0, host.dp(5), 0, 0);
        card.addView(hint);
        col.addView(card);
    }

    // ---- Cards that need the owner ------------------------------------------

    private View buildApprovalCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        final JSONObject apr = job.optJSONObject("approval");
        final String approvalId = apr.optString("approval_id", "");
        String prompt = job.optString("prompt", "").trim();
        String action = AgentJobModel.cleanInline(apr.optString("action", ""));
        String detail = apr.optString("detail", "").trim();

        LinearLayout card = card(host.ACCENT_DEEP, host.ACCENT);
        card.setOnClickListener(v -> openDetail(job));
        card.addView(kickerRow("NEEDS YOUR PIN", host.ACCENT, "", AgentJobModel.formatRelativeTime(job)));

        TextView main = sans(action.isEmpty() ? prompt : action, 15.5f, HomeActivity.FG, true);
        main.setMaxLines(4);
        main.setEllipsize(TextUtils.TruncateAt.END);
        main.setPadding(0, host.dp(6), 0, 0);
        card.addView(main);

        if (!detail.isEmpty() && !detail.equals(action)) {
            TextView dt = new TextView(host);
            dt.setText(detail);
            dt.setTextColor(HomeActivity.FG_SOFT);
            dt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            dt.setTypeface(Typeface.MONOSPACE);
            dt.setMaxLines(3);
            dt.setEllipsize(TextUtils.TruncateAt.END);
            dt.setPadding(0, host.dp(5), 0, 0);
            card.addView(dt);
        }
        if (!action.isEmpty() && !prompt.isEmpty() && !prompt.equalsIgnoreCase(action)) {
            card.addView(contextLine("For: " + prompt, 2));
        }

        LinearLayout btns = buttonRow();
        TextView approve = button("APPROVE", host.ACCENT, HomeActivity.BG);
        approve.setOnClickListener(v -> host.openAgentApproval(job));
        TextView reject = button("REJECT", HomeActivity.SURFACE_HI, HomeActivity.REC_CORAL);
        reject.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            host.gateway.sendAgentApproval(jobId, approvalId, false, "");
        });
        btns.addView(approve, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        btns.addView(gap(8));
        btns.addView(reject, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(btns);
        return card;
    }

    private View buildQuestionCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        final JSONObject q = job.optJSONObject("question");
        final String qId = q.optString("question_id", "");
        String prompt = job.optString("prompt", "").trim();
        String question = AgentJobModel.cleanInline(q.optString("prompt", ""));

        LinearLayout card = card(host.ACCENT_DEEP, host.ACCENT);
        card.setOnClickListener(v -> openDetail(job));
        card.addView(kickerRow("QUESTION FOR YOU", host.ACCENT, "", AgentJobModel.formatRelativeTime(job)));

        TextView main = sans(question.isEmpty() ? prompt : question, 15.5f, HomeActivity.FG, true);
        main.setMaxLines(6);
        main.setEllipsize(TextUtils.TruncateAt.END);
        main.setPadding(0, host.dp(6), 0, 0);
        card.addView(main);
        if (!question.isEmpty() && !prompt.isEmpty()) {
            card.addView(contextLine("For: " + prompt, 1));
        }

        JSONArray opts = q.optJSONArray("options");
        String[] choices;
        if (opts != null && opts.length() > 0) {
            choices = new String[Math.min(opts.length(), 4)];
            for (int k = 0; k < choices.length; k++) choices[k] = opts.optString(k, "OK");
        } else {
            choices = new String[]{ "YES", "NO" };
        }
        // Side by side only when two short answers fit; otherwise one full-width button each.
        boolean stacked = choices.length > 2;
        for (String c : choices) if (c.length() > 9) stacked = true;

        LinearLayout btns = buttonRow();
        if (stacked) btns.setOrientation(LinearLayout.VERTICAL);
        for (int k = 0; k < choices.length; k++) {
            final String ans = choices[k];
            TextView btn = button(ans.toUpperCase(),
                    k == 0 ? host.ACCENT : HomeActivity.SURFACE_HI,
                    k == 0 ? HomeActivity.BG : HomeActivity.FG);
            btn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.gateway.sendAgentAnswer(jobId, qId, ans);
            });
            if (stacked) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (k > 0) lp.topMargin = host.dp(6);
                btns.addView(btn, lp);
            } else {
                if (k > 0) btns.addView(gap(8));
                btns.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
        }
        card.addView(btns);
        return card;
    }

    // ---- Running / queued ---------------------------------------------------

    private View buildWorkingCard(final JSONObject job) {
        String status = AgentJobModel.statusOf(job);
        boolean running = "running".equals(status);
        String prompt = job.optString("prompt", "").trim();
        String source = AgentJobModel.shortSourceLabel(job);

        LinearLayout card = card(HomeActivity.SURFACE, running ? host.ACCENT : HomeActivity.BORDER);
        card.setOnClickListener(v -> openDetail(job));

        String kicker;
        String right = "";
        if (running) {
            kicker = "● RUNNING";
            // How long it has been going, not how long since the last log line.
            long started = AgentJobModel.parseIsoMs(job.optString("created_at", ""));
            if (started > 0) {
                long mins = Math.max(0L, (System.currentTimeMillis() - started) / 60_000L);
                right = mins < 1 ? "JUST STARTED" : (mins < 60 ? mins + " MIN" : (mins / 60) + "H " + (mins % 60) + "M");
            }
        } else if ("queued".equals(status)) {
            kicker = host.bridgeOnline ? "QUEUED" : "QUEUED · WAITING FOR MAC";
            if (!host.bridgeOnline) source = "";
        } else {
            kicker = status.replace('_', ' ').toUpperCase();
        }
        card.addView(kickerRow(kicker, running ? host.ACCENT : LABEL, source, right));
        card.addView(titleView(prompt, 15f, true, 2));

        if (running) {
            String log = AgentJobModel.extractLastLogLine(job.optString("log_tail", ""));
            if (!log.isEmpty()) {
                TextView lt = new TextView(host);
                lt.setText(log);
                lt.setTextColor(HomeActivity.FG_SOFT);
                lt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                lt.setTypeface(Typeface.MONOSPACE);
                lt.setMaxLines(2);
                lt.setEllipsize(TextUtils.TruncateAt.END);
                lt.setLineSpacing(host.dp(1.5f), 1f);
                lt.setPadding(0, host.dp(6), 0, 0);
                card.addView(lt);
            }
        }
        return card;
    }

    // ---- Finished tasks -----------------------------------------------------

    /** The most recent result, written out: what was asked, what came back, and how to hear it. */
    private View buildLatestCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        final String status = AgentJobModel.statusOf(job);
        final String preview = AgentJobModel.compactPreview(job);
        boolean issue = AgentJobModel.isIssueStatus(status);

        LinearLayout card = card(HomeActivity.SURFACE, issue ? CORAL_BORDER : HomeActivity.BORDER);
        card.setOnClickListener(v -> openDetail(job));
        card.addView(kickerRow(statusGlyph(status) + " " + statusWord(status), statusColor(status),
                AgentJobModel.shortSourceLabel(job), AgentJobModel.formatRelativeTime(job)));
        card.addView(titleView(job.optString("prompt", "").trim(), 15f, true, 2));

        if (!preview.isEmpty()) {
            TextView sub = sans(preview, 13f, HomeActivity.FG_SOFT, false);
            sub.setMaxLines(3);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setLineSpacing(host.dp(2), 1f);
            sub.setPadding(0, host.dp(5), 0, 0);
            card.addView(sub);
        }

        LinearLayout btns = buttonRow();
        TextView primary;
        if (issue) {
            primary = button("↻ RETRY", host.ACCENT, HomeActivity.BG);
            primary.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.gateway.sendAgentRetry(jobId);
                host.showToastHud("RETRY QUEUED");
            });
        } else {
            primary = button("▶ READ ALOUD", host.ACCENT, HomeActivity.BG);
            primary.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                String full = AgentJobModel.plainPreview(job.optString("result_full", ""), 600);
                host.replayCardAudio(new CardStore.Card("agents", status.toUpperCase(),
                        full.isEmpty() ? preview : full, job.optString("vault_note", "")));
            });
        }
        TextView open = button("OPEN", HomeActivity.SURFACE_HI, HomeActivity.FG);
        open.setOnClickListener(v -> openDetail(job));
        btns.addView(primary, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
        btns.addView(gap(8));
        btns.addView(open, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(btns);
        return card;
    }

    /** An earlier task: status mark, two lines of what was asked, then when and where. */
    private View buildHistoryRow(final JSONObject job) {
        String status = AgentJobModel.statusOf(job);
        boolean issue = AgentJobModel.isIssueStatus(status);

        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(host.rounded(HomeActivity.SURFACE, "failed".equals(status) ? CORAL_BORDER : 0, 12));
        row.setPadding(host.dp(10), host.dp(9), host.dp(12), host.dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = host.dp(6);
        row.setLayoutParams(rlp);
        row.setOnClickListener(v -> openDetail(job));

        TextView mark = new TextView(host);
        mark.setText(statusGlyph(status));
        mark.setTextColor(statusColor(status));
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        mark.setGravity(Gravity.CENTER_HORIZONTAL);
        row.addView(mark, new LinearLayout.LayoutParams(host.dp(20), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout text = new LinearLayout(host);
        text.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(host.dp(6));

        TextView title = titleView(job.optString("prompt", "").trim(), 14f, false, 2);
        title.setPadding(0, 0, 0, 0);
        text.addView(title);

        StringBuilder meta = new StringBuilder();
        if (issue) meta.append(statusWord(status));
        String age = AgentJobModel.formatRelativeTime(job);
        if (!age.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append(age);
        String source = AgentJobModel.shortSourceLabel(job);
        if (!source.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append(source);
        if (meta.length() > 0) {
            TextView mt = mono(meta.toString(), 10.5f, issue ? statusColor(status) : LABEL);
            mt.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            mt.setSingleLine(true);
            mt.setEllipsize(TextUtils.TruncateAt.END);
            mt.setPadding(0, host.dp(4), 0, 0);
            text.addView(mt);
        }
        row.addView(text, tlp);
        return row;
    }

    private View buildFoldButton(String label, final boolean expand) {
        TextView btn = button(label, HomeActivity.BG, HomeActivity.FG_SOFT);
        btn.setBackground(host.rounded(HomeActivity.BG, HomeActivity.BORDER, 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = host.dp(2);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            if (host.sound != null) host.sound.playWheelTick();
            historyExpanded = expand;
            host.renderHero();
        });
        return btn;
    }

    private void openDetail(JSONObject job) {
        host.buzz(VibrationEffect.EFFECT_TICK);
        host.showAgentJobDetail(job);
    }

    // ---- Status vocabulary --------------------------------------------------

    static String statusWord(String status) {
        if ("done".equals(status)) return "DONE";
        if ("failed".equals(status)) return "FAILED";
        if ("interrupted".equals(status)) return "INTERRUPTED";
        if ("awaiting_approval".equals(status)) return "NEEDS YOUR PIN";
        if ("awaiting_answer".equals(status)) return "QUESTION FOR YOU";
        return status.replace('_', ' ').toUpperCase();
    }

    private static String statusGlyph(String status) {
        if ("failed".equals(status)) return "✕";
        if ("interrupted".equals(status)) return "!";
        return "✓";
    }

    private int statusColor(String status) {
        if ("failed".equals(status)) return HomeActivity.REC_CORAL;
        if ("interrupted".equals(status)) return host.ACCENT;
        if ("done".equals(status)) return HomeActivity.OK_GREEN;
        return HomeActivity.FG_SOFT;
    }

    // ---- Agent output as styled text (also used by the detail sheet) --------

    /** Agent output with markdown turned into headings, hanging bullets and monospace code. */
    CharSequence renderMarkdown(String src) {
        Paint bodyPaint = new Paint();
        bodyPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, DETAIL_BODY_SP,
                host.getResources().getDisplayMetrics()));
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (AgentJobModel.MdLine l : AgentJobModel.parseMarkdown(src)) {
            int start = sb.length();
            int flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
            switch (l.kind) {
                case AgentJobModel.MD_BLANK:
                    sb.append("\n");
                    sb.setSpan(new RelativeSizeSpan(0.5f), start, sb.length(), flags);
                    break;
                case AgentJobModel.MD_HEADING:
                    sb.append(l.text).append("\n");
                    sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), flags);
                    sb.setSpan(new ForegroundColorSpan(host.ACCENT), start, sb.length(), flags);
                    break;
                case AgentJobModel.MD_BULLET: {
                    // Wrapped lines hang under the item's text, not under its marker.
                    String lead = l.marker + "  ";
                    int nest = l.indent * host.dp(12);
                    sb.append(lead).append(l.text).append("\n");
                    sb.setSpan(new LeadingMarginSpan.Standard(nest, nest + Math.round(bodyPaint.measureText(lead))),
                            start, sb.length(), flags);
                    break;
                }
                case AgentJobModel.MD_CODE:
                    sb.append(l.text).append("\n");
                    sb.setSpan(new TypefaceSpan("monospace"), start, sb.length(), flags);
                    sb.setSpan(new RelativeSizeSpan(0.84f), start, sb.length(), flags);
                    sb.setSpan(new ForegroundColorSpan(HomeActivity.FG_SOFT), start, sb.length(), flags);
                    break;
                default:
                    sb.append(l.text).append("\n");
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') sb.delete(sb.length() - 1, sb.length());
        return sb;
    }

    // ---- Shared pieces ------------------------------------------------------

    private LinearLayout card(int fill, int border) {
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(host.rounded(fill, border, 14));
        card.setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = host.dp(8);
        card.setLayoutParams(lp);
        return card;
    }

    /** Card top line: coloured status, optional workspace, and a right-aligned time. */
    private View kickerRow(String label, int color, String source, String right) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView lt = mono(label, 10.5f, color);
        lt.setSingleLine(true);
        row.addView(lt);

        TextView src = mono(source.isEmpty() ? "" : " · " + source, 10.5f, LABEL);
        src.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        src.setSingleLine(true);
        src.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(src, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!right.isEmpty()) {
            TextView rt = mono(right, 10.5f, LABEL);
            rt.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            rt.setPadding(host.dp(6), 0, 0, 0);
            row.addView(rt);
        }
        return row;
    }

    private TextView titleView(String prompt, float sp, boolean bold, int maxLines) {
        TextView tv = new TextView(host);
        tv.setText(prompt.isEmpty() ? "Untitled task" : prompt);
        tv.setTextColor(HomeActivity.FG);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setMaxLines(maxLines);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setLineSpacing(host.dp(2), 1f);
        tv.setPadding(0, host.dp(5), 0, 0);
        return tv;
    }

    private TextView contextLine(String text, int maxLines) {
        TextView tv = sans(text, 12.5f, HomeActivity.FG_SOFT, false);
        tv.setMaxLines(maxLines);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(0, host.dp(5), 0, 0);
        return tv;
    }

    private TextView sectionLabel(String text) {
        TextView tv = mono(text, 10.5f, LABEL);
        tv.setLetterSpacing(0.16f);
        tv.setPadding(host.dp(2), host.dp(3), 0, host.dp(6));
        return tv;
    }

    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = host.dp(11);
        row.setLayoutParams(lp);
        return row;
    }

    /** Thumb-sized button: about 42dp tall. */
    private TextView button(String label, int fill, int textColor) {
        TextView b = mono(label, 12f, textColor);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding(host.dp(8), host.dp(13), host.dp(8), host.dp(13));
        b.setBackground(host.rounded(fill, 0, 10));
        return b;
    }

    private View gap(int dp) {
        View v = new View(host);
        v.setLayoutParams(new LinearLayout.LayoutParams(host.dp(dp), 1));
        return v;
    }

    private TextView mono(String text, float sp, int color) {
        TextView tv = new TextView(host);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    private TextView sans(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(host);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setLineSpacing(host.dp(1.5f), 1f);
        return tv;
    }
}
