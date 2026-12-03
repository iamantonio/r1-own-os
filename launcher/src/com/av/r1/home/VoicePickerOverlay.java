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

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Full-screen dark ElevenLabs voice picker for 05 SYS.
 * Swaps the active voice live on the VPS Gateway without restarting or dropping WebSocket.
 */
public final class VoicePickerOverlay extends LinearLayout {
    public interface Callback {
        void onVoicePicked(String voiceId, String voiceName);
        void onClose();
    }

    private static final int BG = 0xF608080A;
    private static final int SURFACE = 0xFF131216;
    private static final int BORDER = 0xFF252320;
    private static final int FG = 0xFFF3EFE6;
    private static final int DIM = 0xFF7B766E;
    private static final int ACCENT = 0xFFE8A838;

    private final LinearLayout list;
    private final TextView statusTv;
    private Callback callback;

    public VoicePickerOverlay(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setBackgroundColor(BG);
        setPadding(dp(16), dp(18), dp(16), dp(14));
        setClickable(true);
        setFocusable(true);

        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setOrientation(HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(ctx);
        title.setText("ELEVENLABS VOICE");
        title.setTextColor(ACCENT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.15f);

        TextView close = new TextView(ctx);
        close.setText("CLOSE");
        close.setTextColor(DIM);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        close.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        close.setPadding(dp(10), dp(4), dp(2), dp(4));
        close.setOnClickListener(v -> {
            setVisibility(View.GONE);
            if (callback != null) callback.onClose();
        });

        hdr.addView(title, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(close);
        addView(hdr);

        statusTv = new TextView(ctx);
        statusTv.setTextColor(DIM);
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        statusTv.setTypeface(Typeface.MONOSPACE);
        statusTv.setPadding(0, dp(4), 0, dp(10));
        addView(statusTv);

        ScrollView sv = new ScrollView(ctx);
        sv.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(ctx);
        list.setOrientation(VERTICAL);
        sv.addView(list);
        addView(sv, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    public void showLoading(Callback cb) {
        this.callback = cb;
        list.removeAllViews();
        statusTv.setText("LOADING VOICES FROM VPS…");
        setVisibility(View.VISIBLE);
    }

    public void showError(String err) {
        list.removeAllViews();
        statusTv.setText("ERROR: " + err);
    }

    public void showVoices(String currentId, JSONArray voices) {
        list.removeAllViews();
        if (voices == null || voices.length() == 0) {
            statusTv.setText("NO ELEVENLABS VOICES CONFIGURED");
            return;
        }
        statusTv.setText(voices.length() + " VOICES · TAP TO SWITCH LIVE");

        for (int i = 0; i < voices.length(); i++) {
            JSONObject v = voices.optJSONObject(i);
            if (v == null) continue;
            final String id = v.optString("id", "");
            final String name = v.optString("name", "Voice");
            final String cat = v.optString("category", "");
            boolean active = id.equals(currentId);

            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(rowBg(active));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(6);

            LinearLayout col = new LinearLayout(getContext());
            col.setOrientation(VERTICAL);

            TextView nameTv = new TextView(getContext());
            nameTv.setText(name);
            nameTv.setTextColor(active ? ACCENT : FG);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));

            TextView catTv = new TextView(getContext());
            catTv.setText(cat.toUpperCase());
            catTv.setTextColor(DIM);
            catTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            catTv.setTypeface(Typeface.MONOSPACE);
            catTv.setLetterSpacing(0.10f);

            col.addView(nameTv);
            col.addView(catTv);
            row.addView(col, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (active) {
                TextView badge = new TextView(getContext());
                badge.setText("ACTIVE");
                badge.setTextColor(ACCENT);
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                row.addView(badge);
            }

            row.setOnClickListener(view -> {
                setVisibility(View.GONE);
                if (callback != null) callback.onVoicePicked(id, name);
            });
            list.addView(row, rlp);
        }
    }

    private GradientDrawable rowBg(boolean active) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(SURFACE);
        d.setCornerRadius(dp(8));
        d.setStroke(dp(1), active ? ACCENT : BORDER);
        return d;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
