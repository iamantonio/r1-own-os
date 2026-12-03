package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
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
 * Muse Charm-style Waveform Pill Voice Picker overlay (Image 3 left!).
 *
 * Features:
 * - Clean header displaying active voice label + vibrant circular green checkmark (✓) to confirm
 * - Connected Play/Pause circular icon + rounded dark waveform capsules with animated white bars
 * - Swaps the active voice live on the VPS Gateway without restarting or dropping WebSocket
 */
public final class VoicePickerOverlay extends LinearLayout {
    public interface Callback {
        void onVoicePicked(String voiceId, String voiceName);
        void onClose();
    }

    private static final int BG = 0xFF060608;
    private static final int FG = 0xFFF3EFE6;
    private static final int DIM = 0xFF7B766E;
    private static final int GREEN_OK = 0xFF24C46B;

    private final TextView titleTv;
    private final TextView checkBtn;
    private final TextView statusTv;
    private final LinearLayout list;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Callback callback;
    private int accentColor = 0xFFE8A838;
    private String selectedId = "";
    private String selectedName = "OPTION 1";
    private int playingIdx = -1;
    private float animPhase = 0f;
    private boolean animating = false;

    private final Runnable animTick = new Runnable() {
        @Override public void run() {
            if (!animating || getVisibility() != View.VISIBLE) return;
            animPhase += 0.25f;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                if (child instanceof VoiceCapsuleRow) {
                    ((VoiceCapsuleRow) child).setAnimPhase(animPhase);
                }
            }
            ui.postDelayed(this, 36L);
        }
    };

    public VoicePickerOverlay(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setBackgroundColor(BG);
        setPadding(dp(18), dp(18), dp(18), dp(14));
        setClickable(true);
        setFocusable(true);

        // Top header: voice option title + vibrant circular green ✓ button + subtle ✕
        LinearLayout hdr = new LinearLayout(ctx);
        hdr.setOrientation(HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView closeTv = new TextView(ctx);
        closeTv.setText("✕");
        closeTv.setTextColor(DIM);
        closeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        closeTv.setPadding(dp(4), dp(4), dp(10), dp(4));
        closeTv.setOnClickListener(v -> {
            hide();
            if (callback != null) callback.onClose();
        });

        titleTv = new TextView(ctx);
        titleTv.setText("OPTION 1");
        titleTv.setTextColor(FG);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        titleTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        titleTv.setLetterSpacing(0.10f);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleTv.setPadding(dp(6), 0, dp(6), 0);

        checkBtn = new TextView(ctx);
        checkBtn.setText("✓");
        checkBtn.setTextColor(Color.WHITE);
        checkBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        checkBtn.setTypeface(Typeface.DEFAULT_BOLD);
        checkBtn.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable okBg = new android.graphics.drawable.GradientDrawable();
        okBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        okBg.setColor(GREEN_OK);
        checkBtn.setBackground(okBg);
        checkBtn.setOnClickListener(v -> {
            hide();
            if (callback != null && !selectedId.isEmpty()) {
                callback.onVoicePicked(selectedId, selectedName);
            } else if (callback != null) {
                callback.onClose();
            }
        });

        hdr.addView(closeTv);
        hdr.addView(titleTv, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(checkBtn, new LayoutParams(dp(36), dp(36)));
        addView(hdr);

        statusTv = new TextView(ctx);
        statusTv.setTextColor(DIM);
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        statusTv.setTypeface(Typeface.MONOSPACE);
        statusTv.setLetterSpacing(0.12f);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, dp(6), 0, dp(12));
        addView(statusTv);

        ScrollView sv = new ScrollView(ctx);
        sv.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(ctx);
        list.setOrientation(VERTICAL);
        sv.addView(list);
        addView(sv, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    public void setAccentColor(int argb) {
        this.accentColor = argb;
        invalidate();
    }

    private void hide() {
        animating = false;
        ui.removeCallbacks(animTick);
        setVisibility(View.GONE);
    }

    public void showLoading(Callback cb) {
        this.callback = cb;
        list.removeAllViews();
        titleTv.setText("VOICE");
        statusTv.setText("LOADING VOICES FROM GATEWAY…");
        setVisibility(View.VISIBLE);
    }

    public void showError(String err) {
        list.removeAllViews();
        statusTv.setText("OFFLINE · " + err);
    }

    public void showVoices(String currentId, JSONArray voices) {
        list.removeAllViews();
        if (voices == null || voices.length() == 0) {
            statusTv.setText("NO VOICES CONFIGURED");
            return;
        }
        selectedId = (currentId == null) ? "" : currentId;
        selectedName = "OPTION 1";
        playingIdx = 0;

        for (int i = 0; i < voices.length(); i++) {
            JSONObject v = voices.optJSONObject(i);
            if (v == null) continue;
            final int rowIdx = i;
            final String id = v.optString("id", "");
            final String name = v.optString("name", "Option " + (i + 1));
            final String cat = v.optString("category", "");
            boolean active = id.equals(currentId) || (selectedId.isEmpty() && i == 0);
            if (active) {
                selectedId = id;
                selectedName = name;
                playingIdx = i;
                titleTv.setText(name.toUpperCase());
            }

            VoiceCapsuleRow row = new VoiceCapsuleRow(getContext(), i, name, cat, accentColor);
            row.setSelectedState(active);
            row.setOnClickListener(view -> {
                if (id.equals(selectedId)) {
                    // Second tap on active voice confirms & applies immediately!
                    hide();
                    if (callback != null) callback.onVoicePicked(id, name);
                    return;
                }
                selectedId = id;
                selectedName = name;
                playingIdx = rowIdx;
                titleTv.setText(name.toUpperCase());
                statusTv.setText("TAP ✓ TO APPLY · " + name.toUpperCase());
                for (int k = 0; k < list.getChildCount(); k++) {
                    View ch = list.getChildAt(k);
                    if (ch instanceof VoiceCapsuleRow) {
                        ((VoiceCapsuleRow) ch).setSelectedState(k == rowIdx);
                    }
                }
            });

            LayoutParams rlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(74));
            rlp.bottomMargin = dp(10);
            list.addView(row, rlp);
        }

        statusTv.setText(voices.length() + " VOICES · TAP ROW OR ✓ TO APPLY");
        animating = true;
        ui.removeCallbacks(animTick);
        ui.post(animTick);
    }

    /**
     * Connected Play/Pause circle + wide waveform pill matching Muse Charm Voice Picker (Image 3 left!).
     */
    private static final class VoiceCapsuleRow extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path playTri = new Path();
        private final float[] pattern = new float[13];

        private final String name;
        private final String sub;
        private final int accent;
        private boolean selected = false;
        private float phase = 0f;

        VoiceCapsuleRow(Context ctx, int seed, String name, String sub, int accent) {
            super(ctx);
            this.name = name;
            this.sub = sub;
            this.accent = accent;
            // Deterministic sculpted audio waveform silhouette per voice
            for (int i = 0; i < pattern.length; i++) {
                float env = (float) Math.sin((i + 0.5f) / pattern.length * Math.PI);
                float h = 0.25f + 0.75f * env * (0.45f + 0.55f * (float) Math.abs(Math.sin((seed + 1) * 2.1f + i * 1.37f)));
                pattern[i] = Math.max(0.18f, Math.min(1.0f, h));
            }
        }

        void setSelectedState(boolean sel) {
            this.selected = sel;
            invalidate();
        }

        void setAnimPhase(float p) {
            if (selected) {
                this.phase = p;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            float cy = h * 0.5f;
            float pillR = h * 0.44f;
            float playCx = pillR + 4f;
            float waveLeft = playCx + pillR * 1.18f;
            float waveRight = w - 4f;

            // Dark sleek charcoal connected capsule (Play circle + narrow organic bridge + Waveform pill!)
            int bgCol = selected ? 0xFF2B2A30 : 0xFF1A191F;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bgCol);

            // Bridge neck connecting Play button to Waveform pill (exact Image 3 left silhouette!)
            rect.set(playCx, cy - pillR * 0.46f, waveLeft + pillR * 0.6f, cy + pillR * 0.46f);
            canvas.drawRect(rect, paint);

            // Left circular play/pause button
            canvas.drawCircle(playCx, cy, pillR, paint);

            // Right rounded waveform capsule
            rect.set(waveLeft, cy - pillR, waveRight, cy + pillR);
            canvas.drawRoundRect(rect, pillR, pillR, paint);

            // Subtle accent outline when active
            if (selected) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.5f);
                paint.setColor((accent & 0x00FFFFFF) | 0x88000000);
                canvas.drawRoundRect(rect, pillR, pillR, paint);
                paint.setStyle(Paint.Style.FILL);
            }

            // Crisp Play (▶) or active Pause (||) icon inside left circle
            paint.setColor(selected ? Color.WHITE : 0xFFD4CFC6);
            if (selected) {
                float bw = pillR * 0.19f;
                float bh = pillR * 0.68f;
                float gap = pillR * 0.14f;
                rect.set(playCx - gap - bw, cy - bh * 0.5f, playCx - gap, cy + bh * 0.5f);
                canvas.drawRoundRect(rect, bw * 0.4f, bw * 0.4f, paint);
                rect.set(playCx + gap, cy - bh * 0.5f, playCx + gap + bw, cy + bh * 0.5f);
                canvas.drawRoundRect(rect, bw * 0.4f, bw * 0.4f, paint);
            } else {
                float tr = pillR * 0.36f;
                playTri.reset();
                playTri.moveTo(playCx - tr * 0.6f, cy - tr * 0.85f);
                playTri.lineTo(playCx + tr * 0.95f, cy);
                playTri.lineTo(playCx - tr * 0.6f, cy + tr * 0.85f);
                playTri.close();
                canvas.drawPath(playTri, paint);
            }

            // 13 crisp white vertical waveform bars inside right capsule (animated when selected!)
            float innerL = waveLeft + pillR * 0.55f;
            float innerR = waveRight - pillR * 0.55f;
            float span = Math.max(20f, innerR - innerL);
            int n = pattern.length;
            float barW = Math.max(4f, span / (n * 2.05f));
            float step = (span - barW) / (n - 1);
            float maxBarH = pillR * 1.18f;

            paint.setColor(selected ? Color.WHITE : 0xFFC5C0B8);
            for (int i = 0; i < n; i++) {
                float amp = pattern[i];
                if (selected) {
                    float pulse = 0.62f + 0.38f * (float) Math.sin(phase * 1.35f + i * 0.72f);
                    amp = Math.max(0.18f, Math.min(1.0f, amp * (0.45f + 0.65f * pulse)));
                }
                float bh = Math.max(barW * 1.1f, maxBarH * amp);
                float x = innerL + i * step;
                rect.set(x, cy - bh * 0.5f - (selected ? 4f : 4f), x + barW, cy + bh * 0.5f - 4f);
                canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, paint);
            }

            // Clean subtle voice name caption tucked neatly inside the waveform pill
            textPaint.setTypeface(Typeface.MONOSPACE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(h * 0.135f);
            textPaint.setLetterSpacing(0.06f);
            textPaint.setColor(selected ? accent : 0xFF8C867C);
            String label = name.toUpperCase();
            if (label.length() > 20) label = label.substring(0, 19) + "…";
            canvas.drawText(label, (waveLeft + waveRight) * 0.5f, h - h * 0.12f, textPaint);
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
