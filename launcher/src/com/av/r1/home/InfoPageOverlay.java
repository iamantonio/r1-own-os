package com.av.r1.home;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * A full-screen read-only page (History, Privacy, full alert messages) for the 480x640 screen.
 * The wheel scrolls it, the side button or a tap on CLOSE dismisses it.
 */
public final class InfoPageOverlay extends LinearLayout {
    private static final int BG = 0xF808080A;
    private static final int FG = 0xFFF3EFE6;
    private static final int DIM = 0xFF7D786F;
    private static final int ACCENT = 0xFFE8A838;

    private final TextView titleTv;
    private final TextView bodyTv;
    private final ScrollView scroll;
    private final float density;

    public InfoPageOverlay(Context ctx) {
        super(ctx);
        density = ctx.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setBackgroundColor(BG);
        setPadding(dp(18), dp(20), dp(22), dp(12));
        setClickable(true);
        setVisibility(View.GONE);

        titleTv = new TextView(ctx);
        titleTv.setTextColor(ACCENT);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        titleTv.setLetterSpacing(0.16f);
        titleTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        titleTv.setPadding(0, 0, 0, dp(10));
        addView(titleTv);

        bodyTv = new TextView(ctx);
        bodyTv.setTextColor(FG);
        bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        bodyTv.setLineSpacing(dp(5), 1f);
        scroll = new ScrollView(ctx);
        scroll.addView(bodyTv);
        addView(scroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView close = new TextView(ctx);
        close.setText("CLOSE · SIDE BUTTON");
        close.setTextColor(DIM);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        close.setLetterSpacing(0.14f);
        close.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, dp(10), 0, dp(4));
        close.setOnClickListener(v -> hide());
        addView(close, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    public void show(String title, CharSequence body) {
        titleTv.setText(title);
        bodyTv.setText(body);
        scroll.scrollTo(0, 0);
        setVisibility(View.VISIBLE);
        bringToFront();
    }

    /**
     * New content for a page that is already open (a slow reply). Keeps its
     * place in the stack: never raises it over an overlay that opened since,
     * such as a Muse confirm whose read timer is running.
     */
    public void update(String title, CharSequence body) {
        titleTv.setText(title);
        bodyTv.setText(body);
        scroll.scrollTo(0, 0);
    }

    public boolean isShowing() {
        return getVisibility() == View.VISIBLE;
    }

    public void scrollStep(int dir) {
        scroll.smoothScrollBy(0, dir * dp(130));
    }

    public void hide() {
        setVisibility(View.GONE);
    }

    private int dp(int v) {
        return Math.round(v * density);
    }
}
