package com.av.r1.home;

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

/**
 * Surface 3 (STREAM): Zero-clipping live conversation stream & history reader.
 * Compact 46dp inline status/control bar + full-height ScrollView (16.5sp, 5dp line spacing).
 */
final class StreamScreen {
    private static final int OBSIDIAN = 0xFF07090D;
    private static final int GLASS = 0xFF11151C;
    private static final int GLASS_HI = 0xFF161C26;
    private static final int BORDER = 0xFF1E2633;
    private static final int IVORY = 0xFFF2F5F9;
    private static final int SLATE = 0xFF8B96A8;
    private static final int EMERALD = 0xFF34D399;
    private static final int CORAL = 0xFFFB7185;
    private static final int CORAL_BG = 0xFF261219;
    private static final int CORAL_BORDER = 0xFF5A2331;

    private StreamScreen() { }

    static View build(final HomeActivity h, int w) {
        LinearLayout root = new LinearLayout(h);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(h.dp(12), h.dp(2), h.dp(18), h.dp(8));

        final String turnState = h.turnState != null ? h.turnState : "idle";
        final boolean busy = !"idle".equals(turnState);
        final boolean speaking = "speaking".equals(turnState);
        // This page carries the live captions, unless the owner paged away to read history mid-speech.
        final boolean liveHere = speaking && !h.streamBrowsing;

        // Clamp askCardIdx to latest card when entering stream with history
        if (h.askCardIdx < 0 && !h.askCards.isEmpty()) {
            h.askCardIdx = h.askCards.size() - 1;
        }
        final boolean hasCard = !h.askCards.isEmpty()
                && h.askCardIdx >= 0
                && h.askCardIdx < h.askCards.size();
        final CardStore.Card card = hasCard ? h.askCards.get(h.askCardIdx) : null;

        // ---- Compact 46dp inline status & paging bar ----
        LinearLayout bar = new LinearLayout(h);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(h.dp(46));
        bar.setBackground(h.rounded(GLASS, BORDER, 10));
        bar.setPadding(h.dp(10), h.dp(6), h.dp(6), h.dp(6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h.dp(46));
        blp.bottomMargin = h.dp(8);

        h.liveCaptionBadgeTv = mono(h, resolveEngineBadge(h, card, turnState), 10f,
                "listening".equals(turnState) ? CORAL
                        : (busy ? h.ACCENT : EMERALD), true);
        h.liveCaptionBadgeTv.setSingleLine(true);
        h.liveCaptionBadgeTv.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(h.liveCaptionBadgeTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Paging controls (◀ i/n ▶)
        if (hasCard && h.askCards.size() > 1) {
            TextView prev = makeBarBtn(h, "◀", h.askCardIdx > 0 ? IVORY : BORDER, () -> {
                if (h.askCardIdx > 0) {
                    if ("speaking".equals(h.turnState)) h.streamBrowsing = true;
                    h.askCardIdx--;
                    h.renderHero();
                }
            });
            TextView cnt = mono(h, (h.askCardIdx + 1) + "/" + h.askCards.size(), 9.5f, SLATE, false);
            cnt.setPadding(h.dp(2), 0, h.dp(2), 0);
            TextView next = makeBarBtn(h, "▶", h.askCardIdx < h.askCards.size() - 1 ? IVORY : BORDER, () -> {
                if (h.askCardIdx < h.askCards.size() - 1) {
                    if ("speaking".equals(h.turnState)) h.streamBrowsing = true;
                    h.askCardIdx++;
                    h.renderHero();
                }
            });
            bar.addView(prev);
            bar.addView(cnt);
            bar.addView(next);
        }

        // Replay audio button
        if (card != null) {
            TextView replay = makeBarBtn(h, "🔊", h.gwConnected ? h.ACCENT : SLATE, () -> h.replayCardAudio(card));
            bar.addView(replay);
        }

        // New conversation session
        TextView reset = makeBarBtn(h, "↺", h.gwConnected ? IVORY : SLATE, () -> h.resetConversationSession());
        bar.addView(reset);

        root.addView(bar, blp);

        // ---- Case 1: Active listening or thinking ----
        if (busy && ("listening".equals(turnState) || "thinking".equals(turnState))) {
            LinearLayout activeBox = new LinearLayout(h);
            activeBox.setOrientation(LinearLayout.VERTICAL);
            activeBox.setBackground(h.rounded(
                    "listening".equals(turnState) ? CORAL_BG : GLASS,
                    "listening".equals(turnState) ? CORAL_BORDER : h.ACCENT,
                    12));
            activeBox.setPadding(h.dp(12), h.dp(12), h.dp(12), h.dp(12));

            ScrollView sv = makeScroll(h);
            LinearLayout inner = new LinearLayout(h);
            inner.setOrientation(LinearLayout.VERTICAL);

            h.liveSubTv = new TextView(h);
            h.liveSubTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
            h.liveSubTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            h.liveSubTv.setLineSpacing(h.dp(5), 1f);
            if ("listening".equals(turnState)) {
                h.liveSubTv.setText(!isEmpty(h.liveTranscript) ? h.liveTranscript : "Listening…");
                h.liveSubTv.setTextColor(IVORY);
            } else if (!isEmpty(h.activeToolLabel)) {
                h.liveSubTv.setText(!isEmpty(h.liveTranscript)
                        ? ("“" + h.liveTranscript + "”\n\n◉ " + h.activeToolLabel)
                        : ("◉ " + h.activeToolLabel));
                h.liveSubTv.setTextColor(h.ACCENT);
            } else if (!isEmpty(h.liveTranscript)) {
                h.liveSubTv.setText("“" + h.liveTranscript + "”\n\nThinking…");
                h.liveSubTv.setTextColor(IVORY);
            } else {
                h.liveSubTv.setText("Thinking…");
                h.liveSubTv.setTextColor(h.ACCENT);
            }
            inner.addView(h.liveSubTv);
            sv.addView(inner);
            activeBox.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            if ("listening".equals(turnState)) {
                TextView showBtn = mono(h, "👁 SHOW JARVIS", 11f, OBSIDIAN, true);
                showBtn.setGravity(Gravity.CENTER);
                showBtn.setBackground(h.rounded(h.ACCENT, 0, 10));
                showBtn.setMinimumHeight(h.dp(38));
                showBtn.setOnClickListener(v -> {
                    h.buzz(VibrationEffect.EFFECT_CLICK);
                    h.triggerMidTurnShowAndTell(180);
                });
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, h.dp(38));
                slp.topMargin = h.dp(10);
                activeBox.addView(showBtn, slp);
            }

            root.addView(activeBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return root;
        }

        // ---- Case 2: Proactive briefing full reader (zero clipping!) ----
        if (!busy && !isEmpty(h.proactiveMessage)) {
            LinearLayout briefBox = new LinearLayout(h);
            briefBox.setOrientation(LinearLayout.VERTICAL);
            briefBox.setBackground(h.rounded(GLASS, h.ACCENT, 12));
            briefBox.setPadding(h.dp(12), h.dp(10), h.dp(12), h.dp(10));

            String tag = isEmpty(h.proactiveTag) ? "JARVIS BRIEF" : h.proactiveTag.toUpperCase();
            briefBox.addView(mono(h, "✦ " + tag, 10f, h.ACCENT, true));

            ScrollView sv = makeScroll(h);
            TextView msgTv = new TextView(h);
            msgTv.setTextColor(IVORY);
            msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
            msgTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            msgTv.setLineSpacing(h.dp(5), 1f);
            msgTv.setPadding(0, h.dp(6), 0, h.dp(12));
            MarkdownSpan.apply(msgTv, h.proactiveMessage, h.ACCENT);
            sv.addView(msgTv);
            briefBox.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout btnRow = new LinearLayout(h);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = h.dp(8);

            TextView replyBtn = mono(h, "● REPLY", 11f, OBSIDIAN, true);
            replyBtn.setGravity(Gravity.CENTER);
            replyBtn.setBackground(h.rounded(h.ACCENT, 0, 10));
            replyBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_CLICK);
                h.proactiveMessage = "";
                h.proactiveTag = "";
                h.handsFreeRecording = true;
                h.startPttTurn();
            });

            TextView dismissBtn = mono(h, "DISMISS", 11f, SLATE, true);
            dismissBtn.setGravity(Gravity.CENTER);
            dismissBtn.setBackground(h.rounded(GLASS_HI, BORDER, 10));
            dismissBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.proactiveMessage = "";
                h.proactiveTag = "";
                h.proactiveProp = MusePlush3DView.PROP_NONE;
                h.renderHero();
            });

            btnRow.addView(replyBtn, new LinearLayout.LayoutParams(0, h.dp(38), 1.2f));
            btnRow.addView(new View(h), new LinearLayout.LayoutParams(h.dp(8), 1));
            btnRow.addView(dismissBtn, new LinearLayout.LayoutParams(0, h.dp(38), 1f));
            briefBox.addView(btnRow, rlp);

            root.addView(briefBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return root;
        }

        // ---- Case 3: Live captions while Jarvis speaks, else the conversation history card ----
        if (hasCard || liveHere) {
            h.liveCaptionCard = new LinearLayout(h);
            h.liveCaptionCard.setOrientation(LinearLayout.VERTICAL);
            h.liveCaptionCard.setBackground(h.rounded(GLASS, liveHere ? h.ACCENT : BORDER, 12));
            h.liveCaptionCard.setPadding(h.dp(12), h.dp(10), h.dp(12), h.dp(10));

            // Mid-speech the newest card may still be the previous reply: its heading shows only
            // once it is the card for what is being said.
            final CardStore.Card head = (!liveHere || card == h.speechCard) ? card : null;
            if (head != null && !isEmpty(head.title)) {
                TextView promptTv = mono(h, MarkdownText.plain(head.title).toUpperCase()
                        + (!isEmpty(head.time) ? (" · " + head.time) : ""), 9.5f, SLATE, true);
                promptTv.setSingleLine(true);
                promptTv.setEllipsize(TextUtils.TruncateAt.END);
                promptTv.setPadding(0, 0, 0, h.dp(6));
                h.liveCaptionCard.addView(promptTv);
            }

            ScrollView capScroll = makeScroll(h);
            LinearLayout inner = new LinearLayout(h);
            inner.setOrientation(LinearLayout.VERTICAL);

            TextView capTv = new TextView(h);
            capTv.setTextColor(IVORY);
            capTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
            capTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            capTv.setLineSpacing(h.dp(5), 1f);
            capTv.setPadding(0, h.dp(2), 0, h.dp(14));
            inner.addView(capTv);

            if (head != null && !isEmpty(head.notePath)) {
                TextView noteRef = mono(h, "↳ " + head.notePath, 9.5f, h.ACCENT, false);
                noteRef.setPadding(0, h.dp(4), 0, h.dp(4));
                inner.addView(noteRef);
            }

            capScroll.addView(inner);
            h.liveCaptionCard.addView(capScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            root.addView(h.liveCaptionCard, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // The card shows its reply at rest and follows the voice word by word while Jarvis speaks.
            String body = (card != null && card.body != null) ? card.body : "";
            CaptionView.Painter painter = new CaptionView.Painter(capTv, capScroll);
            if (speaking && !liveHere) painter.paint(body, -1, h.ACCENT); // browsing history mid-speech
            else h.captions.bindInline(painter, body, null);
            h.updateCaptionBadge();
            return root;
        }

        // ---- Case 4: Clean empty state ----
        LinearLayout empty = new LinearLayout(h);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setBackground(h.rounded(GLASS, BORDER, 12));
        empty.setPadding(h.dp(16), h.dp(20), h.dp(16), h.dp(20));

        TextView title = mono(h, "CONVERSATION STREAM", 11f, h.ACCENT, true);
        title.setGravity(Gravity.CENTER);
        empty.addView(title);

        TextView sub = new TextView(h);
        sub.setText("Hold the side button from any screen to talk to Jarvis. Full transcripts and spoken answers appear here.");
        sub.setTextColor(SLATE);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        sub.setLineSpacing(h.dp(4), 1f);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, h.dp(8), 0, h.dp(14));
        empty.addView(sub);

        TextView briefBtn = mono(h, "✦ REQUEST BRIEFING", 11f, OBSIDIAN, true);
        briefBtn.setGravity(Gravity.CENTER);
        briefBtn.setBackground(h.rounded(h.ACCENT, 0, 10));
        briefBtn.setPadding(h.dp(16), h.dp(10), h.dp(16), h.dp(10));
        briefBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.requestBriefingNow();
        });
        empty.addView(briefBtn);

        root.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private static String resolveEngineBadge(HomeActivity h, CardStore.Card card, String turnState) {
        if ("listening".equals(turnState)) return "● LISTENING";
        if ("thinking".equals(turnState)) return "◉ THINKING";
        if ("speaking".equals(turnState)) return "▶ SPEAKING";
        if (card != null && !isEmpty(card.engine)) {
            return "● " + card.engine.toUpperCase();
        }
        String eng = !isEmpty(h.activeEngine) ? h.activeEngine.toUpperCase() : "JARVIS";
        return "● " + ("AUTO".equals(eng) ? "JARVIS" : eng);
    }

    private static ScrollView makeScroll(HomeActivity h) {
        ScrollView sv = new ScrollView(h);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.setFadingEdgeLength(h.dp(16));
        return sv;
    }

    private static TextView makeBarBtn(final HomeActivity h, String glyph, int color, final Runnable onTap) {
        TextView tv = new TextView(h);
        tv.setText(glyph);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumWidth(h.dp(30));
        tv.setMinimumHeight(h.dp(36));
        tv.setPadding(h.dp(5), h.dp(2), h.dp(5), h.dp(2));
        tv.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            if (onTap != null) onTap.run();
        });
        return tv;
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

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
