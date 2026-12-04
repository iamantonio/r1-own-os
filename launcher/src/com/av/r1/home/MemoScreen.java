package com.av.r1.home;

import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.VibrationEffect;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

/**
 * The MEMO mode screen: recording, the memo reel and vault notes with checklists.
 * Built fresh on each render; reads and writes the activity's state through {@code host}.
 */
final class MemoScreen {
    private final HomeActivity host;

    MemoScreen(HomeActivity host) {
        this.host = host;
    }

    View build() {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(14), host.dp(6), host.dp(22), host.dp(8));

        if ("listening".equals(host.turnState)) {
            // Vibrant Solar Yellow LIVE Note-Taker Recorder Card (exact Image 2 design!)
            LinearLayout card = new LinearLayout(host);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(host.rounded(0xFFFFCC00, 0, 26));
            card.setPadding(host.dp(14), host.dp(16), host.dp(14), host.dp(14));

            // Top Row: Left circular amber waveform badge + Right circular pitch-black Note-Taker Muse portrait!
            LinearLayout topRow = new LinearLayout(host);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER);

            host.activeMemoWave = new LiveWaveformView(host);
            host.activeMemoWave.setColors(0xFFF2AA00, 0xFF281800);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(host.dp(98), host.dp(98));
            topRow.addView(host.activeMemoWave, wlp);

            topRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(12), 1));

            FrameLayout portraitFrame = new FrameLayout(host);
            GradientDrawable circBg = new GradientDrawable();
            circBg.setShape(GradientDrawable.OVAL);
            circBg.setColor(0xFF060608);
            portraitFrame.setBackground(circBg);
            portraitFrame.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline outline) {
                    outline.setOval(0, 0, v.getWidth(), v.getHeight());
                }
            });
            portraitFrame.setClipToOutline(true);

            MusePlush3DView noteMuse = host.obtainHeroPlush();
            if (host.config != null) noteMuse.setOutfitIndex(host.config.getEdisonOutfit());
            noteMuse.setBackgroundRgb(0.02f, 0.02f, 0.03f);
            noteMuse.setActivityProp(MusePlush3DView.PROP_NOTETAKER);
            noteMuse.setAutoThinkLaptop(false);
            noteMuse.setInteractiveEnabled(false);
            noteMuse.setState("listening");
            host.activePlushAvatar = noteMuse;
            portraitFrame.addView(noteMuse, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            topRow.addView(portraitFrame, new LinearLayout.LayoutParams(host.dp(98), host.dp(98)));
            card.addView(topRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // Middle Row: Vermilion-red LIVE badge + crisp tabular "00 MIN 00 SEC" counter
            LinearLayout timerRow = new LinearLayout(host);
            timerRow.setOrientation(LinearLayout.HORIZONTAL);
            timerRow.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.topMargin = host.dp(20);
            trlp.bottomMargin = host.dp(20);

            TextView liveBadge = new TextView(host);
            liveBadge.setText("LIVE");
            liveBadge.setTextColor(Color.WHITE);
            liveBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            liveBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            liveBadge.setLetterSpacing(0.12f);
            liveBadge.setPadding(host.dp(12), host.dp(5), host.dp(12), host.dp(5));
            liveBadge.setBackground(host.rounded(0xFFF03C18, 0, 8));
            timerRow.addView(liveBadge);

            timerRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(12), 1));

            host.memoTimerTv = new TextView(host);
            host.memoTimerTv.setText("00 MIN  00 SEC");
            host.memoTimerTv.setTextColor(0xFF1F1400);
            host.memoTimerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            host.memoTimerTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            timerRow.addView(host.memoTimerTv);
            card.addView(timerRow, trlp);

            // Spacer
            card.addView(new View(host), new LinearLayout.LayoutParams(1, 0, 1f));

            // Bottom Tactile Pause/Stop & Save Pill Button (exact Image 2 bold amber pill with dark || icon!)
            TextView pauseBtn = new TextView(host);
            pauseBtn.setText("❚❚");
            pauseBtn.setTextColor(0xFF281800);
            pauseBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
            pauseBtn.setTypeface(Typeface.DEFAULT_BOLD);
            pauseBtn.setGravity(Gravity.CENTER);
            pauseBtn.setBackground(host.rounded(0xFFF2AA00, 0, 32));
            pauseBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.finishPttTurn(false);
            });
            card.addView(pauseBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, host.dp(64)));

            col.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            host.ui.removeCallbacks(host.recTimerTick);
            host.ui.post(host.recTimerTick);
            return col;
        }

        // Quick-launch solar yellow LIVE NOTE strip right at top of 03 MEMO
        LinearLayout quickRec = new LinearLayout(host);
        quickRec.setOrientation(LinearLayout.HORIZONTAL);
        quickRec.setGravity(Gravity.CENTER_VERTICAL);
        quickRec.setBackground(host.rounded(0xFFFFCC00, 0, 12));
        quickRec.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(8));
        quickRec.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            host.handsFreeRecording = true;
            host.startPttTurn();
        });
        TextView qrDot = new TextView(host);
        qrDot.setText("LIVE");
        qrDot.setTextColor(Color.WHITE);
        qrDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        qrDot.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        qrDot.setPadding(host.dp(7), host.dp(2), host.dp(7), host.dp(2));
        qrDot.setBackground(host.rounded(0xFFF03C18, 0, 6));
        quickRec.addView(qrDot);
        TextView qrTxt = new TextView(host);
        qrTxt.setText("  START LIVE NOTE-TAKER");
        qrTxt.setTextColor(0xFF221500);
        qrTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        qrTxt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        qrTxt.setLetterSpacing(0.08f);
        quickRec.addView(qrTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView qrPlay = new TextView(host);
        qrPlay.setText("●");
        qrPlay.setTextColor(0xFFF03C18);
        qrPlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        quickRec.addView(qrPlay);
        LinearLayout.LayoutParams qrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrlp.bottomMargin = host.dp(8);
        col.addView(quickRec, qrlp);

        // Vault 2.0 compact folder filter strip (ALL / MEMO / LIST / SEE / DAY)
        if (host.gwConnected) {
            LinearLayout filterRow = new LinearLayout(host);
            filterRow.setOrientation(LinearLayout.HORIZONTAL);
            filterRow.setGravity(Gravity.CENTER_VERTICAL);
            filterRow.setPadding(0, 0, 0, host.dp(8));

            final String[] fKeys = { "all", "memos", "lists", "vision", "daily" };
            final String[] fLabs = { "ALL", "MEMO", "LIST", "SEE", "DAY" };
            for (int i = 0; i < fKeys.length; i++) {
                final String fk = fKeys[i];
                boolean active = fk.equals(host.vaultFolderFilter);
                TextView pill = new TextView(host);
                pill.setText(fLabs[i]);
                pill.setGravity(Gravity.CENTER);
                pill.setTextColor(active ? HomeActivity.BG : HomeActivity.FG_SOFT);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
                pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                pill.setLetterSpacing(0.08f);
                pill.setPadding(host.dp(4), host.dp(5), host.dp(4), host.dp(5));
                pill.setBackground(host.rounded(active ? host.ACCENT : HomeActivity.SURFACE, active ? 0 : HomeActivity.BORDER, 6));
                pill.setOnClickListener(v -> {
                    if (!fk.equals(host.vaultFolderFilter)) {
                        host.buzz(VibrationEffect.EFFECT_TICK);
                        host.vaultFolderFilter = fk;
                        host.vaultNoteIdx = 0;
                        host.refreshVaultNotes();
                    } else {
                        host.refreshVaultNotes();
                    }
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) plp.setMarginStart(host.dp(4));
                filterRow.addView(pill, plp);
            }
            col.addView(filterRow);
        }

        // Prefer live VPS Vault notes when connected; fall back seamlessly to local memoCards offline
        if (host.gwConnected && !host.vaultNotes.isEmpty()) {
            int idx = Math.max(0, Math.min(host.vaultNoteIdx, host.vaultNotes.size() - 1));
            host.vaultNoteIdx = idx;
            final JSONObject note = host.vaultNotes.get(idx);
            final String noteId = note.optString("id", "");
            final String title = note.optString("title", "Note");
            final String bodyText = note.optString("body", "");
            final String relPath = note.optString("relPath", "");

            LinearLayout reelRow = new LinearLayout(host);
            reelRow.setOrientation(LinearLayout.HORIZONTAL);
            reelRow.setGravity(Gravity.CENTER_VERTICAL);
            reelRow.setPadding(0, 0, 0, host.dp(4));

            host.activeReel = new TapeReelView(host);
            host.activeReel.setRecording(false);
            host.activeReel.setOnClickListener(v -> {
                host.handsFreeRecording = true;
                host.startPttTurn();
            });
            reelRow.addView(host.activeReel, new LinearLayout.LayoutParams(host.dp(38), host.dp(38)));

            LinearLayout hdr = new LinearLayout(host);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(host);
            titleTv.setText(title.toUpperCase());
            titleTv.setTextColor(host.ACCENT);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            titleTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            titleTv.setLetterSpacing(0.08f);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            hdr.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView playBtn = host.makeTinyNav("▶");
            playBtn.setTextColor(host.ACCENT);
            playBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            playBtn.setOnClickListener(v -> host.replayCardAudio(new CardStore.Card("memo", title, bodyText, relPath)));
            hdr.addView(playBtn);

            if (host.vaultNotes.size() > 1) {
                TextView prev = host.makeTinyNav("‹");
                prev.setOnClickListener(v -> {
                    host.vaultNoteIdx = (host.vaultNoteIdx - 1 + host.vaultNotes.size()) % host.vaultNotes.size();
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    host.renderHero();
                });
                TextView count = new TextView(host);
                count.setText((idx + 1) + "/" + host.vaultNotes.size());
                count.setTextColor(HomeActivity.DIM);
                count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                count.setTypeface(Typeface.MONOSPACE);
                TextView next = host.makeTinyNav("›");
                next.setOnClickListener(v -> {
                    host.vaultNoteIdx = (host.vaultNoteIdx + 1) % host.vaultNotes.size();
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    host.renderHero();
                });
                hdr.addView(prev);
                hdr.addView(count);
                hdr.addView(next);
            }

            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            hlp.setMarginStart(host.dp(8));
            reelRow.addView(hdr, hlp);
            col.addView(reelRow);

            ScrollView sv = new ScrollView(host);
            sv.setVerticalScrollBarEnabled(false);
            LinearLayout inner = new LinearLayout(host);
            inner.setOrientation(LinearLayout.VERTICAL);

            renderMarkdownBodyWithChecklists(inner, noteId, bodyText);

            if (!relPath.isEmpty()) {
                TextView pathTv = new TextView(host);
                pathTv.setText(relPath);
                pathTv.setTextColor(HomeActivity.DIM);
                pathTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                pathTv.setTypeface(Typeface.MONOSPACE);
                pathTv.setPadding(0, host.dp(8), 0, host.dp(4));
                inner.addView(pathTv);
            }

            sv.addView(inner);
            col.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return col;
        }

        if (host.gwConnected && "daily".equals(host.vaultFolderFilter) && host.vaultNotes.isEmpty()) {
            col.setGravity(Gravity.CENTER);
            TextView msg = new TextView(host);
            msg.setText(host.vaultLoading ? "LOADING DAILY DIGESTS…" : "No Daily Digest for today yet.");
            msg.setTextColor(HomeActivity.FG_SOFT);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            msg.setGravity(Gravity.CENTER);
            col.addView(msg);

            TextView genBtn = host.makeActionBtn("GENERATE TODAY'S DIGEST", host.ACCENT, HomeActivity.BG);
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            glp.topMargin = host.dp(14);
            genBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_CLICK);
                host.vaultLoading = true;
                host.renderHero();
                host.gateway.generateDailyDigestAsync((ok, note, err) -> {
                    host.vaultLoading = false;
                    if (ok && note != null) {
                        host.vaultNotes.clear();
                        host.vaultNotes.add(note);
                        host.vaultNoteIdx = 0;
                        host.showToastHud("DIGEST READY");
                    } else {
                        host.showToastHud("DIGEST ERR");
                    }
                    if ("memo".equals(host.currentMode())) host.renderHero();
                });
            });
            col.addView(genBtn, glp);
            return col;
        }

        if (host.memoCards.isEmpty()) {
            col.setGravity(Gravity.CENTER);
            host.activeReel = new TapeReelView(host);
            host.activeReel.setRecording(false);
            host.activeReel.setOnClickListener(v -> {
                host.handsFreeRecording = true;
                host.startPttTurn();
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(host.dp(120), host.dp(120));
            rlp.bottomMargin = host.dp(14);
            col.addView(host.activeReel, rlp);

            TextView big = new TextView(host);
            big.setText("SECOND BRAIN");
            big.setTextColor(HomeActivity.FG);
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            big.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            big.setLetterSpacing(0.16f);
            big.setGravity(Gravity.CENTER);

            TextView sub = new TextView(host);
            int q = host.offlineQueue.count();
            sub.setText(q > 0
                    ? q + " offline memo(s) queued.\nSyncs automatically on Tailnet."
                    : "Hold side button or tap reel to lock unlimited Markdown memo recording.");
            sub.setTextColor(HomeActivity.DIM);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sub.setLineSpacing(host.dp(3), 1f);
            sub.setGravity(Gravity.CENTER);
            sub.setPadding(host.dp(8), host.dp(6), host.dp(8), 0);

            col.addView(big);
            col.addView(sub);
            return col;
        }

        int idx = Math.max(0, Math.min(host.memoCardIdx, host.memoCards.size() - 1));
        CardStore.Card c = host.memoCards.get(idx);

        LinearLayout reelRow = new LinearLayout(host);
        reelRow.setOrientation(LinearLayout.HORIZONTAL);
        reelRow.setGravity(Gravity.CENTER_VERTICAL);
        reelRow.setPadding(0, 0, 0, host.dp(4));

        host.activeReel = new TapeReelView(host);
        host.activeReel.setRecording(false);
        host.activeReel.setOnClickListener(v -> {
            host.handsFreeRecording = true;
            host.startPttTurn();
        });
        reelRow.addView(host.activeReel, new LinearLayout.LayoutParams(host.dp(40), host.dp(40)));

        View hdr = host.buildEditorialCardHeader(c, idx, host.memoCards.size(), false);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hlp.setMarginStart(host.dp(8));
        reelRow.addView(hdr, hlp);
        col.addView(reelRow);

        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout inner = new LinearLayout(host);
        inner.setOrientation(LinearLayout.VERTICAL);

        TextView body = new TextView(host);
        body.setText(c.body);
        body.setTextColor(HomeActivity.FG);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        body.setLineSpacing(host.dp(4), 1f);
        body.setPadding(0, host.dp(6), 0, host.dp(10));
        inner.addView(body);

        if (c.notePath != null && !c.notePath.isEmpty()) {
            TextView pathTv = new TextView(host);
            pathTv.setText(c.notePath);
            pathTv.setTextColor(HomeActivity.DIM);
            pathTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            pathTv.setTypeface(Typeface.MONOSPACE);
            inner.addView(pathTv);
        }

        sv.addView(inner);
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private void renderMarkdownBodyWithChecklists(LinearLayout parent, final String noteId, String bodyText) {
        if (bodyText == null || bodyText.trim().isEmpty()) return;
        String[] lines = bodyText.split("\\r?\\n");
        StringBuilder proseBuf = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String trimmed = raw.trim();
            boolean isUnchecked = trimmed.startsWith("- [ ] ");
            boolean isChecked = trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ");

            if (isUnchecked || isChecked) {
                if (proseBuf.length() > 0) {
                    addProseBlock(parent, proseBuf.toString().trim());
                    proseBuf.setLength(0);
                }
                final int lineIdx = i;
                final boolean checked = isChecked;
                final String itemText = trimmed.substring(6).trim();

                LinearLayout row = new LinearLayout(host);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(host.rounded(checked ? 0xFF101513 : HomeActivity.SURFACE, checked ? 0xFF213C30 : HomeActivity.BORDER, 8));
                row.setPadding(host.dp(10), host.dp(9), host.dp(10), host.dp(9));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = host.dp(5);

                TextView box = new TextView(host);
                box.setText(checked ? "☑" : "☐");
                box.setTextColor(checked ? HomeActivity.OK_GREEN : host.ACCENT);
                box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                box.setPadding(0, 0, host.dp(9), 0);

                TextView label = new TextView(host);
                label.setText(itemText);
                label.setTextColor(checked ? HomeActivity.DIM : HomeActivity.FG);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                label.setLineSpacing(host.dp(2), 1f);
                if (checked) {
                    label.setPaintFlags(label.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                }

                row.addView(box);
                row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.setOnClickListener(v -> {
                    if (noteId == null || noteId.isEmpty() || host.gateway == null || !host.gateway.isConnected()) return;
                    host.buzz(VibrationEffect.EFFECT_CLICK);
                    if (host.sound != null) host.sound.playWheelTick();
                    host.gateway.toggleChecklistItemAsync(noteId, lineIdx, (ok, updatedNote, err) -> {
                        if (ok && updatedNote != null && host.vaultNoteIdx < host.vaultNotes.size()) {
                            host.vaultNotes.set(host.vaultNoteIdx, updatedNote);
                            if ("memo".equals(host.currentMode())) host.renderHero();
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
            addProseBlock(parent, proseBuf.toString().trim());
        }
    }

    private void addProseBlock(LinearLayout parent, String text) {
        if (text.isEmpty()) return;
        TextView tv = new TextView(host);
        tv.setText(text);
        tv.setTextColor(HomeActivity.FG);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setLineSpacing(host.dp(4), 1f);
        tv.setPadding(0, host.dp(6), 0, host.dp(6));
        parent.addView(tv);
    }
}
