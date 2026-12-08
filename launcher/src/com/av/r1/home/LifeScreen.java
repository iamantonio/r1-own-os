package com.av.r1.home;

import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Surface 2 (LIFE): Segmented TODAY / TASKS / HABITS / VAULT Life-OS hub.
 * All reading content lives inside a ScrollView with 16dp vertical fading edge and zero clipping.
 */
final class LifeScreen {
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
    private static final int CORAL = 0xFFFB7185;
    private static final int CORAL_BG = 0xFF261219;
    private static final int CORAL_BORDER = 0xFF5A2331;

    private static final String[] TABS = { "TODAY", "TASKS", "HABITS", "VAULT" };

    private LifeScreen() { }

    static View build(final HomeActivity h, int w) {
        LinearLayout root = new LinearLayout(h);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(h.dp(12), h.dp(2), h.dp(18), h.dp(6));

        final int activeTab = Math.max(0, Math.min(TABS.length - 1, h.lifeTabIndex));

        // Compact 4-pill segmented header
        LinearLayout tabRow = new LinearLayout(h);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        tabRow.setBackground(h.rounded(GLASS, BORDER, 10));
        tabRow.setPadding(h.dp(3), h.dp(3), h.dp(3), h.dp(3));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = h.dp(8);

        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            boolean sel = (i == activeTab);
            TextView pill = mono(h, TABS[i], 9.5f, sel ? OBSIDIAN : SLATE, true);
            pill.setGravity(Gravity.CENTER);
            pill.setSingleLine(true);
            pill.setMinimumHeight(h.dp(30));
            pill.setPadding(h.dp(2), h.dp(6), h.dp(2), h.dp(6));
            pill.setBackground(sel ? h.rounded(h.ACCENT, 0, 8) : null);
            pill.setOnClickListener(v -> {
                if (h.lifeTabIndex != idx) {
                    h.buzz(VibrationEffect.EFFECT_TICK);
                    if (h.sound != null) h.sound.playWheelTick();
                    h.setLifeTab(idx);
                    if (idx == 3 && h.gwConnected && h.vaultNotes.isEmpty()) {
                        h.refreshVaultNotes();
                    }
                }
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) plp.setMarginStart(h.dp(2));
            tabRow.addView(pill, plp);
        }
        root.addView(tabRow, tlp);

        // Scrollable content body with 16dp vertical fading edge
        ScrollView sv = new ScrollView(h);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.setFadingEdgeLength(h.dp(16));

        LinearLayout body = new LinearLayout(h);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, 0, 0, h.dp(12));

        HudStateModel hud = h.getHudState();
        switch (activeTab) {
            case 0:
                buildTodayTab(h, body, hud);
                break;
            case 1:
                buildTasksTab(h, body, hud);
                break;
            case 2:
                buildHabitsTab(h, body, hud);
                break;
            default:
                buildVaultTab(h, body);
                break;
        }

        sv.addView(body);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    // ---- Tab 0: TODAY -------------------------------------------------------

