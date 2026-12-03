package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Right-edge hardware-synchronized wheel notch dial (inspired by Apple Watch Crown & TE encoders).
 * Hugs the physical scroll-wheel side of the R1 bezel so the screen needs zero horizontal tab bars.
 */
public final class WheelDialView extends View {
    private static final int COUNT = 6;
    private int accentColor = 0xFFE8A838;
    private static final int DIM = 0xFF33302B;
    private static final int ACTIVE_REC = 0xFFE05A47;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private float animatedPos = 0f;
    private int targetIdx = 0;
    private boolean recording = false;

    public WheelDialView(Context ctx) {
        super(ctx);
    }

    public void setAccentColor(int argb) {
        this.accentColor = argb;
        invalidate();
    }

    public void setActiveIndex(int idx) {
        this.targetIdx = Math.max(0, Math.min(idx, COUNT - 1));
        invalidate();
    }

    public void setRecording(boolean rec) {
        this.recording = rec;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // Smooth spring-like interpolation toward target notch
        float diff = targetIdx - animatedPos;
        if (Math.abs(diff) > 0.01f) {
            animatedPos += diff * 0.28f;
            postInvalidateOnAnimation();
        } else {
            animatedPos = targetIdx;
        }

        float cx = w * 0.55f;
        float span = h * 0.42f;
        float top = (h - span) / 2f;
        float step = span / (COUNT - 1);

        // Draw subtle fixed hardware notches
        for (int i = 0; i < COUNT; i++) {
            float cy = top + i * step;
            float dist = Math.abs(animatedPos - i);
            float active = Math.max(0f, 1f - dist);
            float notchH = 4f + active * 16f;
            float notchW = 3f + active * 2.5f;
            paint.setColor(active > 0.5f ? (recording ? ACTIVE_REC : accentColor) : DIM);
            paint.setAlpha(active > 0.5f ? 255 : 170);
            rect.set(cx - notchW / 2f, cy - notchH / 2f, cx + notchW / 2f, cy + notchH / 2f);
            canvas.drawRoundRect(rect, notchW / 2f, notchW / 2f, paint);
        }
    }
}
