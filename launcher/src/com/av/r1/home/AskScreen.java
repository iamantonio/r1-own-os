package com.av.r1.home;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.VibrationEffect;
import android.text.Layout;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The ASK mode screen: the answer cards with paging, the live avatar and the proactive briefing card.
 * Built fresh on each render; reads and writes the activity's state through {@code host}.
 */
final class AskScreen {
    private final HomeActivity host;

    AskScreen(HomeActivity host) {
        this.host = host;
    }

    View build() {
        boolean busy = !"idle".equals(host.turnState);
        if (!busy && !host.proactiveMessage.isEmpty()) {
            return buildProactiveBriefingHero();
        }
        if (!busy && (host.askCards.isEmpty() || host.askCardIdx < 0)) {
            // 3D companion robot Edison taking center stage + compact editorial clock
            LinearLayout col = new LinearLayout(host);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(host.dp(12), host.dp(0), host.dp(18), host.dp(6));

            host.heroClockTv = new TextView(host);
            host.heroClockTv.setTextColor(HomeActivity.FG);
            host.heroClockTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
            host.heroClockTv.setTypeface(Typeface.create("sans-serif-thin", Typeface.NORMAL));
            host.heroClockTv.setLetterSpacing(-0.01f);
            host.heroClockTv.setGravity(Gravity.CENTER);

            host.heroDateTv = new TextView(host);
            host.heroDateTv.setTextColor(HomeActivity.DIM);
            host.heroDateTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            host.heroDateTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            host.heroDateTv.setLetterSpacing(0.18f);
            host.heroDateTv.setGravity(Gravity.CENTER);

            View avatarView = host.createActiveAvatarView("idle", () -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                if (host.activePresence != null) host.activePresence.triggerWakeRipple();
                if (host.activeMuseAvatar != null) host.activeMuseAvatar.triggerPetBounce();
            });

            TextView modelTag = new TextView(host);
            boolean canSwitch = host.gwConnected && host.availableEngines.size() > 1;
            String sideTag = !host.museSessionId.isEmpty() ? " · SIDE" : "";
            modelTag.setText(host.shortProviderLabel() + sideTag + (canSwitch ? " ⇄" : ""));
            modelTag.setTextColor(host.gwConnected ? (canSwitch ? host.ACCENT : HomeActivity.DIM) : HomeActivity.REC_CORAL);
            modelTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            modelTag.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            modelTag.setLetterSpacing(0.16f);
            modelTag.setGravity(Gravity.CENTER);
            modelTag.setPadding(host.dp(10), host.dp(4), host.dp(10), host.dp(4));
            if (canSwitch) {
                modelTag.setOnClickListener(v -> host.cycleActiveEngine());
            }

            col.addView(host.heroClockTv);
            col.addView(host.heroDateTv);

            TimerManager.TimerItem activeTmr = host.timerManager != null ? host.timerManager.getSoonest() : null;
            if (activeTmr != null) {
                host.heroTimerPillTv = host.makeGlassPill("⏱ " + activeTmr.formatRemaining() + " · " + activeTmr.label.toUpperCase() + "  ✕");
                host.heroTimerPillTv.setTextColor(host.ACCENT);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tlp.topMargin = host.dp(4);
                final String tmrId = activeTmr.id;
                host.heroTimerPillTv.setOnClickListener(v -> {
                    host.buzz(VibrationEffect.EFFECT_TICK);
                    host.timerManager.cancel(tmrId);
                    host.showToastHud("TIMER CANCELLED");
                    host.renderHero();
                });
                col.addView(host.heroTimerPillTv, tlp);
            }

            col.addView(avatarView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            col.addView(modelTag);

            if (!host.pendingOptChoices.isEmpty() || !host.askCards.isEmpty() || (host.musePaired && host.gwConnected)) {
                LinearLayout pillRow = new LinearLayout(host);
                pillRow.setOrientation(LinearLayout.HORIZONTAL);
                pillRow.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                plp.topMargin = host.dp(6);

                if (host.musePaired && host.gwConnected) {
                    TextView callBtn = host.makeGlassPill("CALL");
                    callBtn.setTextColor(HomeActivity.OK_GREEN);
                    callBtn.setOnClickListener(v -> host.startMuseCall("voice"));
                    pillRow.addView(callBtn);

                    pillRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
                    TextView vidBtn = host.makeGlassPill("VIDEO");
                    vidBtn.setTextColor(host.ACCENT);
                    vidBtn.setOnClickListener(v -> host.startMuseCall("video"));
                    pillRow.addView(vidBtn);
                }
                if (!host.pendingOptChoices.isEmpty()) {
                    if (pillRow.getChildCount() > 0) {
                        pillRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
                    }
                    TextView optBtn = host.makeGlassPill("OPT (" + host.pendingOptChoices.size() + ")");
                    optBtn.setTextColor(host.ACCENT);
                    optBtn.setOnClickListener(v -> host.reopenPendingOptionOverlay());
                    pillRow.addView(optBtn);
                }
                if (!host.askCards.isEmpty()) {
                    if (pillRow.getChildCount() > 0) {
                        pillRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
                    }
                    TextView lastBtn = host.makeGlassPill("LAST (" + host.askCards.size() + ")");
                    lastBtn.setOnClickListener(v -> {
                        host.askCardIdx = host.askCards.size() - 1;
                        host.renderHero();
                    });
                    pillRow.addView(lastBtn);
                }
                col.addView(pillRow, plp);
            }

            host.updateClockTexts();
            return col;
        }

        // Active 3D avatar (listening/thinking full-screen OR speaking + accessible live captions card)
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(12), host.dp(2), host.dp(20), host.dp(6));

