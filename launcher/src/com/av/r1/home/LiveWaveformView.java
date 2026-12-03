package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * Circular amber-gold live audio waveform badge for the vibrant yellow LIVE Memo Recorder
 * (matches Image 2's iconic 5-bar bold espresso waveform reacting smoothly to mic energy!).
 */
public final class LiveWaveformView extends View {
    private static final float[] BASE_WEIGHTS = { 0.42f, 0.72f, 1.00f, 0.56f, 0.78f };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF barRect = new RectF();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float[] barLevels = { 0.35f, 0.55f, 0.85f, 0.45f, 0.60f };

    private volatile float targetEnergy = 0.25f;
    private float phase = 0f;
    private boolean active = false;
    private int circleColor = 0xFFF2AA00;
    private int barColor = 0xFF2A1900;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active) return;
            phase += 0.24f;
            float e = Math.max(0.16f, Math.min(1.0f, targetEnergy));
            targetEnergy *= 0.86f;
            for (int i = 0; i < barLevels.length; i++) {
                float wave = 0.55f + 0.45f * (float) Math.sin(phase * (1.2f + i * 0.31f) + i * 1.4f);
                float want = Math.max(0.18f, Math.min(1.0f, BASE_WEIGHTS[i] * (0.34f + 0.76f * e * wave)));
                barLevels[i] += (want - barLevels[i]) * 0.35f;
            }
            invalidate();
            ui.postDelayed(this, 33L);
        }
    };

    public LiveWaveformView(Context ctx) {
        super(ctx);
    }

    public void setColors(int circleArgb, int barArgb) {
        this.circleColor = circleArgb;
        this.barColor = barArgb;
        invalidate();
    }

    public void pushEnergy(float rmsNorm) {
        float boosted = Math.min(1.0f, Math.max(0.12f, rmsNorm * 2.4f));
        if (boosted > targetEnergy) targetEnergy = boosted;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        active = true;
        ui.post(tick);
    }

    @Override protected void onDetachedFromWindow() {
        active = false;
        ui.removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f, cy = h * 0.5f;
        float radius = Math.min(w, h) * 0.48f;

        // Warm amber-gold circle backdrop
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(circleColor);
        canvas.drawCircle(cx, cy, radius, paint);

        // Bold dark-espresso 5-bar symmetrical rounded waveform
        paint.setColor(barColor);
        int n = barLevels.length;
        float totalW = radius * 1.18f;
        float barW = totalW / (n * 1.85f);
        float gap = (totalW - n * barW) / (n - 1);
        float startX = cx - totalW * 0.5f;
        float maxH = radius * 1.06f;

        for (int i = 0; i < n; i++) {
            float bh = Math.max(barW * 1.15f, maxH * barLevels[i]);
            float x = startX + i * (barW + gap);
            barRect.set(x, cy - bh * 0.5f, x + barW, cy + bh * 0.5f);
            canvas.drawRoundRect(barRect, barW * 0.5f, barW * 0.5f, paint);
        }
    }
}
