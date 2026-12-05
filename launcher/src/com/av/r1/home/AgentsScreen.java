package com.av.r1.home;

import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.VibrationEffect;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Page 4 (04 AGENT) pocket mission-control screen.
 *
 * Designed for effortless pocket navigation on the 480x640 R1 display:
 * - Never hijacks the hardware scroll wheel, so rolling between 03 MEMO / 04 AGENT / 05 TRANS
 *   is always a single detent (no scrolling through old tasks to leave the page).
 * - Separates ACTIVE work (approvals, questions, running, queued) from past HISTORY via
 *   two large thumb-friendly tabs, with urgent PIN/answer cards always pinned first and fully visible.
 * - Paginates and date-groups HISTORY (3 compact rows per page with ALL / OK / ERR filters
 *   and quick-jump back to latest) so old tasks never turn into an endless vertical wall.
 */
final class AgentsScreen {
    private static final int GREEN_PILL_BG = 0xFF10261C;
    private static final int CORAL_PILL_BG = 0xFF2B1310;
    private static final int CORAL_BORDER  = 0xFF4A201A;
    private static final int PORTRAIT_BG   = 0xFF0A0A0E;

    private final HomeActivity host;

    private String activeTab = AgentJobModel.TAB_ACTIVE;
    private String historyFilter = AgentJobModel.FILTER_ALL;
    private int historyPage = 0;
    private final Set<String> knownAttentionIds = new HashSet<>();

    AgentsScreen(HomeActivity host) {
        this.host = host;
    }

    /** Called when switching onto Page 4: bring urgent approvals/questions front and center. */
    void onEnter(JSONArray jobs) {
        AgentJobModel.Snapshot snap = AgentJobModel.partition(jobs);
        if (snap.hasPendingAttention()) {
            activeTab = AgentJobModel.TAB_ACTIVE;
        }
        knownAttentionIds.clear();
        knownAttentionIds.addAll(AgentJobModel.collectAttentionIds(jobs));
    }

    /**
     * Called when the gateway pushes updated jobs: preserves the user's current tab/filter/page
     * unless a brand-new approval or question arrives, in which case ACTIVE takes focus.
     */
    void onJobsUpdated(JSONArray jobs) {
        Set<String> incoming = AgentJobModel.collectAttentionIds(jobs);
        boolean newAttentionArrived = false;
        for (String id : incoming) {
            if (!knownAttentionIds.contains(id)) {
                newAttentionArrived = true;
                break;
            }
        }
        knownAttentionIds.clear();
        knownAttentionIds.addAll(incoming);

        if (jobs == null || jobs.length() == 0) {
            activeTab = AgentJobModel.TAB_ACTIVE;
            historyFilter = AgentJobModel.FILTER_ALL;
            historyPage = 0;
        } else if (newAttentionArrived) {
            activeTab = AgentJobModel.TAB_ACTIVE;
        }
    }

    View build() {
        AgentJobModel.Snapshot snap = AgentJobModel.partition(host.agentJobs);

        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(14), host.dp(4), host.dp(22), host.dp(6));

        // Empty state: hero 3D Working Muse + concise launch card (zero clipping)
        if (snap.totalCount == 0) {
            buildEmptyState(col);
            return col;
        }

        // 1. Compact Mission Control Header (live 38dp circular 3D Muse + bridge + live digest + refresh)
        col.addView(buildCompactHeader(snap));

        // 2. Live voice-turn visualizer (only while dispatching a new agent task)
        if (!"idle".equals(host.turnState)) {
            col.addView(buildLiveTurnStrip());
        }

        // 3. Clean 2-tab segmented bar: ACTIVE | HISTORY
        col.addView(buildTabBar(snap));

        // 4. Tab content (never bound to host.activeScrollView so the wheel always switches pages cleanly)
        if (AgentJobModel.TAB_HISTORY.equals(activeTab)) {
            col.addView(buildHistoryPane(snap), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            col.addView(buildActivePane(snap), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        return col;
    }

    // ---- Empty state --------------------------------------------------------

    private void buildEmptyState(LinearLayout col) {
        LinearLayout topRow = new LinearLayout(host);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trlp.bottomMargin = host.dp(4);

        TextView bridgePill = makeBridgeBadge();
        topRow.addView(bridgePill);
        topRow.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
        topRow.addView(makeRefreshBtn());
        col.addView(topRow, trlp);

        if (!"idle".equals(host.turnState)) {
            col.addView(buildLiveTurnStrip());
        }

        // Hero 3D Working Muse with headphones + laptop (interactive!)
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

        // Compact launch card — always fits cleanly above cueBar
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 12));
        card.setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(10));