        boolean hasLiveSpeakingCaption = "speaking".equals(host.turnState) && !host.captionFullText.isEmpty();
        if (busy && ("listening".equals(host.turnState) || "thinking".equals(host.turnState)
                || (!hasLiveSpeakingCaption && (host.askCards.isEmpty() || host.askCardIdx < 0)))) {
            View avatarView = host.createActiveAvatarView(host.turnState, null);
            col.addView(avatarView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout statusPill = new LinearLayout(host);
            statusPill.setOrientation(LinearLayout.VERTICAL);
            statusPill.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(8));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setColor(0xFF131217);
            pillBg.setCornerRadius(host.dp(12));
            pillBg.setStroke(host.dp(1), "listening".equals(host.turnState) ? 0xFF7A352C : 0xFF4A3A1E);
            statusPill.setBackground(pillBg);

            host.liveSubTv = new TextView(host);
            if ("listening".equals(host.turnState)) {
                host.liveSubTv.setText("● LISTENING…");
                host.liveSubTv.setTextColor(HomeActivity.REC_CORAL);
            } else if (!host.activeToolLabel.isEmpty()) {
                host.liveSubTv.setText(!host.liveTranscript.isEmpty()
                        ? ("YOU: \"" + host.liveTranscript + "\"\n● " + host.activeToolLabel)
                        : ("● " + host.activeToolLabel));
                host.liveSubTv.setTextColor(host.ACCENT);
            } else if (!host.liveTranscript.isEmpty()) {
                host.liveSubTv.setText("YOU: \"" + host.liveTranscript + "\"\nTHINKING…");
                host.liveSubTv.setTextColor(0xFFF5F2EB);
            } else {
                host.liveSubTv.setText("● THINKING…");
                host.liveSubTv.setTextColor(host.ACCENT);
            }
            host.liveSubTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            host.liveSubTv.setGravity(Gravity.CENTER);
            host.liveSubTv.setLineSpacing(host.dp(3), 1f);
            statusPill.addView(host.liveSubTv);
            if ("listening".equals(host.turnState)) {
                TextView showBtn = host.makeGlassPill("👁 SHOW EDISON");
                showBtn.setTextColor(host.ACCENT);
                showBtn.setOnClickListener(v -> host.triggerMidTurnShowAndTell(180));
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.gravity = Gravity.CENTER_HORIZONTAL;
                slp.topMargin = host.dp(8);
                statusPill.addView(showBtn, slp);
            }
            col.addView(statusPill);
            return col;
        }

