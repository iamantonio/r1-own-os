package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/**
 * Teenage Engineering TP-7 inspired machined spinning tape reel for 03 MEMO Mode.
 * Physically spins at 60fps during voice capture (speed + glowing arc react to live mic RMS)
 * and kicks forward/back when scrubbing through saved memos.
 */
public final class TapeReelView extends View {
    private static final int RING_DARK = 0xFF1A191E;
    private static final int RING_STROKE = 0xFF2F2D29;
    private static final int SPOKE = 0xFF545049;
    private static final int ACCENT = 0xFFE8A838;
    private static final int CORAL = 0xFFE05A47;
    private static final int IVORY = 0xFFF3EFE6;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float angleDeg = 0f;
    private float velocityDeg = 0f;
    private float micLevel = 0f;
    private boolean recording = false;

    public TapeReelView(Context ctx) {
        super(ctx);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setRecording(boolean rec) {
        this.recording = rec;
        postInvalidateOnAnimation();
    }

    public void pushLevel(float rmsNorm) {
        micLevel = Math.max(micLevel * 0.7f, Math.min(1f, rmsNorm * 1.4f));
    }

    public void nudgeSpin(float deltaDeg) {
        velocityDeg += deltaDeg;
        postInvalidateOnAnimation();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        boolean animate = false;
        if (recording) {
            angleDeg = (angleDeg + 2.6f + micLevel * 4.5f) % 360f;
            micLevel *= 0.88f;
            animate = true;
        } else if (Math.abs(velocityDeg) > 0.15f) {
            angleDeg = (angleDeg + velocityDeg) % 360f;
            velocityDeg *= 0.88f;
            animate = true;
        }

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float r = Math.min(w, h) * 0.44f;

        // Outer machined platter
        fillPaint.setColor(RING_DARK);
        canvas.drawCircle(cx, cy, r, fillPaint);

        strokePaint.setColor(recording ? CORAL : RING_STROKE);
        strokePaint.setStrokeWidth(recording ? 3.5f : 2f);
        canvas.drawCircle(cx, cy, r, strokePaint);

        // Inner tape spool groove
        strokePaint.setColor(0xFF242220);
        strokePaint.setStrokeWidth(r * 0.24f);
        canvas.drawCircle(cx, cy, r * 0.64f, strokePaint);

        // Rotating 3-spoke anodized spindle + index marker dot
        canvas.save();
        canvas.rotate(angleDeg, cx, cy);
        strokePaint.setColor(recording ? IVORY : SPOKE);
        strokePaint.setStrokeWidth(3.5f);
        for (int i = 0; i < 3; i++) {
            double rad = Math.toRadians(i * 120.0);
            float x1 = cx + (float) Math.cos(rad) * (r * 0.24f);
            float y1 = cy + (float) Math.sin(rad) * (r * 0.24f);
            float x2 = cx + (float) Math.cos(rad) * (r * 0.82f);
            float y2 = cy + (float) Math.sin(rad) * (r * 0.82f);
            canvas.drawLine(x1, y1, x2, y2, strokePaint);
        }
        // Tactile orange/amber thumb dimple (signature TP-7 rotary index dot)
        fillPaint.setColor(recording ? CORAL : ACCENT);
        canvas.drawCircle(cx + r * 0.72f, cy, Math.max(5f, r * 0.085f), fillPaint);
        canvas.restore();

        // Center hub
        fillPaint.setColor(0xFF0A0A0D);
        canvas.drawCircle(cx, cy, r * 0.20f, fillPaint);
        strokePaint.setColor(recording ? CORAL : ACCENT);
        strokePaint.setStrokeWidth(2.2f);
        canvas.drawCircle(cx, cy, r * 0.20f, strokePaint);

        if (animate) postInvalidateOnAnimation();
    }
}
