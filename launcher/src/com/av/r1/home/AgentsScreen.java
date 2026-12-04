package com.av.r1.home;

import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The AGENTS mode screen: the Mac bridge status and agent mission cards.
 * Built fresh on each render; reads and writes the activity's state through {@code host}.
 */
final class AgentsScreen {
    private final HomeActivity host;

    AgentsScreen(HomeActivity host) {
        this.host = host;
    }

    View build() {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(16), host.dp(4), host.dp(24), host.dp(6));

        TextView bridgePill = new TextView(host);
        bridgePill.setText(host.bridgeOnline ? "◆ MAC BRIDGE ONLINE" : "◇ MAC SLEEPING · VPS QUEUE");
        bridgePill.setTextColor(host.bridgeOnline ? HomeActivity.OK_GREEN : host.ACCENT);
        bridgePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        bridgePill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bridgePill.setLetterSpacing(0.12f);
        bridgePill.setPadding(0, 0, 0, host.dp(6));
        col.addView(bridgePill);

        // Live 3D Working Muse Charm wearing over-ear headphones + typing on silver laptop (Image 4!)
        MusePlush3DView workMuse = host.obtainHeroPlush();
        if (host.config != null) workMuse.setOutfitIndex(host.config.getEdisonOutfit());
        workMuse.setThemeAccentColor(host.ACCENT);
        workMuse.setActivityProp(MusePlush3DView.PROP_LAPTOP);
        workMuse.setState("idle");
        workMuse.setInteractionListener(bigJump -> host.ui.post(() -> {
            host.buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (host.sound != null) host.sound.playWheelTick();
        }));
        host.activePlushAvatar = workMuse;
        LinearLayout.LayoutParams wmlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(156));
        wmlp.bottomMargin = host.dp(6);
        col.addView(workMuse, wmlp);

        if (!"idle".equals(host.turnState)) {
            host.activeVis = new InstrumentVisualizerView(host);
            host.activeVis.setState(host.turnState);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, host.dp(34));
            vlp.bottomMargin = host.dp(8);
            col.addView(host.activeVis, vlp);
        }

        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        host.activeScrollView = sv;
        LinearLayout list = new LinearLayout(host);
        list.setOrientation(LinearLayout.VERTICAL);

        if (host.agentJobs.length() == 0) {
            TextView empty = new TextView(host);
            empty.setText("No tasks in queue.\n\nHold the side button to voice a coding or research task. High-impact actions pause here for your 4-digit PIN.");
            empty.setTextColor(HomeActivity.DIM);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            empty.setLineSpacing(host.dp(4), 1f);
            empty.setPadding(0, host.dp(20), 0, 0);
            list.addView(empty);
        } else {
            for (int i = 0; i < host.agentJobs.length(); i++) {
                JSONObject job = host.agentJobs.optJSONObject(i);
                if (job != null) list.addView(buildAgentMissionCard(job));
            }
        }

        sv.addView(list);
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private View buildAgentMissionCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        String status = job.optString("status", "queued");
        String prompt = job.optString("prompt", "");
        String summary = job.optString("summary", "");
        String worker = job.optString("worker", "");
        String wsName = job.optString("workspace", "");
        final JSONObject apr = job.optJSONObject("approval");
        final JSONObject qObj = job.optJSONObject("question");
        boolean needsApproval = "awaiting_approval".equals(status) && apr != null;
        boolean needsAnswer = "awaiting_answer".equals(status) && qObj != null;

        int railColor = HomeActivity.DIM;
        if ("done".equals(status)) railColor = HomeActivity.OK_GREEN;
        else if (needsApproval || needsAnswer || "running".equals(status)) railColor = host.ACCENT;
        else if ("failed".equals(status) || "interrupted".equals(status)) railColor = HomeActivity.REC_CORAL;

        LinearLayout outer = new LinearLayout(host);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setBackground(host.rounded(HomeActivity.SURFACE, (needsApproval || needsAnswer) ? host.ACCENT : HomeActivity.BORDER, 10));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.bottomMargin = host.dp(8);
        outer.setLayoutParams(olp);
        outer.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.showAgentJobDetail(job);
        });

        View rail = new View(host);
        rail.setBackgroundColor(railColor);
        outer.addView(rail, new LinearLayout.LayoutParams(host.dp(3), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout inner = new LinearLayout(host);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(host.dp(11), host.dp(10), host.dp(11), host.dp(10));

        TextView head = new TextView(host);
        String headTxt = status.replace('_', ' ').toUpperCase();
        if (!wsName.isEmpty()) headTxt += " · " + wsName.toUpperCase();
        else if (!worker.isEmpty() && !"default".equals(worker)) headTxt += " · " + worker.toUpperCase();
        head.setText(headTxt);
        head.setTextColor(railColor);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        head.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        head.setLetterSpacing(0.12f);

        TextView title = new TextView(host);
        title.setText(prompt);
        title.setTextColor(HomeActivity.FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setLineSpacing(host.dp(2), 1f);
        title.setPadding(0, host.dp(3), 0, host.dp(3));

        TextView sub = new TextView(host);
        sub.setText(summary);
        sub.setTextColor(HomeActivity.DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        sub.setLineSpacing(host.dp(2), 1f);

        inner.addView(head);
        inner.addView(title);
        inner.addView(sub);

        if (needsAnswer) {
            final String qId = qObj.optString("question_id", "");
            JSONArray opts = qObj.optJSONArray("options");
            LinearLayout qBtns = new LinearLayout(host);
            qBtns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qlp.topMargin = host.dp(8);
            String[] choices;
            if (opts != null && opts.length() > 0) {
                int n = Math.min(opts.length(), 3);
                choices = new String[n];
                for (int k = 0; k < n; k++) choices[k] = opts.optString(k, "OK");
            } else {
                choices = new String[]{ "YES", "NO" };
            }
            for (int k = 0; k < choices.length; k++) {
                final String ans = choices[k];
                if (k > 0) qBtns.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
                TextView btn = host.makeActionBtn(ans.toUpperCase(), k == 0 ? host.ACCENT : HomeActivity.SURFACE_HI, k == 0 ? HomeActivity.BG : HomeActivity.FG);
                btn.setOnClickListener(v -> {
                    host.buzz(VibrationEffect.EFFECT_CLICK);
                    host.gateway.sendAgentAnswer(jobId, qId, ans);
                });
                qBtns.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            inner.addView(qBtns, qlp);
        }

        if (needsApproval) {
            final String approvalId = apr.optString("approval_id", "");
            final String action = apr.optString("action", "Approve action");

            LinearLayout btns = new LinearLayout(host);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = host.dp(10);

            TextView approve = host.makeActionBtn("APPROVE · PIN", host.ACCENT, HomeActivity.BG);
            approve.setOnClickListener(v -> host.openAgentApproval(job));

            TextView reject = host.makeActionBtn("REJECT", HomeActivity.SURFACE_HI, HomeActivity.REC_CORAL);
            reject.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.gateway.sendAgentApproval(jobId, approvalId, false, "");
            });

            btns.addView(approve, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
            btns.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
            btns.addView(reject, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            inner.addView(btns, blp);
        }

        outer.addView(inner, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return outer;
    }
}
