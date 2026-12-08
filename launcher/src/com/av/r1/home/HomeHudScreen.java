package com.av.r1.home;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Surface 1 (HOME): Living Jarvis Core hero + contextual Ambient Glance Strip.
 * Built fresh on each render; reads and writes activity state through {@code h}.
 */
final class HomeHudScreen {
    private static final int OBSIDIAN = 0xFF07090D;
    private static final int GLASS = 0xFF11151C;
    private static final int GLASS_HI = 0xFF161C26;
    private static final int BORDER = 0xFF1E2633;
    private static final int IVORY = 0xFFF2F5F9;
    private static final int SLATE = 0xFF8B96A8;
    private static final int EMERALD = 0xFF34D399;
    private static final int EMERALD_BG = 0xFF0E221D;
    private static final int EMERALD_BORDER = 0xFF1D4A3B;
    private static final int AMBER = 0xFFF59E0B;
    private static final int AMBER_BG = 0xFF241B0B;
    private static final int AMBER_BORDER = 0xFF5C4212;
    private static final int CORAL = 0xFFFB7185;
    private static final int CORAL_BG = 0xFF261219;
    private static final int CORAL_BORDER = 0xFF5A2331;

    private HomeHudScreen() { }

    static View build(final HomeActivity h, int w) {
        LinearLayout root = new LinearLayout(h);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(h.dp(12), h.dp(2), h.dp(18), h.dp(8));

        final HudStateModel hud = h.getHudState();
        final String turnState = h.turnState != null ? h.turnState : "idle";
        final boolean busy = !"idle".equals(turnState);

        // ---- Top ~50%: Living Jarvis Core + live status pill ----
        View avatar = h.createActiveAvatarView(turnState, () -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            if (h.activePresence != null) h.activePresence.triggerWakeRipple();
            if (h.activeMuseAvatar != null) h.activeMuseAvatar.triggerPetBounce();
            if (h.activePlushAvatar != null) h.activePlushAvatar.triggerPoke();
        });
        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h.dp(136));
        avatarLp.topMargin = h.dp(2);
        root.addView(avatar, avatarLp);

        // While Jarvis speaks, and for a reading pause after, the lower half is closed captions:
        // large text that follows the voice. The glance strip returns when they leave.
        if (h.captions.wantsHomePanel()) {
            CaptionView panel = CaptionView.panel(h);
            panel.setOnTap(() -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.switchToSurface("stream");
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            plp.topMargin = h.dp(6);
            root.addView(panel, plp);
            h.captions.bindInline(panel.painter(), null, panel);
            return root;
        }

        // Subtle 1-line live status / greeting pill directly under core
        LinearLayout statusPill = new LinearLayout(h);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER);
        statusPill.setPadding(h.dp(10), h.dp(5), h.dp(10), h.dp(5));

        String statusText;
        int statusColor;
        int pillFill;
        int pillStroke;

        if ("listening".equals(turnState)) {
            statusText = !isEmpty(h.liveTranscript)
                    ? ("● " + h.liveTranscript)
                    : "● LISTENING…";
            statusColor = CORAL;
            pillFill = CORAL_BG;
            pillStroke = CORAL_BORDER;
        } else if ("thinking".equals(turnState)) {
            statusText = !isEmpty(h.activeToolLabel)
                    ? ("◉ " + h.activeToolLabel.toUpperCase())
                    : (!isEmpty(h.liveTranscript) ? ("THINKING · " + h.liveTranscript) : "◉ THINKING…");
            statusColor = h.ACCENT;
            pillFill = GLASS_HI;
            pillStroke = h.ACCENT;
        } else if ("speaking".equals(turnState)) {
            String spoken = oneLine(MarkdownText.plain(h.captions.text())); // captions are off: one-line preview
            statusText = !spoken.isEmpty() ? ("▶ " + spoken) : "▶ SPEAKING…";
            statusColor = EMERALD;
            pillFill = EMERALD_BG;
            pillStroke = EMERALD_BORDER;
        } else if (!h.isOnline()) {
            statusText = "○ OFFLINE · CONNECTING";
            statusColor = CORAL;
            pillFill = CORAL_BG;
            pillStroke = CORAL_BORDER;
        } else if (h.isAwakeSession()) {
            statusText = "● AWAKE · LISTENING";
            statusColor = EMERALD;
            pillFill = EMERALD_BG;
            pillStroke = EMERALD_BORDER;
        } else if (hud != null && hud.loaded && !isEmpty(hud.greeting)) {
            statusText = "JARVIS · " + hud.greeting.toUpperCase();
            statusColor = SLATE;
            pillFill = GLASS;
            pillStroke = BORDER;
        } else {
            statusText = "JARVIS · READY";
            statusColor = SLATE;
            pillFill = GLASS;
            pillStroke = BORDER;
        }

        statusPill.setBackground(h.rounded(pillFill, pillStroke, 14));
        TextView statusTv = mono(h, statusText, 10f, statusColor, true);
        statusTv.setSingleLine(true);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusTv.setGravity(Gravity.CENTER);
        statusPill.addView(statusTv);
        if (h.isOnline() && h.isAwakeSession() && !busy) {
            breathe(statusPill); // gentle 0.6→1 alpha breath while the follow-up window is open
        }
        if ("speaking".equals(turnState) || "thinking".equals(turnState)) {
            statusPill.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.switchToSurface("stream");
            });
        }
        if ("listening".equals(turnState)) {
            h.liveSubTv = statusTv;
        }

        // A true pill: hugs its text and centers under the core (long text still ellipsizes).
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        splp.gravity = Gravity.CENTER_HORIZONTAL;
        splp.topMargin = h.dp(4);
        splp.bottomMargin = h.dp(8);
        statusPill.setMinimumHeight(h.dp(26));
        root.addView(statusPill, splp);

        // ---- Bottom ~50%: Ambient Glance Strip ----
        LinearLayout glance = new LinearLayout(h);
        glance.setOrientation(LinearLayout.VERTICAL);

        int pendingApprovals = Math.max(
                hud != null ? hud.pendingApprovals : 0,
                h.pendingApprovalCount());

        // 1) Alert or Active Focus strip (highest urgency)
        if (pendingApprovals > 0) {
            glance.addView(buildAlertStrip(h, pendingApprovals));
        } else if (hud != null && hud.focus != null) {
            glance.addView(buildFocusStrip(h, hud.focus));
        } else if (hud != null && hud.timers != null && !hud.timers.isEmpty()) {
            glance.addView(buildTimerStrip(h, hud.timers.get(0).label, hud.timers.get(0).fireAtMs));
        } else if (h.timerManager != null && h.timerManager.getSoonest() != null) {
            TimerManager.TimerItem local = h.timerManager.getSoonest();
            glance.addView(buildTimerStrip(h, local.label, local.fireAtMs));
        }

        // 2) Priority Task / Briefing Glass Card
        glance.addView(buildPrimaryCard(h, hud, busy));

        // Flexible spacer pushes quick-action pill row cleanly to bottom edge
        glance.addView(new View(h), new LinearLayout.LayoutParams(1, 0, 1f));

        // 3) Quick Action Pill Row (3 compact glass pills, 36dp+ height)
        glance.addView(buildQuickActionRow(h));

        root.addView(glance, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private static View buildAlertStrip(final HomeActivity h, int count) {
        LinearLayout strip = new LinearLayout(h);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackground(h.rounded(AMBER_BG, AMBER, 10));
        strip.setPadding(h.dp(10), h.dp(7), h.dp(10), h.dp(7));
        strip.setMinimumHeight(h.dp(36));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(6);
        strip.setLayoutParams(lp);

        String label = count == 1
                ? "! PIN REQUIRED · TAP TO APPROVE"
                : ("! " + count + " PIN APPROVALS · TAP TO REVIEW");
        TextView tv = mono(h, label, 10f, AMBER, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = mono(h, "›", 13f, AMBER, true);
        chev.setPadding(h.dp(6), 0, 0, 0);
        strip.addView(chev);

        strip.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.switchToSurface("agents");
        });
        return strip;
    }

    private static View buildFocusStrip(final HomeActivity h, final HudStateModel.HudFocus focus) {
        LinearLayout strip = new LinearLayout(h);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackground(h.rounded(h.ACCENT_DEEP, h.ACCENT, 10));
        strip.setPadding(h.dp(10), h.dp(6), h.dp(8), h.dp(6));
        strip.setMinimumHeight(h.dp(36));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(6);
        strip.setLayoutParams(lp);

        String lbl = isEmpty(focus.label) ? "DEEP WORK" : focus.label.toUpperCase();
        TextView tv = mono(h, "◉ FOCUS · " + lbl, 10f, IVORY, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Live countdown in its own slot so a long label can never truncate the time.
        TextView remTv = mono(h, "", 11f, h.ACCENT, true);
        remTv.setLetterSpacing(0.04f);
        remTv.setPadding(h.dp(6), 0, 0, 0);
        bindCountdown(remTv, focus.endsAtMs);
        strip.addView(remTv);

        TextView stop = mono(h, "STOP", 10f, OBSIDIAN, true);
        stop.setBackground(h.rounded(h.ACCENT, 0, 8));
        stop.setPadding(h.dp(9), h.dp(5), h.dp(9), h.dp(5));
        stop.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.sendHudAction("stop_focus", focus.id);
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMarginStart(h.dp(6));
        strip.addView(stop, slp);
        return strip;
    }

    private static View buildTimerStrip(final HomeActivity h, String label, long fireAtMs) {
        LinearLayout strip = new LinearLayout(h);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackground(h.rounded(GLASS_HI, BORDER, 10));
        strip.setPadding(h.dp(10), h.dp(6), h.dp(10), h.dp(6));
        strip.setMinimumHeight(h.dp(36));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(6);
        strip.setLayoutParams(lp);

        String lbl = isEmpty(label) ? "TIMER" : label.toUpperCase();
        TextView tv = mono(h, "⏱ " + lbl, 10f, IVORY, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView remTv = mono(h, "", 11f, h.ACCENT, true);
        remTv.setLetterSpacing(0.04f);
        remTv.setPadding(h.dp(6), 0, 0, 0);
        bindCountdown(remTv, fireAtMs);
        strip.addView(remTv);
        return strip;
    }

    private static View buildPrimaryCard(final HomeActivity h, final HudStateModel hud, boolean busy) {
        // Proactive push message takes top card priority when idle
        if (!busy && !isEmpty(h.proactiveMessage)) {
            LinearLayout card = glassCard(h, GLASS_HI, h.ACCENT);
            String tag = isEmpty(h.proactiveTag) ? "JARVIS BRIEF" : h.proactiveTag.toUpperCase();
            card.addView(mono(h, "✦ " + tag, 10f, h.ACCENT, true));

            TextView body = sans(h, "", 14f, IVORY, true);
            body.setText(MarkdownSpan.format(h.proactiveMessage, h.ACCENT));
            body.setMaxLines(2);
            body.setEllipsize(TextUtils.TruncateAt.END);
            body.setPadding(0, h.dp(4), 0, 0);
            card.addView(body);

            card.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.switchToSurface("stream");
            });
            return card;
        }

        // Next open priority task (1-tap checkbox)
        HudStateModel.HudTask topTask = findTopOpenTask(hud);
        if (hud != null && hud.loaded && topTask != null) {
            final HudStateModel.HudTask task = topTask;
            LinearLayout card = glassCard(h, GLASS, BORDER);
            card.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.setLifeTab(1);
                h.switchToSurface("life");
            });

            // Header row: PRIORITY + open count
            LinearLayout hdr = new LinearLayout(h);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            int pColor = task.priority == 1 ? CORAL : (task.priority == 2 ? h.ACCENT : SLATE);
            String kicker = task.priority == 1 ? "● TOP PRIORITY" : "● NEXT TASK";
            hdr.addView(mono(h, kicker, 10f, pColor, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (hud.openTaskCount > 1) {
                hdr.addView(mono(h, hud.openTaskCount + " OPEN ›", 10f, SLATE, false));
            }
            card.addView(hdr);

            // Task row with 1-tap checkbox
            LinearLayout row = new LinearLayout(h);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, h.dp(5), 0, 0);

            TextView check = new TextView(h);
            check.setText(task.done ? "☑" : "☐");
            check.setTextColor(task.done ? EMERALD : h.ACCENT);
            check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
            check.setGravity(Gravity.CENTER);
            check.setPadding(h.dp(2), h.dp(2), h.dp(10), h.dp(2));
            check.setMinimumWidth(h.dp(36));
            check.setMinimumHeight(h.dp(36));
            check.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                if (h.sound != null) h.sound.playWheelTick();
                h.sendHudAction("toggle_task", task.id);
            });
            row.addView(check);

            LinearLayout textCol = new LinearLayout(h);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView title = sans(h, MarkdownText.plain(task.title), 14f, task.done ? SLATE : IVORY, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            if (task.done) {
                title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            }
            textCol.addView(title);

            if (!isEmpty(task.dueLabel) || !isEmpty(task.project)) {
                String meta = !isEmpty(task.dueLabel) && !isEmpty(task.project)
                        ? (task.dueLabel + " · " + task.project)
                        : (!isEmpty(task.dueLabel) ? task.dueLabel : task.project);
                TextView mt = mono(h, meta.toUpperCase(), 9.5f, SLATE, false);
                mt.setSingleLine(true);
                mt.setEllipsize(TextUtils.TruncateAt.END);
                mt.setPadding(0, h.dp(2), 0, 0);
                textCol.addView(mt);
            }
            row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(row);
            return card;
        }

        // Headline or Proactive Insight card when no open tasks
        if (hud != null && hud.loaded && (!isEmpty(hud.headline) || (hud.insight != null && !isEmpty(hud.insight.title)))) {
            LinearLayout card = glassCard(h, GLASS, BORDER);
            String kicker = (hud.insight != null && !isEmpty(hud.insight.kind))
                    ? ("✦ " + hud.insight.kind.toUpperCase())
                    : "✦ DAILY BRIEFING";
            String titleStr = (hud.insight != null && !isEmpty(hud.insight.title))
                    ? hud.insight.title
                    : hud.headline;
            String subStr = (hud.insight != null && !isEmpty(hud.insight.body))
                    ? hud.insight.body
                    : hud.briefingSummary;

            card.addView(mono(h, kicker, 10f, h.ACCENT, true));
            TextView title = sans(h, "", 14f, IVORY, true);
            title.setText(MarkdownSpan.format(titleStr, h.ACCENT));
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(0, h.dp(4), 0, 0);
            card.addView(title);

            if (!isEmpty(subStr)) {
                TextView sub = sans(h, oneLine(MarkdownText.plain(subStr)), 12f, SLATE, false);
                sub.setMaxLines(2);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                sub.setPadding(0, h.dp(3), 0, 0);
                card.addView(sub);
            }
            card.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.setLifeTab(0);
                h.switchToSurface("life");
            });
            return card;
        }

        // Graceful fallback when offline / HUD not loaded yet
        LinearLayout card = glassCard(h, GLASS, BORDER);
        card.addView(mono(h, h.isOnline() ? "● JARVIS OS" : "○ STANDALONE", 10f,
                h.isOnline() ? h.ACCENT : SLATE, true));
        TextView hint = sans(h, "Hold side to talk · Roll for Life & Stream", 13.5f, IVORY, false);
        hint.setMaxLines(2);
        hint.setLineSpacing(h.dp(2), 1f);
        hint.setPadding(0, h.dp(4), 0, 0);
        card.addView(hint);
        card.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            h.switchToSurface("life");
        });
        return card;
    }

    private static View buildQuickActionRow(final HomeActivity h) {
        LinearLayout row = new LinearLayout(h);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView look = makeQuickPill(h, "◎ LOOK", h.ACCENT);
        look.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.openVisionOverlay();
        });

        TextView trans = makeQuickPill(h, "⇄ TRANS", IVORY);
        trans.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.openInterpOverlay();
        });

        TextView brief = makeQuickPill(h, "✦ BRIEF", EMERALD);
        brief.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.requestBriefingNow();
        });

        row.addView(look, new LinearLayout.LayoutParams(0, h.dp(36), 1f));
        row.addView(new View(h), new LinearLayout.LayoutParams(h.dp(6), 1));
        row.addView(trans, new LinearLayout.LayoutParams(0, h.dp(36), 1f));
        row.addView(new View(h), new LinearLayout.LayoutParams(h.dp(6), 1));
        row.addView(brief, new LinearLayout.LayoutParams(0, h.dp(36), 1f));
        return row;
    }

    private static TextView makeQuickPill(HomeActivity h, String label, int textColor) {
        TextView tv = mono(h, label, 11f, textColor, true);
        tv.setLetterSpacing(0.05f);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setBackground(h.rounded(GLASS_HI, BORDER, 10));
        return tv;
    }

    /** Self-ticking mm:ss countdown, aligned to the wall-clock second; stops when detached. */
    private static void bindCountdown(final TextView tv, final long targetMs) {
        final Runnable tick = new Runnable() {
            @Override public void run() {
                tv.setText(formatRemaining(targetMs));
                long now = System.currentTimeMillis();
                if (tv.isAttachedToWindow() && targetMs > now) {
                    tv.postDelayed(this, ((targetMs - now) % 1000L) + 8L);
                }
            }
        };
        tv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                tv.removeCallbacks(tick);
                tick.run();
            }
            @Override public void onViewDetachedFromWindow(View v) {
                tv.removeCallbacks(tick);
            }
        });
        tick.run();
    }

    /** Slow breathing alpha for the AWAKE pill; cancelled as soon as the hero is rebuilt. */
    private static void breathe(final View v) {
        final ObjectAnimator a = ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.62f);
        a.setDuration(1400L);
        a.setRepeatMode(ValueAnimator.REVERSE);
        a.setRepeatCount(ValueAnimator.INFINITE);
        a.setInterpolator(new AccelerateDecelerateInterpolator());
        v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                if (!a.isStarted()) a.start();
            }
            @Override public void onViewDetachedFromWindow(View view) {
                a.cancel();
                view.setAlpha(1f);
            }
        });
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    private static LinearLayout glassCard(HomeActivity h, int fill, int border) {
        LinearLayout card = new LinearLayout(h);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(h.rounded(fill, border, 12));
        card.setPadding(h.dp(11), h.dp(9), h.dp(11), h.dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(6);
        card.setLayoutParams(lp);
        return card;
    }

    private static HudStateModel.HudTask findTopOpenTask(HudStateModel hud) {
        if (hud == null || hud.tasks == null || hud.tasks.isEmpty()) return null;
        for (HudStateModel.HudTask t : hud.tasks) {
            if (t != null && !t.done) return t;
        }
        return null;
    }

    private static String formatRemaining(long targetMs) {
        long remSec = Math.max(0L, (targetMs - System.currentTimeMillis() + 999L) / 1000L);
        long hours = remSec / 3600L;
        long mins = (remSec % 3600L) / 60L;
        long secs = remSec % 60L;
        if (hours > 0) return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, mins, secs);
        return String.format(java.util.Locale.US, "%02d:%02d", mins, secs);
    }

    private static TextView mono(HomeActivity h, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(h);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    private static TextView sans(HomeActivity h, String text, float sp, int color, boolean medium) {
        TextView tv = new TextView(h);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        tv.setLineSpacing(h.dp(2.5f), 1f);
        return tv;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