    private static void buildTodayTab(final HomeActivity h, LinearLayout body, HudStateModel hud) {
        // Greeting + Daily Briefing glass card
        LinearLayout briefCard = glassCard(h, GLASS, BORDER);
        LinearLayout hdr = new LinearLayout(h);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        String greet = (hud != null && hud.loaded && !isEmpty(hud.greeting))
                ? hud.greeting.toUpperCase()
                : "TODAY'S BRIEFING";
        hdr.addView(mono(h, "✦ " + greet, 10f, h.ACCENT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refreshBtn = mono(h, "↻", 14f, SLATE, true);
        refreshBtn.setPadding(h.dp(8), 0, h.dp(2), 0);
        refreshBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            h.sendHudAction("refresh", null);
            h.showToastHud("SYNCING LIFE OS");
        });
        hdr.addView(refreshBtn);
        briefCard.addView(hdr);

        String summary = (hud != null && hud.loaded && !isEmpty(hud.briefingSummary))
                ? hud.briefingSummary
                : ((hud != null && hud.loaded && !isEmpty(hud.headline))
                        ? hud.headline
                        : (h.isOnline()
                                ? "All clear. Hold the side button to add tasks, check in habits, or ask for a spoken briefing."
                                : "Offline. Reconnect to Tailnet to sync tasks, habits, and daily briefings."));
        TextView sumTv = bodyText(h, summary, IVORY);
        sumTv.setPadding(0, h.dp(6), 0, 0);
        briefCard.addView(sumTv);
        body.addView(briefCard);

        // Focus Launcher / Active Focus Card
        if (hud != null && hud.focus != null) {
            final HudStateModel.HudFocus focus = hud.focus;
            LinearLayout fCard = glassCard(h, h.ACCENT_DEEP, h.ACCENT);
            LinearLayout fRow = new LinearLayout(h);
            fRow.setOrientation(LinearLayout.HORIZONTAL);
            fRow.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout fInfo = new LinearLayout(h);
            fInfo.setOrientation(LinearLayout.VERTICAL);
            fInfo.addView(mono(h, "◉ FOCUS ACTIVE", 10f, h.ACCENT, true));
            String fLabel = isEmpty(focus.label) ? "Deep Work" : focus.label;
            TextView ft = sans(h, fLabel + " · " + formatRemaining(focus.endsAtMs), 14.5f, IVORY, true);
            ft.setPadding(0, h.dp(3), 0, 0);
            fInfo.addView(ft);
            fRow.addView(fInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView stopBtn = pillButton(h, "STOP", h.ACCENT, OBSIDIAN, 0);
            stopBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.sendHudAction("stop_focus", focus.id);
            });
            fRow.addView(stopBtn);
            fCard.addView(fRow);
            body.addView(fCard);
        } else {
            LinearLayout fCard = glassCard(h, GLASS_HI, BORDER);
            LinearLayout fRow = new LinearLayout(h);
            fRow.setOrientation(LinearLayout.HORIZONTAL);
            fRow.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout fInfo = new LinearLayout(h);
            fInfo.setOrientation(LinearLayout.VERTICAL);
            fInfo.addView(mono(h, "FOCUS SESSION", 10f, SLATE, true));
            TextView ft = sans(h, "25 min deep work block", 13.5f, IVORY, true);
            ft.setPadding(0, h.dp(2), 0, 0);
            fInfo.addView(ft);
            fRow.addView(fInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView startBtn = pillButton(h, "START 25M", h.ACCENT, OBSIDIAN, 0);
            startBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.sendHudAction("start_focus", null);
                h.showToastHud("25M FOCUS STARTED");
            });
            fRow.addView(startBtn);
            fCard.addView(fRow);
            body.addView(fCard);
        }

        // Proactive Insight Card
        if (hud != null && hud.insight != null && (!isEmpty(hud.insight.title) || !isEmpty(hud.insight.body))) {
            LinearLayout iCard = glassCard(h, GLASS, h.ACCENT_DEEP);
            String kind = isEmpty(hud.insight.kind) ? "INSIGHT" : hud.insight.kind.toUpperCase();
            iCard.addView(mono(h, "◆ " + kind, 10f, AMBER, true));
            if (!isEmpty(hud.insight.title)) {
                TextView it = sans(h, hud.insight.title, 14.5f, IVORY, true);
                it.setPadding(0, h.dp(4), 0, 0);
                iCard.addView(it);
            }
            if (!isEmpty(hud.insight.body)) {
                TextView ib = bodyText(h, hud.insight.body, SLATE);
                ib.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                ib.setPadding(0, h.dp(4), 0, 0);
                iCard.addView(ib);
            }
            body.addView(iCard);
        }

        // Second Brain & Life Counts Strip
        int openTasks = hud != null ? hud.openTaskCount : 0;
        int habitsDone = hud != null ? hud.habitsDoneToday : 0;
        int memCount = hud != null ? hud.memoryCount : 0;
        int vaultCount = hud != null ? hud.vaultNoteCount : h.vaultNotes.size();

        LinearLayout statsRow = new LinearLayout(h);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        statsRow.addView(makeStatTile(h, "TASKS", String.valueOf(openTasks), h.ACCENT, () -> h.setLifeTab(1)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statsRow.addView(new View(h), new LinearLayout.LayoutParams(h.dp(6), 1));
        statsRow.addView(makeStatTile(h, "HABITS", habitsDone + " OK", EMERALD, () -> h.setLifeTab(2)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(statsRow);

        LinearLayout statsRow2 = new LinearLayout(h);
        statsRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = h.dp(6);
        statsRow2.addView(makeStatTile(h, "MEMORY", String.valueOf(memCount), IVORY, null),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statsRow2.addView(new View(h), new LinearLayout.LayoutParams(h.dp(6), 1));
        statsRow2.addView(makeStatTile(h, "VAULT", vaultCount + " NOTES", IVORY, () -> h.setLifeTab(3)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(statsRow2, r2lp);
    }

    // ---- Tab 1: TASKS -------------------------------------------------------

    private static void buildTasksTab(final HomeActivity h, LinearLayout body, HudStateModel hud) {
        if (hud != null && hud.tasks != null && !hud.tasks.isEmpty()) {
            for (final HudStateModel.HudTask t : hud.tasks) {
                if (t == null) continue;
                LinearLayout row = new LinearLayout(h);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(h.dp(42));
                row.setBackground(h.rounded(
                        t.done ? EMERALD_BG : GLASS,
                        t.done ? EMERALD_BORDER : BORDER,
                        10));
                row.setPadding(h.dp(10), h.dp(8), h.dp(10), h.dp(8));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = h.dp(6);
                row.setLayoutParams(rlp);

                // Priority indicator dot
                int pColor = t.done ? EMERALD : (t.priority == 1 ? CORAL : (t.priority == 2 ? h.ACCENT : SLATE));
                TextView check = new TextView(h);
                check.setText(t.done ? "☑" : "☐");
                check.setTextColor(pColor);
                check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
                check.setPadding(0, 0, h.dp(10), 0);
                row.addView(check);

                LinearLayout textCol = new LinearLayout(h);
                textCol.setOrientation(LinearLayout.VERTICAL);

                TextView title = sans(h, t.title, 14.5f, t.done ? SLATE : IVORY, !t.done);
                if (t.done) {
                    title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                }
                textCol.addView(title);

                if (!isEmpty(t.dueLabel) || !isEmpty(t.project) || t.priority == 1) {
                    StringBuilder meta = new StringBuilder();
                    if (t.priority == 1 && !t.done) meta.append("P1");
                    if (!isEmpty(t.dueLabel)) {
                        if (meta.length() > 0) meta.append(" · ");
                        meta.append(t.dueLabel.toUpperCase());
                    }
                    if (!isEmpty(t.project)) {
                        if (meta.length() > 0) meta.append(" · ");
                        meta.append(t.project.toUpperCase());
                    }
                    TextView mt = mono(h, meta.toString(), 9.5f,
                            (t.priority == 1 && !t.done) ? CORAL : SLATE, false);
                    mt.setSingleLine(true);
                    mt.setEllipsize(TextUtils.TruncateAt.END);
                    mt.setPadding(0, h.dp(3), 0, 0);
                    textCol.addView(mt);
                }
                row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                row.setOnClickListener(v -> {
                    h.buzz(VibrationEffect.EFFECT_CLICK);
                    if (h.sound != null) h.sound.playWheelTick();
                    h.sendHudAction("toggle_task", t.id);
                });
                body.addView(row);
            }
        } else {
            LinearLayout empty = glassCard(h, GLASS, BORDER);
            empty.addView(mono(h, "NO OPEN TASKS", 10.5f, EMERALD, true));
            TextView msg = sans(h, "Your priority list is clear.", 14f, IVORY, false);
            msg.setPadding(0, h.dp(4), 0, 0);
            empty.addView(msg);
            body.addView(empty);
        }

        // Voice hint card
        LinearLayout hint = glassCard(h, GLASS_HI, BORDER);
        hint.addView(mono(h, "VOICE TIP", 9.5f, h.ACCENT, true));
        TextView tip = sans(h, "Hold side: \"Add review Q2 deck to my tasks\"", 13f, SLATE, false);
        tip.setPadding(0, h.dp(3), 0, 0);
        hint.addView(tip);
        body.addView(hint);
    }

    // ---- Tab 2: HABITS ------------------------------------------------------

    private static void buildHabitsTab(final HomeActivity h, LinearLayout body, HudStateModel hud) {
        if (hud != null && hud.habits != null && !hud.habits.isEmpty()) {
            for (final HudStateModel.HudHabit hb : hud.habits) {
                if (hb == null) continue;
                LinearLayout row = new LinearLayout(h);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(h.dp(44));
                row.setBackground(h.rounded(
                        hb.doneToday ? EMERALD_BG : GLASS,
                        hb.doneToday ? EMERALD_BORDER : BORDER,
                        10));
                row.setPadding(h.dp(10), h.dp(8), h.dp(8), h.dp(8));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = h.dp(6);
                row.setLayoutParams(rlp);

                LinearLayout info = new LinearLayout(h);
                info.setOrientation(LinearLayout.VERTICAL);
                TextView name = sans(h, hb.name, 14.5f, hb.doneToday ? EMERALD : IVORY, true);
                info.addView(name);

                String streakStr = hb.streak > 0 ? ("🔥 " + hb.streak + "d streak") : "Start streak today";
                TextView st = mono(h, streakStr.toUpperCase(), 9.5f, hb.streak >= 3 ? AMBER : SLATE, false);
                st.setPadding(0, h.dp(2), 0, 0);
                info.addView(st);

                row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView checkBtn = pillButton(
                        h,
                        hb.doneToday ? "✓ DONE" : "CHECK IN",
                        hb.doneToday ? EMERALD_BG : h.ACCENT,
                        hb.doneToday ? EMERALD : OBSIDIAN,
                        hb.doneToday ? EMERALD_BORDER : 0);
                checkBtn.setOnClickListener(v -> {
                    h.buzz(VibrationEffect.EFFECT_CLICK);
                    if (h.sound != null) h.sound.playWheelTick();
                    h.sendHudAction("checkin_habit", hb.id);
                });
                row.addView(checkBtn);
                body.addView(row);
            }
        } else {
            LinearLayout empty = glassCard(h, GLASS, BORDER);
            empty.addView(mono(h, "NO HABITS TRACKED", 10.5f, SLATE, true));
            TextView msg = sans(h, "Hold side: \"Track daily meditation habit\"", 13.5f, IVORY, false);
            msg.setPadding(0, h.dp(4), 0, 0);
            empty.addView(msg);
            body.addView(empty);
        }
    }

    // ---- Tab 3: VAULT (Clean Obsidian/Glass Redesign of MemoScreen) ---------

    private static void buildVaultTab(final HomeActivity h, LinearLayout body) {
        // Active locked memo recording card (Obsidian + Coral accent instead of harsh yellow)
        if ("listening".equals(h.turnState) && h.handsFreeRecording) {
            LinearLayout recCard = glassCard(h, CORAL_BG, CORAL);
            recCard.setGravity(Gravity.CENTER_HORIZONTAL);
            recCard.setPadding(h.dp(14), h.dp(14), h.dp(14), h.dp(14));

            TextView liveBadge = mono(h, "● LIVE MEMO RECORDING", 10.5f, CORAL, true);
            liveBadge.setGravity(Gravity.CENTER);
            recCard.addView(liveBadge);

            h.activeMemoWave = new LiveWaveformView(h);
            h.activeMemoWave.setColors(CORAL, 0xFF3A1822);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(h.dp(88), h.dp(88));
            wlp.topMargin = h.dp(10);
            wlp.bottomMargin = h.dp(10);
            recCard.addView(h.activeMemoWave, wlp);

            h.memoTimerTv = mono(h, "00 MIN  00 SEC", 14f, IVORY, true);
            h.memoTimerTv.setGravity(Gravity.CENTER);
            recCard.addView(h.memoTimerTv);

            TextView stopBtn = pillButton(h, "■ STOP & SAVE", CORAL, OBSIDIAN, 0);
            stopBtn.setMinimumHeight(h.dp(42));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, h.dp(42));
            slp.topMargin = h.dp(12);
            stopBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.finishPttTurn(false);
            });
            recCard.addView(stopBtn, slp);
            body.addView(recCard);

            h.ui.removeCallbacks(h.recTimerTick);
            h.ui.post(h.recTimerTick);
            return;
        }

        // Quick-launch Live Memo pill
        LinearLayout recBar = new LinearLayout(h);
        recBar.setOrientation(LinearLayout.HORIZONTAL);
        recBar.setGravity(Gravity.CENTER_VERTICAL);
        recBar.setMinimumHeight(h.dp(38));
        recBar.setBackground(h.rounded(CORAL_BG, CORAL_BORDER, 10));
        recBar.setPadding(h.dp(10), h.dp(8), h.dp(10), h.dp(8));
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rblp.bottomMargin = h.dp(8);

        TextView dot = mono(h, "● LIVE", 9.5f, CORAL, true);
        recBar.addView(dot);
        TextView recLabel = mono(h, "  RECORD VOICE MEMO", 10.5f, IVORY, true);
        recBar.addView(recLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        recBar.addView(mono(h, "›", 13f, CORAL, true));
        recBar.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.startLockedMemoRecording();
        });
        body.addView(recBar, rblp);

        // Folder filter strip when online
        if (h.gwConnected) {
            LinearLayout filterRow = new LinearLayout(h);
            filterRow.setOrientation(LinearLayout.HORIZONTAL);
            filterRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            flp.bottomMargin = h.dp(8);

            final String[] fKeys = { "all", "memos", "lists", "vision", "daily" };
            final String[] fLabs = { "ALL", "MEMO", "LIST", "SEE", "DAY" };
            for (int i = 0; i < fKeys.length; i++) {
                final String fk = fKeys[i];
                boolean active = fk.equals(h.vaultFolderFilter);
                TextView pill = mono(h, fLabs[i], 9f, active ? OBSIDIAN : SLATE, true);
                pill.setGravity(Gravity.CENTER);
                pill.setSingleLine(true);
                pill.setPadding(h.dp(2), h.dp(6), h.dp(2), h.dp(6));
                pill.setBackground(h.rounded(active ? h.ACCENT : GLASS, active ? 0 : BORDER, 8));
                pill.setOnClickListener(v -> {
                    h.buzz(VibrationEffect.EFFECT_TICK);
                    if (!fk.equals(h.vaultFolderFilter)) {
                        h.vaultFolderFilter = fk;
                        h.vaultNoteIdx = 0;
                    }
                    h.refreshVaultNotes();
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) plp.setMarginStart(h.dp(4));
                filterRow.addView(pill, plp);
            }
            body.addView(filterRow, flp);
        }

        // Live Vault note viewer with interactive checklists
        if (h.gwConnected && !h.vaultNotes.isEmpty()) {
            int idx = Math.max(0, Math.min(h.vaultNoteIdx, h.vaultNotes.size() - 1));
            h.vaultNoteIdx = idx;
            final JSONObject note = h.vaultNotes.get(idx);
            final String noteId = note.optString("id", "");
            final String title = note.optString("title", "Note");
            final String bodyText = note.optString("body", "");
            final String relPath = note.optString("relPath", "");

            LinearLayout noteCard = glassCard(h, GLASS, BORDER);
            LinearLayout hdr = new LinearLayout(h);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            hdr.setPadding(0, 0, 0, h.dp(6));

            TextView titleTv = mono(h, title.toUpperCase(), 11f, h.ACCENT, true);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            hdr.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView playBtn = mono(h, "▶", 12f, h.ACCENT, true);
            playBtn.setPadding(h.dp(8), h.dp(2), h.dp(8), h.dp(2));
            playBtn.setOnClickListener(v -> h.replayCardAudio(new CardStore.Card("memo", title, bodyText, relPath)));
            hdr.addView(playBtn);

            if (h.vaultNotes.size() > 1) {
                TextView prev = mono(h, "‹", 15f, IVORY, true);
                prev.setPadding(h.dp(6), 0, h.dp(6), 0);
                prev.setOnClickListener(v -> {
                    h.vaultNoteIdx = (h.vaultNoteIdx - 1 + h.vaultNotes.size()) % h.vaultNotes.size();
                    h.buzz(VibrationEffect.EFFECT_TICK);
                    h.renderHero();
                });
                TextView cnt = mono(h, (idx + 1) + "/" + h.vaultNotes.size(), 9.5f, SLATE, false);
                TextView next = mono(h, "›", 15f, IVORY, true);
                next.setPadding(h.dp(6), 0, h.dp(2), 0);
                next.setOnClickListener(v -> {
                    h.vaultNoteIdx = (h.vaultNoteIdx + 1) % h.vaultNotes.size();
                    h.buzz(VibrationEffect.EFFECT_TICK);
                    h.renderHero();
                });
                hdr.addView(prev);
                hdr.addView(cnt);
                hdr.addView(next);
            }
            noteCard.addView(hdr);

            renderMarkdownWithChecklists(h, noteCard, noteId, bodyText);

            if (!relPath.isEmpty()) {
                TextView pathTv = mono(h, relPath, 9.5f, SLATE, false);
                pathTv.setPadding(0, h.dp(8), 0, 0);
                noteCard.addView(pathTv);
            }
            body.addView(noteCard);
            return;
        }

        // Daily digest empty state
        if (h.gwConnected && "daily".equals(h.vaultFolderFilter) && h.vaultNotes.isEmpty()) {
            LinearLayout card = glassCard(h, GLASS, BORDER);
            card.addView(mono(h, "DAILY DIGEST", 10f, h.ACCENT, true));
            TextView msg = sans(h, h.vaultLoading ? "Loading daily digests…" : "No Daily Digest for today yet.",
                    14f, IVORY, false);
            msg.setPadding(0, h.dp(4), 0, h.dp(10));
            card.addView(msg);

            TextView genBtn = pillButton(h, "GENERATE DIGEST", h.ACCENT, OBSIDIAN, 0);
            genBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.vaultLoading = true;
                h.renderHero();
                h.gateway.generateDailyDigestAsync((ok, note, err) -> {
                    h.vaultLoading = false;
                    if (ok && note != null) {
                        h.vaultNotes.clear();
                        h.vaultNotes.add(note);
                        h.vaultNoteIdx = 0;
                        h.showToastHud("DIGEST READY");
                    } else {
                        h.showToastHud("DIGEST ERR");
                    }
                    h.renderHero();
                });
            });
            card.addView(genBtn);
            body.addView(card);
            return;
        }

        // Offline local memo fallback
        if (!h.memoCards.isEmpty()) {
            int idx = Math.max(0, Math.min(h.memoCardIdx, h.memoCards.size() - 1));
            CardStore.Card c = h.memoCards.get(idx);
            LinearLayout card = glassCard(h, GLASS, BORDER);
            card.addView(mono(h, isEmpty(c.title) ? "MEMO" : c.title.toUpperCase(), 11f, h.ACCENT, true));
            TextView b = bodyText(h, c.body, IVORY);
            b.setPadding(0, h.dp(6), 0, 0);
            card.addView(b);
            body.addView(card);
            return;
        }

        LinearLayout empty = glassCard(h, GLASS, BORDER);
        empty.addView(mono(h, "SECOND BRAIN VAULT", 10.5f, h.ACCENT, true));
        int q = h.offlineQueue != null ? h.offlineQueue.count() : 0;
        String hint = q > 0
                ? (q + " offline memo(s) queued. Syncs automatically on Tailnet.")
                : "Tap RECORD VOICE MEMO above or hold the side button to capture Markdown notes.";
        TextView sub = sans(h, hint, 13.5f, SLATE, false);
        sub.setPadding(0, h.dp(4), 0, 0);
        empty.addView(sub);
        body.addView(empty);
    }

    private static void renderMarkdownWithChecklists(
            final HomeActivity h, LinearLayout parent, final String noteId, String bodyText) {
        if (isEmpty(bodyText)) return;
        String[] lines = bodyText.split("\\r?\\n");
        StringBuilder proseBuf = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String trimmed = raw.trim();
            boolean isUnchecked = trimmed.startsWith("- [ ] ");
            boolean isChecked = trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ");

            if (isUnchecked || isChecked) {
                if (proseBuf.length() > 0) {
                    TextView p = bodyText(h, proseBuf.toString().trim(), IVORY);
                    p.setPadding(0, h.dp(4), 0, h.dp(4));
                    parent.addView(p);
                    proseBuf.setLength(0);
                }
                final int lineIdx = i;
                final boolean checked = isChecked;
                final String itemText = trimmed.substring(6).trim();

                LinearLayout row = new LinearLayout(h);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(h.dp(38));
                row.setBackground(h.rounded(
                        checked ? EMERALD_BG : GLASS_HI,
                        checked ? EMERALD_BORDER : BORDER,
                        8));
                row.setPadding(h.dp(10), h.dp(7), h.dp(10), h.dp(7));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = h.dp(5);

                TextView box = new TextView(h);
                box.setText(checked ? "☑" : "☐");
                box.setTextColor(checked ? EMERALD : h.ACCENT);
                box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                box.setPadding(0, 0, h.dp(9), 0);

                TextView label = sans(h, "", 14.5f, checked ? SLATE : IVORY, false);
                label.setText(MarkdownSpan.format(itemText, h.ACCENT));
                if (checked) {
                    label.setPaintFlags(label.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                }

                row.addView(box);
                row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.setOnClickListener(v -> {
                    if (isEmpty(noteId) || h.gateway == null || !h.gateway.isConnected()) return;
                    h.buzz(VibrationEffect.EFFECT_CLICK);
                    if (h.sound != null) h.sound.playWheelTick();
                    h.gateway.toggleChecklistItemAsync(noteId, lineIdx, (ok, updatedNote, err) -> {
                        if (ok && updatedNote != null && h.vaultNoteIdx < h.vaultNotes.size()) {
                            h.vaultNotes.set(h.vaultNoteIdx, updatedNote);
                            h.renderHero();
                        }
                    });
                });
                parent.addView(row, rlp);
            } else {
                if (proseBuf.length() > 0) proseBuf.append("\n");
                proseBuf.append(raw);
            }
        }
        if (proseBuf.length() > 0) {
            TextView p = bodyText(h, proseBuf.toString().trim(), IVORY);
            p.setPadding(0, h.dp(4), 0, h.dp(4));
            parent.addView(p);
        }
    }

    // ---- Shared UI Helpers --------------------------------------------------

    private static View makeStatTile(
            final HomeActivity h, String label, String value, int valColor, final Runnable onTap) {
        LinearLayout tile = new LinearLayout(h);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(h.rounded(GLASS, BORDER, 10));
        tile.setPadding(h.dp(10), h.dp(8), h.dp(10), h.dp(8));
        tile.addView(mono(h, label, 9.5f, SLATE, true));
        TextView val = mono(h, value, 13f, valColor, true);
        val.setPadding(0, h.dp(3), 0, 0);
        tile.addView(val);
        if (onTap != null) {
            tile.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                onTap.run();
            });
        }
        return tile;
    }

    private static LinearLayout glassCard(HomeActivity h, int fill, int border) {
        LinearLayout card = new LinearLayout(h);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(h.rounded(fill, border, 12));
        card.setPadding(h.dp(11), h.dp(10), h.dp(11), h.dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(8);
        card.setLayoutParams(lp);
        return card;
    }

    private static TextView pillButton(HomeActivity h, String label, int fill, int fg, int stroke) {
        TextView tv = mono(h, label, 10.5f, fg, true);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setMinimumHeight(h.dp(36));
        tv.setPadding(h.dp(11), h.dp(8), h.dp(11), h.dp(8));
        tv.setBackground(h.rounded(fill, stroke, 10));
        return tv;
    }

    private static String formatRemaining(long targetMs) {
        long remSec = Math.max(0L, (targetMs - System.currentTimeMillis()) / 1000L);
        return String.format(Locale.US, "%02d:%02d", remSec / 60L, remSec % 60L);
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

    private static TextView bodyText(HomeActivity h, String text, int color) {
        TextView tv = new TextView(h);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        tv.setLineSpacing(h.dp(4.5f), 1f);
        // Rich Markdown: **bold**, `code`, bullets, headings — never raw markers on the R1.
        MarkdownSpan.apply(tv, text, h.ACCENT);
        return tv;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
