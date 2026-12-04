package com.av.r1.home;

import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The INTERP mode screen: live interpreter transcript and language picker.
 * Built fresh on each render; reads and writes the activity's state through {@code host}.
 */
final class InterpScreen {
    private final HomeActivity host;

    InterpScreen(HomeActivity host) {
        this.host = host;
    }

    View build() {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(16), host.dp(6), host.dp(24), host.dp(8));

        // Tappable two-way language pair selector
        TextView langPill = host.makeActionBtn("EN  ⇄  " + host.interpLang.toUpperCase() + "  ▾", HomeActivity.SURFACE, host.ACCENT);
        langPill.setOnClickListener(v -> {
            int cur = 0;
            for (int i = 0; i < HomeActivity.INTERP_LANGS.length; i++) {
                if (HomeActivity.INTERP_LANGS[i].equalsIgnoreCase(host.interpLang)) { cur = i; break; }
            }
            host.interpLang = HomeActivity.INTERP_LANGS[(cur + 1) % HomeActivity.INTERP_LANGS.length];
            host.config.setInterpLang(host.interpLang);
            host.buzz(VibrationEffect.EFFECT_TICK);
            if (host.sound != null) host.sound.playWheelTick();
            host.showToastHud("EN ⇄ " + host.interpLang.toUpperCase());
            host.renderCueBar();
            host.renderHero();
        });
        col.addView(langPill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!"idle".equals(host.turnState)) {
            host.activeVis = new InstrumentVisualizerView(host);
            host.activeVis.setState(host.turnState);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, host.dp(36));
            vlp.topMargin = host.dp(10);
            col.addView(host.activeVis, vlp);
        }

        if (host.latestInterpCard == null) {
            LinearLayout emptyBox = new LinearLayout(host);
            emptyBox.setOrientation(LinearLayout.VERTICAL);
            emptyBox.setGravity(Gravity.CENTER);

            TextView title = new TextView(host);
            title.setText("LIVE INTERPRETER");
            title.setTextColor(HomeActivity.FG);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            title.setLetterSpacing(0.16f);

            TextView hint = new TextView(host);
            hint.setText("Speak in English or " + host.interpLang + ".\nEdison auto-detects direction, displays big readable text, and speaks the translation aloud.");
            hint.setTextColor(HomeActivity.DIM);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            hint.setLineSpacing(host.dp(4), 1f);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(host.dp(8), host.dp(10), host.dp(8), 0);

            emptyBox.addView(title);
            emptyBox.addView(hint);
            col.addView(emptyBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return col;
        }

        final CardStore.Card card = host.latestInterpCard;
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 14));
        box.setPadding(host.dp(14), host.dp(12), host.dp(14), host.dp(12));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        blp.topMargin = host.dp(10);

        LinearLayout hdr = new LinearLayout(host);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView dirTv = new TextView(host);
        dirTv.setText(card.title.toUpperCase());
        dirTv.setTextColor(host.ACCENT);
        dirTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        dirTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        dirTv.setLetterSpacing(0.12f);
        hdr.addView(dirTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView playBtn = host.makeTinyNav("▶");
        playBtn.setTextColor(host.ACCENT);
        playBtn.setOnClickListener(v -> host.replayCardAudio(card));
        hdr.addView(playBtn);
        box.addView(hdr);

        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        host.activeScrollView = sv;
        LinearLayout inner = new LinearLayout(host);
        inner.setOrientation(LinearLayout.VERTICAL);

        TextView transTv = new TextView(host);
        transTv.setText(card.body);
        transTv.setTextColor(0xFFF7F4EC);
        transTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        transTv.setLineSpacing(host.dp(5), 1f);
        transTv.setPadding(0, host.dp(10), 0, host.dp(10));
        inner.addView(transTv);

        if (!host.liveTranscript.isEmpty()) {
            TextView origTv = new TextView(host);
            origTv.setText("\"" + host.liveTranscript + "\"");
            origTv.setTextColor(HomeActivity.DIM);
            origTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            origTv.setPadding(0, host.dp(4), 0, 0);
            inner.addView(origTv);
        }

        sv.addView(inner);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col.addView(box, blp);
        return col;
    }
}