        // Split hero: Expressive talking avatar on top + high-contrast Live Captions card below
        View splitAvatar = host.createActiveAvatarView(host.turnState, () -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            if ("speaking".equals(host.turnState)) {
                if (host.activePresence != null) host.activePresence.triggerWakeRipple();
                if (host.activeMuseAvatar != null) host.activeMuseAvatar.triggerPetBounce();
            } else {
                host.askCardIdx = -1;
                host.renderHero();
            }
        });
        col.addView(splitAvatar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.94f));

        boolean hasCard = !host.askCards.isEmpty() && host.askCardIdx >= 0 && host.askCardIdx < host.askCards.size();
        if (hasCard || hasLiveSpeakingCaption) {
            final CardStore.Card c = hasCard ? host.askCards.get(host.askCardIdx) : null;

            host.liveCaptionCard = new LinearLayout(host);
            host.liveCaptionCard.setOrientation(LinearLayout.VERTICAL);
            host.liveCaptionCard.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(10));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.06f);
            cardLp.topMargin = host.dp(4);

            // Caption header bar: live ● SPEAKING / ✓ EDISON badge + replay + history arrows + close
            LinearLayout hdr = new LinearLayout(host);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            hdr.setPadding(0, 0, 0, host.dp(6));

            host.liveCaptionBadgeTv = new TextView(host);
            host.liveCaptionBadgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            host.liveCaptionBadgeTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            host.liveCaptionBadgeTv.setLetterSpacing(0.12f);
            hdr.addView(host.liveCaptionBadgeTv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (c != null) {
                TextView replayBtn = new TextView(host);
                replayBtn.setText("▶");
                replayBtn.setTextColor(host.gwConnected ? host.ACCENT : HomeActivity.DIM);
                replayBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                replayBtn.setPadding(host.dp(8), host.dp(2), host.dp(8), host.dp(2));
                replayBtn.setOnClickListener(v -> host.replayCardAudio(c));
                hdr.addView(replayBtn);
            }

            TextView newChatBtn = new TextView(host);
            newChatBtn.setText("↺");
            newChatBtn.setTextColor(host.gwConnected ? HomeActivity.FG_SOFT : HomeActivity.DIM);
            newChatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            newChatBtn.setPadding(host.dp(6), host.dp(2), host.dp(6), host.dp(2));
            newChatBtn.setOnClickListener(v -> host.resetConversationSession());
            hdr.addView(newChatBtn);

            if (hasCard && host.askCards.size() > 1) {
                TextView prev = makePagerArrow("◀", host.askCardIdx > 0, () -> {
                    if (host.askCardIdx > 0) {
                        host.captionActive = false;
                        host.ui.removeCallbacks(host.captionTick);
                        host.askCardIdx--;
                        host.renderHero();
                    }
                });
                TextView cnt = new TextView(host);
                cnt.setText((host.askCardIdx + 1) + "/" + host.askCards.size());
                cnt.setTextColor(HomeActivity.DIM);
                cnt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
                cnt.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                cnt.setPadding(host.dp(4), 0, host.dp(4), 0);
                TextView next = makePagerArrow("▶", host.askCardIdx < host.askCards.size() - 1, () -> {
                    if (host.askCardIdx < host.askCards.size() - 1) {
                        host.captionActive = false;
                        host.ui.removeCallbacks(host.captionTick);
                        host.askCardIdx++;
                        host.renderHero();
                    }
                });
                hdr.addView(prev);
                hdr.addView(cnt);
                hdr.addView(next);
            }

            TextView closeBtn = new TextView(host);
            closeBtn.setText("✕");
            closeBtn.setTextColor(HomeActivity.DIM);
            closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            closeBtn.setPadding(host.dp(10), host.dp(2), host.dp(2), host.dp(2));
            closeBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.askCardIdx = -1;
                host.renderHero();
            });
            hdr.addView(closeBtn);
            host.liveCaptionCard.addView(hdr);

            // High-contrast scrollable live captions text
            host.liveCaptionScroll = new ScrollView(host);
            host.liveCaptionScroll.setVerticalScrollBarEnabled(true);
            host.liveCaptionTv = new TextView(host);
            host.liveCaptionTv.setTextColor(0xFFF7F4EC);
            host.liveCaptionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
            host.liveCaptionTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            host.liveCaptionTv.setLineSpacing(host.dp(5), 1f);
            host.liveCaptionTv.setPadding(0, host.dp(2), 0, host.dp(10));
            host.liveCaptionScroll.addView(host.liveCaptionTv);
            host.liveCaptionCard.addView(host.liveCaptionScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            col.addView(host.liveCaptionCard, cardLp);

            // Populate caption text & preserve live highlight progress while speaking!
            if (c != null && !"speaking".equals(host.turnState)) {
                host.captionFullText = (c.body == null) ? "" : c.body;
                host.captionActive = false;
                host.captionCharProgress = host.captionFullText.length();
            } else if (c != null && host.captionFullText.isEmpty()) {
                host.captionFullText = (c.body == null) ? "" : c.body;
            }
            host.updateCaptionBadge();
            host.renderLiveCaptionSpan();
        }

        return col;
    }

    /**
     * Muse Charm Proactive Briefing / Suggestion Card (Image 1!):
     * Tinted uppercase tag pill + crisp centered suggestion prompt + 3D Muse Charm with contextual prop
     * (e.g. 3D red umbrella + rain for weather, 3D headphones + laptop for work/tasks).
     */
    private View buildProactiveBriefingHero() {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(host.dp(16), host.dp(8), host.dp(22), host.dp(6));

        boolean isWeather = (host.proactiveProp == MusePlush3DView.PROP_UMBRELLA);
        int tagBg = isWeather ? 0xFF33111C : host.ACCENT_DEEP;
        int tagFg = isWeather ? 0xFFEA6E88 : host.ACCENT;

        TextView tagPill = new TextView(host);
        tagPill.setText(host.proactiveTag.isEmpty() ? "MUSE BRIEF" : host.proactiveTag.toUpperCase());
        tagPill.setTextColor(tagFg);
        tagPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tagPill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tagPill.setLetterSpacing(0.20f);
        tagPill.setGravity(Gravity.CENTER);
        tagPill.setPadding(host.dp(16), host.dp(6), host.dp(16), host.dp(6));
        tagPill.setBackground(host.rounded(tagBg, 0, 20));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = host.dp(10);
        col.addView(tagPill, tlp);

        TextView msgTv = new TextView(host);
        msgTv.setText(host.proactiveMessage);
        msgTv.setTextColor(0xFFF8F6F2);
        msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        msgTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        msgTv.setGravity(Gravity.CENTER);
        msgTv.setLineSpacing(host.dp(3), 1f);
        msgTv.setMaxLines(4);
        msgTv.setEllipsize(TextUtils.TruncateAt.END);
        // The card shows four lines; tapping opens the whole message on a page
        // the wheel scrolls (side button closes it).
        final String fullTitle = host.proactiveTag.isEmpty() ? "MUSE BRIEF" : host.proactiveTag.toUpperCase();
        final String fullMessage = host.proactiveMessage;
        msgTv.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            ++host.infoPageRequest; // a History/Privacy reply still in flight must not replace the message
            host.infoPage.show(fullTitle, fullMessage);
        });
        col.addView(msgTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView readAll = new TextView(host);
        readAll.setText("TAP TO READ ALL ›");
        readAll.setTextColor(tagFg);
        readAll.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        readAll.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        readAll.setLetterSpacing(0.16f);
        readAll.setGravity(Gravity.CENTER);
        readAll.setPadding(0, host.dp(8), 0, host.dp(4));
        readAll.setVisibility(View.GONE);
        readAll.setOnClickListener(v -> msgTv.performClick());
        col.addView(readAll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Only offer it when the text was actually cut off.
        msgTv.post(() -> {
            android.text.Layout l = msgTv.getLayout();
            if (l != null && l.getLineCount() > 0 && l.getEllipsisCount(l.getLineCount() - 1) > 0) {
                readAll.setVisibility(View.VISIBLE);
            }
        });

        MusePlush3DView pv = host.obtainHeroPlush();
        if (host.config != null) pv.setOutfitIndex(host.config.getEdisonOutfit());
        pv.setThemeAccentColor(host.ACCENT);
        pv.setActivityProp(host.proactiveProp);
        pv.setState("idle");
        pv.setEmotion(host.currentEmotion);
        pv.setInteractionListener(bigJump -> host.ui.post(() -> {
            host.buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (host.sound != null) {
                if (bigJump) host.sound.playNotify();
                else host.sound.playWheelTick();
            }
        }));
        host.activePlushAvatar = pv;
        col.addView(pv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout btnRow = new LinearLayout(host);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        TextView replyBtn = host.makeGlassPill("● REPLY");
        replyBtn.setTextColor(host.ACCENT);
        replyBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            host.proactiveMessage = "";
            host.proactiveTag = "";
            host.handsFreeRecording = true;
            host.startPttTurn();
        });

        TextView dismissBtn = host.makeGlassPill("DISMISS");
        dismissBtn.setTextColor(HomeActivity.DIM);
        dismissBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.proactiveMessage = "";
            host.proactiveTag = "";
            host.proactiveProp = MusePlush3DView.PROP_NONE;
            host.renderHero();
        });

        btnRow.addView(replyBtn);
        btnRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(8), 1));
        btnRow.addView(dismissBtn);
        col.addView(btnRow);
        return col;
    }

    private TextView makePagerArrow(String glyph, boolean enabled, Runnable onTap) {
        TextView tv = new TextView(host);
        tv.setText(glyph);
        tv.setTextColor(enabled ? HomeActivity.FG : HomeActivity.BORDER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setPadding(host.dp(8), host.dp(2), host.dp(8), host.dp(2));
        if (enabled && onTap != null) {
            tv.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                onTap.run();
            });
        }
        return tv;
    }
}
