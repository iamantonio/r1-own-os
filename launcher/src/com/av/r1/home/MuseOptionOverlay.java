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

    private static final int BG = 0xFF08080A;
    private static final int SURFACE = 0xFF141318;
    private static final int BORDER = 0xFF292622;
    private static final int FG = 0xFFF5F2EB;
    private static final int DIM = 0xFF888278;
    private static final int ACCENT = 0xFFE8A838;
    private static final int ON_ACCENT = 0xFF14100A;

    private final TextView questionTv;
    private final TextView countTv;
    private final CappedScrollView questionScroll;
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
        setPadding(dp(12), dp(10), dp(12), dp(8));
        setClickable(true);
        setFocusable(true);

        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setOrientation(HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(ctx);
        badge.setText("PICK ONE");
        badge.setTextColor(ACCENT);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setLetterSpacing(0.1f);

        countTv = new TextView(ctx);
        countTv.setTextColor(DIM);
        countTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        countTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        countTv.setPadding(dp(8), 0, dp(8), 0);

        TextView close = new TextView(ctx);
        close.setText("LATER");
        close.setTextColor(DIM);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        close.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        close.setGravity(Gravity.CENTER);
        close.setMinHeight(dp(40));
        close.setPadding(dp(14), dp(6), dp(4), dp(6));
        close.setOnClickListener(v -> {
            setVisibility(View.GONE);
            if (callback != null) callback.onDismissed();
        });

        hdr.addView(badge, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(countTv);
        hdr.addView(close);
        addView(hdr);

        questionTv = new TextView(ctx);
        questionTv.setTextColor(FG);
        questionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        questionTv.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL);
        questionTv.setLineSpacing(dp(2), 1.0f);
        questionTv.setPadding(0, dp(2), 0, dp(6));
        // Long questions used to push the options off screen. Cap the question to about
        // a quarter of the screen; it scrolls by touch while the wheel drives the options.
        questionScroll = new CappedScrollView(ctx, 0.26f);
        questionScroll.setVerticalScrollBarEnabled(true);
        questionScroll.setScrollbarFadingEnabled(false);
        questionScroll.addView(questionTv);
        addView(questionScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        View rule = new View(ctx);
        rule.setBackgroundColor(BORDER);
        LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        rlp.bottomMargin = dp(8);
        addView(rule, rlp);

        scroller = new ScrollView(ctx);
        scroller.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(ctx);
        list.setOrientation(VERTICAL);
        scroller.addView(list);
        addView(scroller, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(ctx);
        hint.setText("WHEEL TO MOVE · SIDE BTN OR TAP TO PICK");
        hint.setTextColor(DIM);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        hint.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, 0);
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

        questionTv.setText(question != null && !question.trim().isEmpty()
                ? stripMarkdown(question.trim()) : "Choose an option");
        questionScroll.scrollTo(0, 0);
        scroller.scrollTo(0, 0);
        list.removeAllViews();
        rows.clear();

        for (int i = 0; i < options.size(); i++) {
            final int idx = i;
            TextView tv = new TextView(getContext());
            tv.setText((i + 1) + "  " + stripMarkdown(options.get(i)));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            tv.setLineSpacing(dp(2), 1.0f);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setMinHeight(dp(52));
            tv.setPadding(dp(14), dp(10), dp(14), dp(10));
            tv.setOnClickListener(v -> choose(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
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
            // Keep the highlighted row fully in view, with a peek of its neighbour.
            scroller.post(() -> {
                int h = scroller.getHeight();
                int y = scroller.getScrollY();
                int peek = dp(24);
                if (row.getTop() - peek < y) {
                    scroller.smoothScrollTo(0, Math.max(0, row.getTop() - peek));
                } else if (row.getBottom() + peek > y + h) {
                    scroller.smoothScrollTo(0, row.getBottom() + peek - h);
                }
            });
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
            bg.setColor(sel ? ACCENT : SURFACE);
            bg.setStroke(dp(sel ? 2 : 1), sel ? ACCENT : BORDER);
            tv.setBackground(bg);
            tv.setTextColor(sel ? ON_ACCENT : FG);
            tv.setTypeface(Typeface.SANS_SERIF, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
        countTv.setText(options.isEmpty() ? "" : (selectedIdx + 1) + "/" + options.size());
    }

    /** Muse text arrives as markdown; the overlay is plain text, so drop emphasis markers. */
    private static String stripMarkdown(String s) {
        return s.replace("**", "").replace("__", "").replace("`", "");
    }

    /** ScrollView whose height never exceeds a fraction of the screen height. */
    private static final class CappedScrollView extends ScrollView {
        private final float fraction;

        CappedScrollView(Context ctx, float fraction) {
            super(ctx);
            this.fraction = fraction;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int cap = Math.round(getResources().getDisplayMetrics().heightPixels * fraction);
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