        TextView title = new TextView(host);
        title.setText("NO TASKS IN QUEUE");
        title.setTextColor(HomeActivity.FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.12f);
        card.addView(title);

        TextView hint = new TextView(host);
        hint.setText("Hold the side button or tap below to voice a coding or research task. Risky steps pause here for PIN.");
        hint.setTextColor(HomeActivity.FG_SOFT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hint.setLineSpacing(host.dp(2), 1f);
        hint.setPadding(0, host.dp(4), 0, 0);
        card.addView(hint);

        col.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    // ---- Compact Mission Control Header -------------------------------------

    private View buildCompactHeader(AgentJobModel.Snapshot snap) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = host.dp(7);
        row.setLayoutParams(rlp);

        // Live 38dp circular 3D Working Muse portrait
        int ringColor = (snap.hasPendingAttention() || snap.hasRunningOrQueued())
                ? host.ACCENT : HomeActivity.BORDER;
        FrameLayout ring = new FrameLayout(host);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(PORTRAIT_BG);
        ringBg.setStroke(host.dp(1.2f), ringColor);
        ring.setBackground(ringBg);
        ring.setPadding(host.dp(2), host.dp(2), host.dp(2), host.dp(2));

        FrameLayout portraitClip = new FrameLayout(host);
        GradientDrawable innerBg = new GradientDrawable();
        innerBg.setShape(GradientDrawable.OVAL);
        innerBg.setColor(PORTRAIT_BG);
        portraitClip.setBackground(innerBg);
        portraitClip.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline outline) {
                outline.setOval(0, 0, v.getWidth(), v.getHeight());
            }
        });
        portraitClip.setClipToOutline(true);

        MusePlush3DView miniMuse = host.obtainHeroPlush();
        if (host.config != null) miniMuse.setOutfitIndex(host.config.getEdisonOutfit());
        miniMuse.setThemeAccentColor(host.ACCENT);
        miniMuse.setBackgroundRgb(0.04f, 0.04f, 0.055f);
        miniMuse.setActivityProp(MusePlush3DView.PROP_LAPTOP);
        miniMuse.setAutoThinkLaptop(false);
        miniMuse.setInteractiveEnabled(false);
        String museState = !"idle".equals(host.turnState)
                ? host.turnState
                : (snap.hasRunningOrQueued() ? "thinking" : "idle");
        miniMuse.setState(museState);
        host.activePlushAvatar = miniMuse;
        portraitClip.addView(miniMuse, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ring.addView(portraitClip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ring.setOnClickListener(v -> triggerRefresh());
        row.addView(ring, new LinearLayout.LayoutParams(host.dp(38), host.dp(38)));

        // Status text block
        LinearLayout meta = new LinearLayout(host);
        meta.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.setMarginStart(host.dp(9));
        mlp.setMarginEnd(host.dp(6));

        TextView bridgeTv = new TextView(host);
        bridgeTv.setText(host.bridgeOnline ? "◆ MAC ONLINE" : "◇ VPS QUEUE");
        bridgeTv.setTextColor(host.bridgeOnline ? HomeActivity.OK_GREEN : host.ACCENT);
        bridgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        bridgeTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bridgeTv.setLetterSpacing(0.10f);
        bridgeTv.setSingleLine(true);
        meta.addView(bridgeTv);

        TextView digestTv = new TextView(host);
        digestTv.setText(snap.buildDigestLine());
        digestTv.setTextColor(snap.hasPendingAttention()
                ? host.ACCENT
                : (snap.hasRunningOrQueued() ? HomeActivity.FG : HomeActivity.DIM));
        digestTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        digestTv.setTypeface(Typeface.MONOSPACE, snap.hasPendingAttention() ? Typeface.BOLD : Typeface.NORMAL);
        digestTv.setLetterSpacing(0.06f);
        digestTv.setSingleLine(true);
        digestTv.setEllipsize(TextUtils.TruncateAt.END);
        digestTv.setPadding(0, host.dp(2), 0, 0);
        meta.addView(digestTv);

        row.addView(meta, mlp);
        row.addView(makeRefreshBtn());
        return row;
    }

    private TextView makeBridgeBadge() {
        TextView tv = new TextView(host);
        tv.setText(host.bridgeOnline ? "◆ MAC ONLINE" : "◇ VPS QUEUE");
        tv.setTextColor(host.bridgeOnline ? HomeActivity.OK_GREEN : host.ACCENT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.10f);
        tv.setPadding(host.dp(9), host.dp(4), host.dp(9), host.dp(4));
        tv.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 10));
        return tv;
    }

    private TextView makeRefreshBtn() {
        TextView btn = new TextView(host);
        btn.setText("↻");
        btn.setGravity(Gravity.CENTER);
        btn.setTextColor(HomeActivity.FG_SOFT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btn.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 8));
        btn.setLayoutParams(new LinearLayout.LayoutParams(host.dp(30), host.dp(30)));
        btn.setOnClickListener(v -> triggerRefresh());
        return btn;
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
        blp.bottomMargin = host.dp(6);
        box.setLayoutParams(blp);

        host.activeVis = new InstrumentVisualizerView(host);
        host.activeVis.setState(host.turnState);
        box.addView(host.activeVis, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(26)));

        if (host.liveTranscript != null && !host.liveTranscript.trim().isEmpty()) {
            TextView tv = new TextView(host);
            tv.setText("“" + host.liveTranscript.trim() + "”");
            tv.setTextColor(HomeActivity.FG_SOFT);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(host.dp(4), host.dp(2), host.dp(4), 0);
            box.addView(tv);
        }
        return box;
    }

    // ---- Segmented Tab Bar (ACTIVE | HISTORY) -------------------------------

    private View buildTabBar(AgentJobModel.Snapshot snap) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = host.dp(7);
        row.setLayoutParams(rlp);

        boolean activeSelected = !AgentJobModel.TAB_HISTORY.equals(activeTab);
        String activeLabel = snap.hasPendingAttention()
                ? "● ACTIVE · " + snap.active.size()
                : (snap.active.isEmpty() ? "ACTIVE" : "ACTIVE · " + snap.active.size());
        String historyLabel = snap.history.isEmpty()
                ? "HISTORY"
                : "HISTORY · " + snap.history.size();

        TextView tabActive = makeSegmentTab(activeLabel, activeSelected,
                !activeSelected && snap.hasPendingAttention());
        tabActive.setOnClickListener(v -> {
            if (!AgentJobModel.TAB_ACTIVE.equals(activeTab)) {
                host.buzz(VibrationEffect.EFFECT_TICK);
                if (host.sound != null) host.sound.playWheelTick();
                activeTab = AgentJobModel.TAB_ACTIVE;
                host.renderHero();
            }
        });

        TextView tabHistory = makeSegmentTab(historyLabel, !activeSelected, false);
        tabHistory.setOnClickListener(v -> {
            if (!AgentJobModel.TAB_HISTORY.equals(activeTab)) {
                host.buzz(VibrationEffect.EFFECT_TICK);
                if (host.sound != null) host.sound.playWheelTick();
                activeTab = AgentJobModel.TAB_HISTORY;
                historyPage = 0;
                host.renderHero();
            }
        });

        row.addView(tabActive, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        row.addView(tabHistory, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private TextView makeSegmentTab(String label, boolean selected, boolean urgentUnselected) {
        TextView tv = new TextView(host);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.08f);
        tv.setPadding(host.dp(6), host.dp(6), host.dp(6), host.dp(6));
        if (selected) {
            tv.setTextColor(HomeActivity.BG);
            tv.setBackground(host.rounded(host.ACCENT, 0, 8));
        } else if (urgentUnselected) {
            tv.setTextColor(host.ACCENT);
            tv.setBackground(host.rounded(host.ACCENT_DEEP, host.ACCENT, 8));
        } else {
            tv.setTextColor(HomeActivity.FG_SOFT);
            tv.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 8));
        }
        return tv;
    }

    // ---- ACTIVE Tab Pane ----------------------------------------------------

    private View buildActivePane(AgentJobModel.Snapshot snap) {
        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        // Intentionally NOT setting host.activeScrollView so the hardware wheel never traps here!

        LinearLayout list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);

        if (!snap.active.isEmpty()) {
            for (int i = 0; i < snap.active.size(); i++) {
                JSONObject job = snap.active.get(i);
                list.addView(buildActiveCard(job));
            }
            if (!snap.history.isEmpty()) {
                list.addView(buildCollapsedHistoryDrawer(snap, false));
            }
        } else {
            // No active jobs: spotlight the most recent completed/failed task + collapsed older tasks row
            JSONObject latest = snap.latestHistory();
            if (latest != null) {
                list.addView(buildLatestSpotlightCard(latest));
            }
            if (snap.history.size() > 1) {
                list.addView(buildCollapsedHistoryDrawer(snap, true));
            }
        }

        sv.addView(list);
        return sv;
    }

    /** Rich card for active tasks (awaiting_approval, awaiting_answer, running, queued). */
    private View buildActiveCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        String status = AgentJobModel.statusOf(job);
        String prompt = job.optString("prompt", "").trim();
        String preview = AgentJobModel.compactPreview(job);
        String source = AgentJobModel.shortSourceLabel(job);
        String age = AgentJobModel.formatRelativeTime(job);
        final JSONObject apr = job.optJSONObject("approval");
        final JSONObject qObj = job.optJSONObject("question");
        boolean needsApproval = "awaiting_approval".equals(status) && apr != null;
        boolean needsAnswer = "awaiting_answer".equals(status) && qObj != null;
        boolean attention = needsApproval || needsAnswer;
        boolean running = "running".equals(status);

        int cardBg = attention ? host.ACCENT_DEEP : HomeActivity.SURFACE;
        int cardBorder = (attention || running) ? host.ACCENT : HomeActivity.BORDER;

        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(host.rounded(cardBg, cardBorder, 12));
        card.setPadding(host.dp(11), host.dp(9), host.dp(11), host.dp(9));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = host.dp(7);
        card.setLayoutParams(clp);
        card.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.showAgentJobDetail(job);
        });

        // Header row: status pill + source/time
        card.addView(buildCardMetaRow(status, source, age));

        // Optional action/question callout for approval or question cards
        if (needsApproval) {
            String action = apr.optString("action", "").trim();
            if (!action.isEmpty() && !action.equalsIgnoreCase(prompt)) {
                TextView actTv = new TextView(host);
                actTv.setText(action);
                actTv.setTextColor(host.ACCENT);
                actTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                actTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                actTv.setMaxLines(1);
                actTv.setEllipsize(TextUtils.TruncateAt.END);
                actTv.setPadding(0, host.dp(5), 0, 0);
                card.addView(actTv);
            }
        } else if (needsAnswer) {
            String qPrompt = qObj.optString("prompt", "").trim();
            if (!qPrompt.isEmpty()) {
                TextView qTv = new TextView(host);
                qTv.setText(qPrompt);
                qTv.setTextColor(HomeActivity.FG);
                qTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                qTv.setTypeface(Typeface.DEFAULT_BOLD);
                qTv.setMaxLines(2);
                qTv.setEllipsize(TextUtils.TruncateAt.END);
                qTv.setLineSpacing(host.dp(1.5f), 1f);
                qTv.setPadding(0, host.dp(5), 0, 0);
                card.addView(qTv);
            }
        }

        // Main task prompt (capped cleanly so buttons never clip below the fold)
        if (!prompt.isEmpty() && !needsAnswer) {
            TextView title = new TextView(host);
            title.setText(prompt);
            title.setTextColor(HomeActivity.FG);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, attention ? 13.5f : 13f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setLineSpacing(host.dp(1.5f), 1f);
            title.setPadding(0, host.dp(4), 0, 0);
            card.addView(title);
        }

        // Compact live summary / log tail line
        if (!preview.isEmpty() && !preview.equals(prompt)) {
            TextView sub = new TextView(host);
            sub.setText(preview);
            sub.setTextColor(HomeActivity.FG_SOFT);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            sub.setMaxLines(attention ? 1 : 2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setLineSpacing(host.dp(1.5f), 1f);
            sub.setPadding(0, host.dp(3), 0, 0);
            card.addView(sub);
        }

        // Inline answer option buttons
        if (needsAnswer) {
            final String qId = qObj.optString("question_id", "");
            JSONArray opts = qObj.optJSONArray("options");
            String[] choices;
            if (opts != null && opts.length() > 0) {
                int n = Math.min(opts.length(), 3);
                choices = new String[n];
                for (int k = 0; k < n; k++) choices[k] = opts.optString(k, "OK");
            } else {
                choices = new String[]{ "YES", "NO" };
            }
            LinearLayout qBtns = new LinearLayout(host);
            qBtns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qlp.topMargin = host.dp(8);
            for (int k = 0; k < choices.length; k++) {
                final String ans = choices[k];
                if (k > 0) qBtns.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
                TextView btn = makeCompactBtn(ans.toUpperCase(),
                        k == 0 ? host.ACCENT : HomeActivity.SURFACE_HI,
                        k == 0 ? HomeActivity.BG : HomeActivity.FG);
                btn.setOnClickListener(v -> {
                    host.buzz(VibrationEffect.EFFECT_CLICK);
                    host.gateway.sendAgentAnswer(jobId, qId, ans);
                });
                qBtns.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            card.addView(qBtns, qlp);
        }

        // Inline PIN approval buttons (always visible without scrolling!)
        if (needsApproval) {
            final String approvalId = apr.optString("approval_id", "");
            LinearLayout btns = new LinearLayout(host);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = host.dp(8);

            TextView approve = makeCompactBtn("APPROVE · PIN", host.ACCENT, HomeActivity.BG);
            approve.setOnClickListener(v -> host.openAgentApproval(job));

            TextView reject = makeCompactBtn("REJECT", HomeActivity.SURFACE_HI, HomeActivity.REC_CORAL);
            reject.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.gateway.sendAgentApproval(jobId, approvalId, false, "");
            });

            btns.addView(approve, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.45f));
            btns.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
            btns.addView(reject, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(btns, blp);
        }

        return card;
    }

    /** Spotlight card shown on ACTIVE when queue is idle so the latest result is 1 glance away. */
    private View buildLatestSpotlightCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        String status = AgentJobModel.statusOf(job);
        String prompt = job.optString("prompt", "").trim();
        String preview = AgentJobModel.compactPreview(job);
        String source = AgentJobModel.shortSourceLabel(job);
        String age = AgentJobModel.formatRelativeTime(job);
        boolean issue = AgentJobModel.isIssueStatus(status);

        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(host.rounded(HomeActivity.SURFACE, issue ? CORAL_BORDER : HomeActivity.BORDER, 12));
        card.setPadding(host.dp(11), host.dp(9), host.dp(11), host.dp(9));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = host.dp(7);
        card.setLayoutParams(clp);
        card.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.showAgentJobDetail(job);
        });

        // Micro-label "LATEST RESULT" + status pill + time
        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(makeStatusPill(status));

        TextView latestTag = new TextView(host);
        String tagTxt = "  LATEST" + (!source.isEmpty() ? " · " + source : "");
        latestTag.setText(tagTxt);
        latestTag.setTextColor(HomeActivity.DIM);
        latestTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
        latestTag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        latestTag.setLetterSpacing(0.08f);
        latestTag.setSingleLine(true);
        latestTag.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(latestTag, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!age.isEmpty()) {
            TextView ageTv = new TextView(host);
            ageTv.setText(age);
            ageTv.setTextColor(HomeActivity.DIM);
            ageTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            ageTv.setTypeface(Typeface.MONOSPACE);
            top.addView(ageTv);
        }
        card.addView(top);

        TextView title = new TextView(host);
        title.setText(prompt.isEmpty() ? "(Untitled task)" : prompt);
        title.setTextColor(HomeActivity.FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(host.dp(1.5f), 1f);
        title.setPadding(0, host.dp(6), 0, 0);
        card.addView(title);

        if (!preview.isEmpty()) {
            TextView sub = new TextView(host);
            sub.setText(preview);
            sub.setTextColor(HomeActivity.FG_SOFT);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sub.setMaxLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setLineSpacing(host.dp(1.5f), 1f);
            sub.setPadding(0, host.dp(4), 0, 0);
            card.addView(sub);
        }

        // Quick action bar inside the spotlight card
        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = host.dp(9);

        TextView openBtn = makeCompactBtn("DETAILS", HomeActivity.SURFACE_HI, HomeActivity.FG);
        openBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.showAgentJobDetail(job);
        });
        actions.addView(openBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));

        if (issue) {
            TextView retryBtn = makeCompactBtn("↻ RETRY", host.ACCENT, HomeActivity.BG);
            retryBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.gateway.sendAgentRetry(jobId);
                host.showToastHud("RETRY QUEUED");
            });
            actions.addView(retryBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            TextView readBtn = makeCompactBtn("▶ READ", host.ACCENT, HomeActivity.BG);
            readBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                String full = job.optString("result_full", "");
                String speak = !full.isEmpty() ? full.substring(0, Math.min(full.length(), 600)) : preview;
                String vaultNote = job.optString("vault_note", "");
                host.replayCardAudio(new CardStore.Card("agents", status.toUpperCase(), speak, vaultNote));
            });
            actions.addView(readBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        card.addView(actions, alp);
        return card;
    }

    /** Single collapsed summary row that jumps straight into the HISTORY tab. */
    private View buildCollapsedHistoryDrawer(AgentJobModel.Snapshot snap, boolean excludeLatest) {
        int count = excludeLatest ? Math.max(0, snap.history.size() - 1) : snap.history.size();
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 10));
        row.setPadding(host.dp(11), host.dp(9), host.dp(11), host.dp(9));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = host.dp(4);
        row.setLayoutParams(rlp);

        TextView label = new TextView(host);
        String summary = (excludeLatest ? "OLDER TASKS (" : "PAST TASKS (") + count + ")";
        if (snap.issueCount > 0) summary += " · " + snap.issueCount + " ERR";
        label.setText(summary);
        label.setTextColor(HomeActivity.FG_SOFT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        label.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        label.setLetterSpacing(0.08f);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView go = new TextView(host);
        go.setText("BROWSE ›");
        go.setTextColor(host.ACCENT);
        go.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        go.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        go.setLetterSpacing(0.08f);
        row.addView(go);

        row.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            if (host.sound != null) host.sound.playWheelTick();
            activeTab = AgentJobModel.TAB_HISTORY;
            historyFilter = AgentJobModel.FILTER_ALL;
            historyPage = 0;
            host.renderHero();
        });
        return row;
    }

    // ---- HISTORY Tab Pane (Filtered + Date-Grouped + Paginated) -------------

    private View buildHistoryPane(AgentJobModel.Snapshot snap) {
        LinearLayout wrap = new LinearLayout(host);
        wrap.setOrientation(LinearLayout.VERTICAL);

        List<JSONObject> filtered = AgentJobModel.filterHistory(snap.history, historyFilter);
        int totalPages = AgentJobModel.pageCount(filtered.size(), AgentJobModel.HISTORY_PAGE_SIZE);
        historyPage = AgentJobModel.clampPage(historyPage, filtered.size(), AgentJobModel.HISTORY_PAGE_SIZE);
        List<JSONObject> pageItems = AgentJobModel.pageSlice(filtered, historyPage, AgentJobModel.HISTORY_PAGE_SIZE);

        // Slim History Toolbar: Filter chips (ALL / OK / ERR) + Quick-Jump Pager (‹ 1/4 ›)
        wrap.addView(buildHistoryToolbar(snap, totalPages));

        if (filtered.isEmpty()) {
            LinearLayout empty = new LinearLayout(host);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER);

            TextView msg = new TextView(host);
            if (snap.history.isEmpty()) {
                msg.setText("No finished tasks yet.");
            } else if (AgentJobModel.FILTER_ISSUES.equals(historyFilter)) {
                msg.setText("No failed or paused tasks.");
            } else {
                msg.setText("No completed tasks yet.");
            }
            msg.setTextColor(HomeActivity.DIM);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            msg.setGravity(Gravity.CENTER);
            empty.addView(msg);

            if (!AgentJobModel.FILTER_ALL.equals(historyFilter) && !snap.history.isEmpty()) {
                TextView reset = makeCompactBtn("SHOW ALL (" + snap.history.size() + ")",
                        HomeActivity.SURFACE, host.ACCENT);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = host.dp(10);
                reset.setOnClickListener(v -> {
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    historyFilter = AgentJobModel.FILTER_ALL;
                    historyPage = 0;
                    host.renderHero();
                });
                empty.addView(reset, rlp);
            }

            wrap.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return wrap;
        }

        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        // Never assigned to host.activeScrollView — wheel always switches pages cleanly.

        LinearLayout list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);

        long nowMs = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        String lastBucket = "";

        for (int i = 0; i < pageItems.size(); i++) {
            JSONObject job = pageItems.get(i);
            String bucket = AgentJobModel.dateBucket(job, nowMs, zone);
            if (!bucket.equals(lastBucket)) {
                lastBucket = bucket;
                TextView grp = new TextView(host);
                grp.setText(bucket);
                grp.setTextColor(HomeActivity.DIM);
                grp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
                grp.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                grp.setLetterSpacing(0.14f);
                grp.setPadding(host.dp(2), i == 0 ? 0 : host.dp(3), 0, host.dp(3));
                list.addView(grp);
            }
            list.addView(buildCompactHistoryRow(job));
        }

        sv.addView(list);
        wrap.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return wrap;
    }

    private View buildHistoryToolbar(AgentJobModel.Snapshot snap, final int totalPages) {
        LinearLayout bar = new LinearLayout(host);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = host.dp(6);
        bar.setLayoutParams(blp);

        // Mini filter pills: ALL / OK / ERR
        bar.addView(makeFilterChip("ALL", AgentJobModel.FILTER_ALL, host.ACCENT));
        bar.addView(new View(host), new LinearLayout.LayoutParams(host.dp(4), 1));
        bar.addView(makeFilterChip("OK", AgentJobModel.FILTER_DONE, HomeActivity.OK_GREEN));
        bar.addView(new View(host), new LinearLayout.LayoutParams(host.dp(4), 1));
        String errLbl = snap.issueCount > 0 ? ("ERR·" + snap.issueCount) : "ERR";
        bar.addView(makeFilterChip(errLbl, AgentJobModel.FILTER_ISSUES, HomeActivity.REC_CORAL));

        bar.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));

        // Quick-jump pager: ‹ 1/4 › (tap counter on page > 1 to jump back to page 1)
        if (totalPages > 1) {
            boolean canPrev = historyPage > 0;
            boolean canNext = historyPage < totalPages - 1;

            TextView prev = makePagerBtn("‹", canPrev);
            prev.setOnClickListener(v -> {
                if (historyPage > 0) {
                    historyPage--;
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    if (host.sound != null) host.sound.playWheelTick();
                    host.renderHero();
                }
            });

            TextView pageLbl = new TextView(host);
            pageLbl.setText((historyPage + 1) + "/" + totalPages);
            pageLbl.setTextColor(historyPage > 0 ? host.ACCENT : HomeActivity.FG_SOFT);
            pageLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            pageLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pageLbl.setPadding(host.dp(5), host.dp(4), host.dp(5), host.dp(4));
            pageLbl.setOnClickListener(v -> {
                if (historyPage > 0) {
                    historyPage = 0;
                    host.buzz(VibrationEffect.EFFECT_CLICK);
                    host.showToastHud("LATEST PAGE");
                    host.renderHero();
                }
            });

            TextView next = makePagerBtn("›", canNext);
            next.setOnClickListener(v -> {
                if (historyPage < totalPages - 1) {
                    historyPage++;
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    if (host.sound != null) host.sound.playWheelTick();
                    host.renderHero();
                }
            });

            bar.addView(prev);
            bar.addView(pageLbl);
            bar.addView(next);
        }

        return bar;
    }

    private TextView makeFilterChip(String label, final String key, int selectedColor) {
        boolean active = key.equals(historyFilter);
        TextView tv = new TextView(host);
        tv.setText(label);
        tv.setTextColor(active ? HomeActivity.BG : HomeActivity.DIM);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.06f);
        tv.setPadding(host.dp(7), host.dp(4), host.dp(7), host.dp(4));
        tv.setBackground(host.rounded(active ? selectedColor : HomeActivity.SURFACE,
                active ? 0 : HomeActivity.BORDER, 6));
        tv.setOnClickListener(v -> {
            if (!key.equals(historyFilter)) {
                historyFilter = key;
                historyPage = 0;
                host.buzz(VibrationEffect.EFFECT_TICK);
                if (host.sound != null) host.sound.playWheelTick();
                host.renderHero();
            }
        });
        return tv;
    }

    private TextView makePagerBtn(String glyph, boolean enabled) {
        TextView tv = new TextView(host);
        tv.setText(glyph);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(enabled ? HomeActivity.FG : HomeActivity.BORDER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setPadding(host.dp(7), host.dp(1), host.dp(7), host.dp(2));
        tv.setBackground(host.rounded(HomeActivity.SURFACE, enabled ? HomeActivity.BORDER : 0, 6));
        return tv;
    }

    /** Sleek compact row for finished tasks (~48dp tall so 3 rows fit cleanly without scrolling). */
    private View buildCompactHistoryRow(final JSONObject job) {
        String status = AgentJobModel.statusOf(job);
        String prompt = job.optString("prompt", "").trim();
        String preview = AgentJobModel.compactPreview(job);
        String source = AgentJobModel.shortSourceLabel(job);
        String age = AgentJobModel.formatRelativeTime(job);
        boolean failed = "failed".equals(status);
        boolean interrupted = "interrupted".equals(status);

        int glyphColor = HomeActivity.OK_GREEN;
        String glyph = "✓";
        if (failed) {
            glyphColor = HomeActivity.REC_CORAL;
            glyph = "✕";
        } else if (interrupted) {
            glyphColor = host.ACCENT;
            glyph = "⚠";
        }

        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(host.rounded(HomeActivity.SURFACE, failed ? CORAL_BORDER : HomeActivity.BORDER, 10));
        card.setPadding(host.dp(10), host.dp(7), host.dp(10), host.dp(7));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = host.dp(5);
        card.setLayoutParams(clp);
        card.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.showAgentJobDetail(job);
        });

        // Top line: status glyph + single-line prompt + relative age
        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView icon = new TextView(host);
        icon.setText(glyph);
        icon.setTextColor(glyphColor);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        icon.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        icon.setPadding(0, 0, host.dp(6), 0);
        top.addView(icon);

        TextView title = new TextView(host);
        title.setText(prompt.isEmpty() ? "(Untitled task)" : prompt);
        title.setTextColor(HomeActivity.FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!age.isEmpty()) {
            TextView ageTv = new TextView(host);
            ageTv.setText(age);
            ageTv.setTextColor(HomeActivity.DIM);
            ageTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
            ageTv.setTypeface(Typeface.MONOSPACE);
            ageTv.setPadding(host.dp(6), 0, 0, 0);
            top.addView(ageTv);
        }
        card.addView(top);

        // Bottom line: compact workspace/summary preview + chevron
        LinearLayout bot = new LinearLayout(host);
        bot.setOrientation(LinearLayout.HORIZONTAL);
        bot.setGravity(Gravity.CENTER_VERTICAL);
        bot.setPadding(host.dp(17), host.dp(2), 0, 0);

        String subTxt = preview;
        if (!source.isEmpty()) {
            subTxt = subTxt.isEmpty() ? source : (source + " · " + subTxt);
        }
        if (subTxt.isEmpty()) {
            subTxt = status.replace('_', ' ').toUpperCase();
        }

        TextView sub = new TextView(host);
        sub.setText(subTxt);
        sub.setTextColor(HomeActivity.DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        bot.addView(sub, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = new TextView(host);
        chev.setText("›");
        chev.setTextColor(HomeActivity.DIM);
        chev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        chev.setPadding(host.dp(6), 0, 0, 0);
        bot.addView(chev);

        card.addView(bot);
        return card;
    }

    // ---- Shared UI atoms ----------------------------------------------------

    private View buildCardMetaRow(String status, String source, String age) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        row.addView(makeStatusPill(status));

        TextView src = new TextView(host);
        src.setText(source.isEmpty() ? "" : ("  " + source));
        src.setTextColor(HomeActivity.FG_SOFT);
        src.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        src.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        src.setLetterSpacing(0.08f);
        src.setSingleLine(true);
        src.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(src, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!age.isEmpty()) {
            TextView ageTv = new TextView(host);
            ageTv.setText(age);
            ageTv.setTextColor(HomeActivity.DIM);
            ageTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            ageTv.setTypeface(Typeface.MONOSPACE);
            row.addView(ageTv);
        }
        return row;
    }

    private TextView makeStatusPill(String status) {
        String label;
        int fg;
        int bg;
        if ("awaiting_approval".equals(status)) {
            label = "● PIN REQUIRED";
            fg = HomeActivity.BG;
            bg = host.ACCENT;
        } else if ("awaiting_answer".equals(status)) {
            label = "● REPLY NEEDED";
            fg = HomeActivity.BG;
            bg = host.ACCENT;
        } else if ("running".equals(status)) {
            label = "◉ RUNNING";
            fg = host.ACCENT;
            bg = host.ACCENT_DEEP;
        } else if ("queued".equals(status)) {
            label = "◌ QUEUED";
            fg = HomeActivity.FG_SOFT;
            bg = HomeActivity.SURFACE_HI;
        } else if ("done".equals(status)) {
            label = "✓ DONE";
            fg = HomeActivity.OK_GREEN;
            bg = GREEN_PILL_BG;
        } else if ("failed".equals(status)) {
            label = "✕ FAILED";
            fg = HomeActivity.REC_CORAL;
            bg = CORAL_PILL_BG;
        } else if ("interrupted".equals(status)) {
            label = "⚠ PAUSED";
            fg = host.ACCENT;
            bg = host.ACCENT_DEEP;
        } else {
            label = status.replace('_', ' ').toUpperCase();
            fg = HomeActivity.FG_SOFT;
            bg = HomeActivity.SURFACE_HI;
        }

        TextView pill = new TextView(host);
        pill.setText(label);
        pill.setTextColor(fg);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
        pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pill.setLetterSpacing(0.08f);
        pill.setPadding(host.dp(7), host.dp(2.5f), host.dp(7), host.dp(2.5f));
        pill.setBackground(host.rounded(bg, 0, 6));
        return pill;
    }

    private TextView makeCompactBtn(String label, int fill, int textColor) {
        TextView b = new TextView(host);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setLetterSpacing(0.09f);
        b.setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(8));
        b.setBackground(host.rounded(fill, fill == HomeActivity.SURFACE ? HomeActivity.BORDER : 0, 8));
        return b;
    }
}
