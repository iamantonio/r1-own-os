package com.av.r1.home;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-screen dark tactile 4-digit PIN keypad sized specifically for the 2.88" 480x640 R1 display.
 * Replaces blinding-white stock Android AlertDialogs for high-stakes Agent approvals.
 */
public final class PinPadOverlay extends LinearLayout {
    public interface Callback {
        void onPinComplete(String pin);
        void onCancel();
    }

    private static final int BG = 0xF508080A;
    private static final int KEY_BG = 0xFF17161B;
    private static final int KEY_BORDER = 0xFF2A2824;
    private static final int FG = 0xFFF3EFE6;
    private static final int DIM = 0xFF7D786F;
    private static final int ACCENT = 0xFFE8A838;

    private final TextView titleTv;
    private final TextView detailTv;
    private final TextView dotsTv;
    private final StringBuilder entered = new StringBuilder();
    private Callback callback;
    /**
     * Hardware entry: the wheel picks the next digit and the side button enters
     * it, so an approval never needs the touchscreen. -1 until the wheel moves.
     * The digit is shown only while it is being chosen, then becomes a dot.
     */
    private int wheelDigit = -1;

    public PinPadOverlay(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setBackgroundColor(BG);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setPadding(dp(16), dp(22), dp(16), dp(16));
        setClickable(true);
        setFocusable(true);

        TextView tag = new TextView(ctx);
        tag.setText("APPROVAL PIN");
        tag.setTextColor(ACCENT);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tag.setLetterSpacing(0.18f);
        tag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        addView(tag);

        titleTv = new TextView(ctx);
        titleTv.setTextColor(FG);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, dp(4), 0, dp(10));
        addView(titleTv);

        // What is being approved (e.g. the agent prompt), so a PIN is never typed blind.
        detailTv = new TextView(ctx);
        detailTv.setTextColor(0xFFB8B2A6);
        detailTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        detailTv.setGravity(Gravity.CENTER);
        detailTv.setMaxLines(4);
        detailTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detailTv.setPadding(dp(4), 0, dp(4), dp(8));
        detailTv.setVisibility(View.GONE);
        addView(detailTv);

        dotsTv = new TextView(ctx);
        dotsTv.setTextColor(ACCENT);
        dotsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
        dotsTv.setLetterSpacing(0.35f);
        dotsTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        dotsTv.setGravity(Gravity.CENTER);
        dotsTv.setPadding(0, dp(2), 0, dp(4));
        addView(dotsTv);

        TextView hint = new TextView(ctx);
        hint.setText("WHEEL · PICK DIGIT   SIDE · ENTER");
        hint.setTextColor(DIM);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        hint.setLetterSpacing(0.12f);
        hint.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(10));
        addView(hint);

        String[][] rows = {
                { "1", "2", "3" },
                { "4", "5", "6" },
                { "7", "8", "9" },
                { "CLR", "0", "⌫" }
        };

        for (String[] r : rows) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(HORIZONTAL);
            LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            rlp.bottomMargin = dp(6);
            for (final String k : r) {
                TextView btn = new TextView(ctx);
                btn.setText(k);
                btn.setGravity(Gravity.CENTER);
                btn.setTextColor("CLR".equals(k) ? DIM : FG);
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, "CLR".equals(k) ? 11f : 18f);
                btn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                btn.setBackground(keyBg());
                btn.setOnClickListener(v -> onKey(k));
                LayoutParams blp = new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                blp.setMargins(dp(3), 0, dp(3), 0);
                row.addView(btn, blp);
            }
            addView(row, rlp);
        }

        TextView cancel = new TextView(ctx);
        cancel.setText("CANCEL");
        cancel.setGravity(Gravity.CENTER);
        cancel.setTextColor(DIM);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        cancel.setLetterSpacing(0.14f);
        cancel.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        cancel.setPadding(dp(8), dp(10), dp(8), dp(6));
        cancel.setOnClickListener(v -> {
            setVisibility(View.GONE);
            if (callback != null) callback.onCancel();
        });
        addView(cancel, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        renderDots();
    }

    public void show(String actionTitle, Callback cb) {
        show(actionTitle, null, cb);
    }

    /** @param detail what is being approved, shown under the title (null for none) */
    public void show(String actionTitle, String detail, Callback cb) {
        this.callback = cb;
        boolean hasDetail = detail != null && !detail.trim().isEmpty();
        detailTv.setText(hasDetail ? detail.trim() : "");
        detailTv.setVisibility(hasDetail ? View.VISIBLE : View.GONE);
        entered.setLength(0);
        wheelDigit = -1;
        titleTv.setText(actionTitle);
        renderDots();
        setVisibility(View.VISIBLE);
        bringToFront(); // input goes to the top layer; make sure that is this pad
    }

    /** Close without a PIN (side-button hold). */
    public void cancel() {
        setVisibility(View.GONE);
        if (callback != null) callback.onCancel();
    }

    private void onKey(String k) {
        wheelDigit = -1;
        if ("CLR".equals(k)) {
            entered.setLength(0);
        } else if ("⌫".equals(k)) {
            if (entered.length() > 0) entered.deleteCharAt(entered.length() - 1);
        } else if (entered.length() < 4) {
            entered.append(k);
        }
        renderDots();
        if (entered.length() == 4) {
            String pin = entered.toString();
            setVisibility(View.GONE);
            if (callback != null) callback.onPinComplete(pin);
        }
    }

    /** Wheel step while the pad is open: cycle the digit for the next slot. */
    public void onWheel(int dir) {
        wheelDigit = wheelDigit < 0 ? (dir > 0 ? 0 : 9) : (wheelDigit + dir + 10) % 10;
        renderDots();
    }

    /**
     * Side button while the pad is open: enter the digit the wheel picked.
     * Ignored until the wheel has moved for this slot, so presses in a pocket
     * can't enter 0000 or burn the shared wrong-PIN lockout.
     *
     * @return true if a digit was entered
     */
    public boolean onSelectPress() {
        if (wheelDigit < 0) return false;
        int d = wheelDigit;
        wheelDigit = -1;
        onKey(String.valueOf(d));
        return true;
    }

    private void renderDots() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (i < entered.length()) sb.append("●");
            else if (i == entered.length() && wheelDigit >= 0) sb.append(wheelDigit);
            else sb.append("○");
        }
        dotsTv.setText(sb.toString());
    }

    private GradientDrawable keyBg() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(KEY_BG);
        d.setCornerRadius(dp(8));
        d.setStroke(dp(1), KEY_BORDER);
        return d;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
