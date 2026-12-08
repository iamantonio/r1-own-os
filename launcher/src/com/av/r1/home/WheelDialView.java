package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * Right-edge hardware-synchronized wheel notch dial (inspired by Apple Watch Crown & TE encoders).
 * Hugs the physical scroll-wheel side of the R1 bezel so the screen needs zero horizontal tab bars.
 * Supports configurable notch count (default 5), glowing active notch, and pulse state when awake/recording.
 */
public final class WheelDialView extends View {
    private static final int DIM = 0xFF273140;
    private static final int ACTIVE_REC = 0xFFF97316;
    private static final int ACTIVE_AWAKE = 0xFF10B981;

    private int count = 5;
    private int accentColor = 0xFF38BDF8;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private float animatedPos = 0f;
    private int targetIdx = 0;
    private boolean recording = false;
    private boolean awake = false;

    public WheelDialView(Context ctx) {
        super(ctx);
    }

    public void setCount(int count) {
        int clamped = Math.max(2, Math.min(count, 10));
        if (this.count != clamped) {
            this.count = clamped;
            if (targetIdx >= clamped) targetIdx = clamped - 1;
            if (animatedPos >= clamped) animatedPos = clamped - 1;
            invalidate();
        }
    }

    public void setAccentColor(int argb) {
        this.accentColor = argb;
        invalidate();
    }

    public void setActiveIndex(int idx) {
        this.targetIdx = Math.max(0, Math.min(idx, count - 1));
        invalidate();
    }

    public void setRecording(boolean rec) {
        if (this.recording != rec) {
            this.recording = rec;
            invalidate();
        }
    }

    public void setAwake(boolean awake) {
        if (this.awake != awake) {
            this.awake = awake;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // Smooth spring-like interpolation toward target notch
        float diff = targetIdx - animatedPos;
        boolean anim = false;
        if (Math.abs(diff) > 0.01f) {
            animatedPos += diff * 0.28f;
            anim = true;
        } else {
            animatedPos = targetIdx;
        }

        float pulse = 0f;
        if (recording || awake) {
            float t = (SystemClock.uptimeMillis() % 1400L) / 1400f;
            pulse = 0.5f + 0.5f * (float) Math.sin(t * Math.PI * 2.0);
            anim = true;
        }

        float cx = w * 0.55f;
        float span = h * 0.40f;
        float top = (h - span) / 2f;
        float step = (count > 1) ? span / (count - 1) : 0f;

        int activeColor = recording ? ACTIVE_REC : (awake ? ACTIVE_AWAKE : accentColor);

        for (int i = 0; i < count; i++) {
            float cy = top + i * step;
            float dist = Math.abs(animatedPos - i);
            float active = Math.max(0f, 1f - dist);
            float notchH = 4.5f + active * (16f + pulse * 3.5f);
            float notchW = 3f + active * 2.4f;

            if (active > 0.35f) {
                // Soft outer glow halo around active notch
                glowPaint.setColor(activeColor);
                glowPaint.setAlpha((int) (active * (68 + 52 * pulse)));
                float gw = notchW + 4.5f + pulse * 2f;
                float gh = notchH + 5f + pulse * 2.5f;
                rect.set(cx - gw / 2f, cy - gh / 2f, cx + gw / 2f, cy + gh / 2f);
                canvas.drawRoundRect(rect, gw / 2f, gw / 2f, glowPaint);
            }

            paint.setColor(active > 0.5f ? activeColor : DIM);
            paint.setAlpha(active > 0.5f ? 255 : 175);
            rect.set(cx - notchW / 2f, cy - notchH / 2f, cx + notchW / 2f, cy + notchH / 2f);
            canvas.drawRoundRect(rect, notchW / 2f, notchW / 2f, paint);
        }

        if (anim) {
            postInvalidateOnAnimation();
        }
    }
}
