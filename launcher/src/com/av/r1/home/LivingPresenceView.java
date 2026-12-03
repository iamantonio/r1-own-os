package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * Living 60fps 3D Fibonacci dot-matrix presence that responds to:
 * - Physical accelerometer gravity/tilt (shifts & rotates in your hand like a gimbal!)
 * - Live microphone RMS while listening (radial coral acoustic burst + shockwaves)
 * - Golden accelerating orbital lattice while Gemini reasons
 * - Live outgoing Gemini TTS audio RMS while speaking (luminous warm ivory pulse)
 */
public final class LivingPresenceView extends View {
    private static final int N = 112;
    private static final int COL_AMBER = 0xFFE8A838;
    private static final int COL_CORAL = 0xFFE05A47;
    private static final int COL_IVORY = 0xFFF3EFE6;

    private final float[] px = new float[N];
    private final float[] py = new float[N];
    private final float[] pz = new float[N];

    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String state = "idle";
    private float angleY = 0f;
    private float angleX = 0.25f;
    private float tiltTargetX = 0f;
    private float tiltTargetY = 0f;
    private float tiltX = 0f;
    private float tiltY = 0f;
    private float energyTarget = 0f;
    private float energy = 0f;
    private float ripple = 0f;
    private float time = 0f;
    private boolean compact = false;

    public LivingPresenceView(Context ctx) {
        super(ctx);
        ringPaint.setStyle(Paint.Style.STROKE);
        // Distribute points evenly on a unit sphere via golden spiral (Fibonacci lattice)
        double golden = Math.PI * (3.0 - Math.sqrt(5.0));
        for (int i = 0; i < N; i++) {
            double y = 1.0 - (i / (double) (N - 1)) * 2.0;
            double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
            double theta = golden * i;
            px[i] = (float) (Math.cos(theta) * r);
            py[i] = (float) y;
            pz[i] = (float) (Math.sin(theta) * r);
        }
    }

    public void setCompact(boolean c) {
        this.compact = c;
        postInvalidateOnAnimation();
    }

    public void setState(String s) {
        String next = (s == null) ? "idle" : s;
        if (!next.equals(this.state)) {
            this.state = next;
            this.ripple = 1f;
        }
        postInvalidateOnAnimation();
    }

    public void setTilt(float gx, float gy) {
        // Clamp normalized gravity (-1..1) for smooth physical parallax
        tiltTargetX = Math.max(-1f, Math.min(1f, -gx / 6.5f));
        tiltTargetY = Math.max(-1f, Math.min(1f, (gy - 4.5f) / 6.5f));
    }

    public void pushEnergy(float rmsNorm) {
        energyTarget = Math.max(energyTarget * 0.72f, Math.min(1f, rmsNorm * 1.6f));
    }

    public void triggerWakeRipple() {
        ripple = 1f;
        postInvalidateOnAnimation();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        time += 0.032f;
        tiltX += (tiltTargetX - tiltX) * 0.14f;
        tiltY += (tiltTargetY - tiltY) * 0.14f;
        energy += (energyTarget - energy) * 0.28f;
        energyTarget *= 0.86f;
        if (ripple > 0.01f) ripple *= 0.92f; else ripple = 0f;

        float spinSpeed = 0.008f;
        int mainColor = COL_AMBER;
        if ("listening".equals(state)) {
            spinSpeed = 0.022f + energy * 0.045f;
            mainColor = COL_CORAL;
        } else if ("thinking".equals(state)) {
            spinSpeed = 0.045f;
            mainColor = COL_AMBER;
        } else if ("speaking".equals(state)) {
            spinSpeed = 0.018f + energy * 0.03f;
            mainColor = COL_IVORY;
        }

        angleY += spinSpeed;
        float rx = angleX + tiltY * 0.55f;
        float ry = angleY + tiltX * 0.65f;

        float cx = w * 0.5f + tiltX * (w * 0.06f);
        float cy = h * 0.5f + tiltY * (h * 0.05f);
        float baseR = Math.min(w, h) * (compact ? 0.36f : 0.33f);
        float breath = (float) Math.sin(time * 1.4f) * (baseR * 0.035f);
        float R = baseR + breath + energy * (baseR * 0.22f);

        // Ambient soft radial core glow
        int glowCenter = (mainColor & 0x00FFFFFF) | ((int) (68 + energy * 95) << 24);
        glowPaint.setShader(new RadialGradient(cx, cy, R * 1.55f, glowCenter, 0x00000000, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, R * 1.55f, glowPaint);

        // Expanding shockwave ring on state transitions or strong voice peaks
        if (ripple > 0.02f || ("listening".equals(state) && energy > 0.25f)) {
            float rr = R * (1.08f + (1f - ripple) * 0.55f);
            ringPaint.setColor(mainColor);
            ringPaint.setAlpha((int) (Math.max(ripple, energy * 0.6f) * 140));
            ringPaint.setStrokeWidth(2.2f);
            canvas.drawCircle(cx, cy, rr, ringPaint);
        }

        // Subtle precision orbital equator ring in thinking/idle
        ringPaint.setColor(mainColor);
        ringPaint.setAlpha("thinking".equals(state) ? 95 : 34);
        ringPaint.setStrokeWidth(1.2f);
        canvas.drawCircle(cx, cy, R * 1.14f, ringPaint);

        // Project 3D Fibonacci sphere points
        float cosY = (float) Math.cos(ry), sinY = (float) Math.sin(ry);
        float cosX = (float) Math.cos(rx), sinX = (float) Math.sin(rx);

        for (int i = 0; i < N; i++) {
            float x = px[i], y = py[i], z = pz[i];

            // Dynamic acoustic radial displacement
            float disp = 1f;
            if ("listening".equals(state) || "speaking".equals(state)) {
                float harmonic = (float) Math.sin(time * 5.0f + i * 0.65f);
                disp = 1f + energy * 0.32f * harmonic;
            } else if ("thinking".equals(state)) {
                float wave = (float) Math.sin(time * 3.8f + y * 5.0f);
                disp = 1f + 0.14f * wave;
            }
            x *= disp; y *= disp; z *= disp;

            // Rotate Y then X
            float x1 = x * cosY - z * sinY;
            float z1 = x * sinY + z * cosY;
            float y2 = y * cosX - z1 * sinX;
            float z2 = y * sinX + z1 * cosX;

            // Perspective projection
            float depth = (z2 + 1.65f) / 2.65f; // ~0.25 back .. 1.0 front
            float sx = cx + x1 * R;
            float sy = cy + y2 * R;
            float dotR = (compact ? 1.7f : 2.3f) + depth * (compact ? 2.6f : 3.9f);

            int alpha = (int) Math.max(48, Math.min(255, (0.25f + 0.75f * depth * depth) * 255));
            dotPaint.setColor(depth > 0.80f && "idle".equals(state) ? COL_IVORY : mainColor);
            dotPaint.setAlpha(alpha);
            canvas.drawCircle(sx, sy, dotR, dotPaint);
        }

        // Smooth 60fps continuous animation while visible
        postInvalidateOnAnimation();
    }
}
