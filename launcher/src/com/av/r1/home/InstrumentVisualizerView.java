package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 60fps kinetic hardware instrument visualizer:
 * - idle: calm minimal breathing dot-matrix pulse
 * - listening: live coral-red reactive spectrum bars driven by mic RMS
 * - thinking: smooth amber harmonic orbiting wave
 * - speaking: luminous cream-white voice ribbon
 */
public final class InstrumentVisualizerView extends View {
    private static final int BARS = 29;
    private static final int COLOR_IDLE = 0xFF2D2A26;
    private static final int COLOR_LISTEN = 0xFFE05A47;
    private static final int COLOR_THINK = 0xFFE8A838;
    private static final int COLOR_SPEAK = 0xFFF3EFE6;

    private final float[] levels = new float[BARS];
    private final float[] target = new float[BARS];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pill = new RectF();

    private String state = "idle";
    private float phase = 0f;

    public InstrumentVisualizerView(Context ctx) {
        super(ctx);
        for (int i = 0; i < BARS; i++) {
            levels[i] = 0.08f;
            target[i] = 0.08f;
        }
    }

    public void setState(String next) {
        this.state = next == null ? "idle" : next;
        if ("idle".equals(this.state)) {
            for (int i = 0; i < BARS; i++) target[i] = 0.08f;
        }
        postInvalidateOnAnimation();
    }

    public void pushMicLevel(float rmsNorm) {
        // Center-weighted symmetric spectrum burst so voice looks organic and balanced
        int mid = BARS / 2;
        for (int i = 0; i < mid; i++) {
            target[i] = target[i + 1] * 0.92f;
            target[BARS - 1 - i] = target[BARS - 2 - i] * 0.92f;
        }
        float v = Math.max(0.14f, Math.min(1f, rmsNorm * 1.45f));
        target[mid] = v;
        if (mid - 1 >= 0) target[mid - 1] = Math.max(target[mid - 1], v * 0.85f);
        if (mid + 1 < BARS) target[mid + 1] = Math.max(target[mid + 1], v * 0.85f);
        postInvalidateOnAnimation();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        phase += 0.14f;
        boolean animate = false;

        if ("thinking".equals(state)) {
            animate = true;
            for (int i = 0; i < BARS; i++) {
                float u = (float) i / (BARS - 1);
                float env = (float) Math.sin(u * Math.PI);
                float wave = 0.20f + 0.62f * (float) Math.abs(Math.sin(phase * 1.15f - i * 0.34f));
                target[i] = Math.max(0.08f, wave * (0.35f + 0.65f * env));
            }
        } else if ("speaking".equals(state)) {
            animate = true;
            for (int i = 0; i < BARS; i++) {
                float u = (float) i / (BARS - 1);
                float env = (float) Math.sin(u * Math.PI);
                float w1 = (float) Math.sin(phase * 1.6f + i * 0.55f);
                float w2 = (float) Math.cos(phase * 0.9f - i * 0.28f);
                target[i] = Math.max(0.10f, (0.32f + 0.58f * Math.abs(w1 * 0.65f + w2 * 0.35f)) * (0.3f + 0.7f * env));
            }
        } else if ("listening".equals(state)) {
            animate = true;
            for (int i = 0; i < BARS; i++) {
                target[i] = Math.max(0.10f, target[i] * 0.95f);
            }
        }

        float step = (float) w / BARS;
        float barW = Math.max(3.5f, step * 0.42f);
        float cy = h / 2f;
        float maxHalf = h * 0.46f;

        int color = COLOR_IDLE;
        if ("listening".equals(state)) color = COLOR_LISTEN;
        else if ("thinking".equals(state)) color = COLOR_THINK;
        else if ("speaking".equals(state)) color = COLOR_SPEAK;
        paint.setColor(color);

        for (int i = 0; i < BARS; i++) {
            float d = target[i] - levels[i];
            if (Math.abs(d) > 0.005f) {
                levels[i] += d * 0.34f;
                animate = true;
            } else {
                levels[i] = target[i];
            }

            float cx = step * i + step / 2f;
            float half = Math.max(barW / 2f, levels[i] * maxHalf);
            if ("idle".equals(state)) {
                int mid = BARS / 2;
                float dist = Math.abs(i - mid) / (float) mid;
                paint.setAlpha((int) (95 + (1f - dist) * 115));
            } else {
                paint.setAlpha(255);
            }
            pill.set(cx - barW / 2f, cy - half, cx + barW / 2f, cy + half);
            canvas.drawRoundRect(pill, barW / 2f, barW / 2f, paint);
        }

        if (animate) {
            postInvalidateOnAnimation();
        }
    }
}
