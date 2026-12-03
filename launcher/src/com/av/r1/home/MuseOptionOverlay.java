package com.av.r1.home;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Scroll-wheel and touch interactive multiple-choice picker for Muse `kind: "option"` widgets.
 */
public final class MuseOptionOverlay extends LinearLayout {
    public interface Callback {
        void onOptionChosen(String promptId, String widgetId, String messageId,
                            int optionIndex, String optionText, int stateVersion);
        void onDismissed();
    }

    private static final int BG = 0xF508080A;
    private static final int SURFACE = 0xFF141318;
    private static final int SEL_BG = 0xFF2A2112;
    private static final int BORDER = 0xFF292622;
    private static final int FG = 0xFFF5F2EB;
    private static final int DIM = 0xFF888278;
    private static final int ACCENT = 0xFFE8A838;

    private final TextView questionTv;
    private final LinearLayout list;
    private final ScrollView scroller;
    private final List<TextView> rows = new ArrayList<>();
    private final List<String> options = new ArrayList<>();

    private Callback callback;
    private String promptId = "";
    private String widgetId = "";
    private String messageId = "";
    private int stateVersion = 0;
    private int selectedIdx = 0;

    public MuseOptionOverlay(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setBackgroundColor(BG);
        setPadding(dp(16), dp(18), dp(16), dp(14));
        setClickable(true);
        setFocusable(true);

        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setOrientation(HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(ctx);
        badge.setText("MUSE OPTIONS · WHEEL OR TAP");
        badge.setTextColor(ACCENT);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setLetterSpacing(0.14f);

        TextView close = new TextView(ctx);
        close.setText("LATER");
        close.setTextColor(DIM);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        close.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        close.setPadding(dp(10), dp(4), dp(2), dp(4));
        close.setOnClickListener(v -> {
            setVisibility(View.GONE);
            if (callback != null) callback.onDismissed();
        });

        hdr.addView(badge, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(close);
        addView(hdr);

        questionTv = new TextView(ctx);
        questionTv.setTextColor(FG);
        questionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        questionTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        questionTv.setLineSpacing(dp(4), 1.0f);
        questionTv.setPadding(0, dp(10), 0, dp(12));
        addView(questionTv);

        scroller = new ScrollView(ctx);
        scroller.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(ctx);
        list.setOrientation(VERTICAL);
        scroller.addView(list);
        addView(scroller, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(ctx);
        hint.setText("ROLL WHEEL TO HIGHLIGHT · TAP OPTION OR SIDE BTN TO PICK");
        hint.setTextColor(DIM);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f);
        hint.setTypeface(Typeface.MONOSPACE);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(8), 0, 0);
        addView(hint);
    }

    public void show(String promptId, String widgetId, String messageId, String question,
                     List<String> opts, int stateVersion, Callback cb) {
        this.promptId = promptId != null ? promptId : "";
        this.widgetId = widgetId != null ? widgetId : "";
        this.messageId = messageId != null ? messageId : "";
        this.stateVersion = stateVersion;
        this.callback = cb;
        this.options.clear();
        if (opts != null) this.options.addAll(opts);
        this.selectedIdx = 0;

        questionTv.setText(question != null && !question.isEmpty() ? question : "Choose an option");
        list.removeAllViews();
        rows.clear();

        for (int i = 0; i < options.size(); i++) {
            final int idx = i;
            TextView tv = new TextView(getContext());
            tv.setText((i + 1) + ".  " + options.get(i));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            tv.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL);
            tv.setPadding(dp(12), dp(11), dp(12), dp(11));
            tv.setOnClickListener(v -> choose(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            list.addView(tv, lp);
            rows.add(tv);
        }
        renderSelection();
        setVisibility(View.VISIBLE);
    }

    public boolean moveSelection(int delta) {
        if (getVisibility() != View.VISIBLE || options.isEmpty()) return false;
        selectedIdx = Math.max(0, Math.min(options.size() - 1, selectedIdx + delta));
        renderSelection();
        if (selectedIdx < rows.size()) {
            final View row = rows.get(selectedIdx);
            scroller.post(() -> scroller.smoothScrollTo(0, Math.max(0, row.getTop() - dp(32))));
        }
        return true;
    }

    public boolean confirmSelected() {
        if (getVisibility() != View.VISIBLE || options.isEmpty()) return false;
        choose(selectedIdx);
        return true;
    }

    private void choose(int idx) {
        if (idx < 0 || idx >= options.size()) return;
        String chosen = options.get(idx);
        setVisibility(View.GONE);
        if (callback != null) {
            callback.onOptionChosen(promptId, widgetId, messageId, idx, chosen, stateVersion);
        }
    }

    private void renderSelection() {
        for (int i = 0; i < rows.size(); i++) {
            boolean sel = (i == selectedIdx);
            TextView tv = rows.get(i);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(sel ? SEL_BG : SURFACE);
            bg.setStroke(dp(1), sel ? ACCENT : BORDER);
            tv.setBackground(bg);
            tv.setTextColor(sel ? ACCENT : FG);
            tv.setTypeface(Typeface.SANS_SERIF, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
