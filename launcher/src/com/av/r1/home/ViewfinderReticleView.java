package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/**
 * Leica / Teenage Engineering optical rangefinder overlay for full-bleed 02 SEE Mode:
 * - Corner viewfinder brackets
 * - Real-time accelerometer spirit-level horizon line (turns emerald when level!)
 * - Crisp mechanical white/obsidian shutter flash on snapshot capture
 */
public final class ViewfinderReticleView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint flashPaint = new Paint();

    private boolean capturing = false;
    private float rollDeg = 0f;
    private float targetRollDeg = 0f;
    private float shutterFlash = 0f;

    public ViewfinderReticleView(Context ctx) {
        super(ctx);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.SQUARE);
    }

    public void setCapturing(boolean c) {
        this.capturing = c;
        invalidate();
    }

    public void triggerShutterFlash() {
        this.shutterFlash = 1f;
        postInvalidateOnAnimation();
    }

    public void setRollDegrees(float deg) {
        this.targetRollDeg = Math.max(-35f, Math.min(35f, deg));
        postInvalidateOnAnimation();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        boolean animate = false;
        float diff = targetRollDeg - rollDeg;
        if (Math.abs(diff) > 0.15f) {
            rollDeg += diff * 0.22f;
            animate = true;
        } else {
            rollDeg = targetRollDeg;
        }

        float m = w * 0.085f;
        float top = h * 0.13f;
        float bot = h * 0.77f;
        float arm = w * 0.075f;

        paint.setColor(capturing ? 0xFFE05A47 : 0xCCF3EFE6);
        paint.setStrokeWidth(capturing ? 4f : 2.5f);

        // Corner brackets
        canvas.drawLine(m, top, m + arm, top, paint);
        canvas.drawLine(m, top, m, top + arm, paint);
        canvas.drawLine(w - m - arm, top, w - m, top, paint);
        canvas.drawLine(w - m, top, w - m, top + arm, paint);
        canvas.drawLine(m, bot, m + arm, bot, paint);
        canvas.drawLine(m, bot - arm, m, bot, paint);
        canvas.drawLine(w - m - arm, bot, w - m, bot, paint);
        canvas.drawLine(w - m, bot - arm, w - m, bot, paint);

        // Live spirit-level horizon line in center
        float cx = w * 0.5f;
        float cy = (top + bot) * 0.5f;
        boolean level = Math.abs(rollDeg) < 2.5f;
        paint.setColor(capturing ? 0xFFE05A47 : (level ? 0xCC3E9B6C : 0xBBE8A838));
        paint.setStrokeWidth(level ? 2.6f : 1.8f);

        canvas.save();
        canvas.rotate(-rollDeg, cx, cy);
        float innerGap = 14f;
        float wing = 34f;
        canvas.drawLine(cx - innerGap - wing, cy, cx - innerGap, cy, paint);
        canvas.drawLine(cx + innerGap, cy, cx + innerGap + wing, cy, paint);
        canvas.restore();

        // Tiny center dot
        paint.setStrokeWidth(2f);
        canvas.drawPoint(cx, cy, paint);

        // Mechanical shutter flash decay
        if (shutterFlash > 0.02f) {
            flashPaint.setColor(0xFFF3EFE6);
            flashPaint.setAlpha((int) (shutterFlash * 200));
            canvas.drawRect(0, 0, w, h, flashPaint);
            shutterFlash *= 0.72f;
            animate = true;
        }

        if (animate) postInvalidateOnAnimation();
    }
}
