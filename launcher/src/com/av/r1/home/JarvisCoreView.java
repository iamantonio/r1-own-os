package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * Precision-engineered, 60fps hardware-accelerated Canvas reactive Jarvis Arc/Holo Core.
 * Zero EGL/TextureView overhead on MT6765, zero per-frame object allocations in onDraw().
 *
 * Supports hero scale (HOME) and compact inline scale (STREAM) seamlessly,
 * pacing at ~60fps when active and ~20fps power-save when idle.
 */
public final class JarvisCoreView extends View {
    private static final int SPECTRUM_BARS = 32;
    private static final int WAVE_POINTS = 64;
    private static final long IDLE_FRAME_MS = 50L; // ~20fps power-save idle

    private static final int COLOR_LISTEN_WARM = 0xFFF97316;   // Warm amber-coral
    private static final int COLOR_LISTEN_PEAK = 0xFFEF4444;   // Vivid coral peak
    private static final int COLOR_AWAKE_HALO  = 0xFF10B981;   // Soft emerald-cyan awake halo
    private static final int COLOR_OFFLINE     = 0xFFB85D53;   // Muted coral offline

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint nodePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint offlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF oval = new RectF();
    private final Path wavePath1 = new Path();
    private final Path wavePath2 = new Path();

    private final float[] spectrum = new float[SPECTRUM_BARS];
    private final float[] spectrumTarget = new float[SPECTRUM_BARS];

    // Cached shaders to avoid allocations in onDraw
    private RadialGradient coreGlowShader;
    private int cachedGlowColor = 0;
    private DashPathEffect offlineDash;
    private float cachedDashUnit = -1f;

    // Precomputed unit-circle tables: ticks are drawn by rotating the canvas, never by per-frame trig.
    private static final int BEZEL_TICKS = 60;
    private static final int RETICLE_TICKS = 36;
    private static final float[] BEZEL_COS = new float[BEZEL_TICKS];
    private static final float[] BEZEL_SIN = new float[BEZEL_TICKS];
    private static final float[] RETICLE_COS = new float[RETICLE_TICKS];
    private static final float[] RETICLE_SIN = new float[RETICLE_TICKS];
    static {
        for (int i = 0; i < BEZEL_TICKS; i++) {
            double r = Math.toRadians(i * (360.0 / BEZEL_TICKS) - 90.0);
            BEZEL_COS[i] = (float) Math.cos(r);
            BEZEL_SIN[i] = (float) Math.sin(r);
        }
        for (int i = 0; i < RETICLE_TICKS; i++) {
            double r = Math.toRadians(i * (360.0 / RETICLE_TICKS) - 90.0);
            RETICLE_COS[i] = (float) Math.cos(r);
            RETICLE_SIN[i] = (float) Math.sin(r);
        }
    }

    // External state
    private String state = "idle";
    private int accentColor = 0xFF38BDF8; // Default Jarvis Arc Cyan
    private boolean awake = false;
    private boolean offline = false;
    private boolean hostPaused = false;

    // Smoothly interpolated animation parameters
    private float targetTiltX = 0f, targetTiltY = 0f;
    private float tiltX = 0f, tiltY = 0f;

    private float targetEnergy = 0f;
    private float energy = 0f;
    private float speechRms = 0f;
    private float speechOpen = 0f;
    private float speechWide = 0f;
    private float speechEmphasis = 0f;

    // State blend weights [0..1] for butter-smooth transitions
    private float listenWeight = 0f;
    private float thinkWeight = 0f;
    private float speakWeight = 0f;
    private float awakeWeight = 0f;
    private float offlineWeight = 0f;

    // Pulse ring (0 = inactive, >0..1 = expanding)
    private float pulseProgress = 0f;
    private boolean pulseActive = false;

    // Continuous time accumulators
    private long lastFrameMs = 0L;
    private float timeSec = 0f;
    private float outerAngle = 0f;
    private float innerAngle = 0f;
    private float radarAngle = 0f;

    public JarvisCoreView(Context ctx) {
        super(ctx);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        tickPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setStrokeCap(Paint.Cap.ROUND);
        barPaint.setStyle(Paint.Style.STROKE);
        barPaint.setStrokeCap(Paint.Cap.ROUND);
        nodePaint.setStyle(Paint.Style.FILL);
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        wavePaint.setStrokeJoin(Paint.Join.ROUND);
        offlinePaint.setStyle(Paint.Style.STROKE);
        offlinePaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setState(String next) {
        String norm = (next == null || next.isEmpty()) ? "idle" : next;
        if (!norm.equals(this.state)) {
            this.state = norm;
            if ("idle".equals(norm)) {
                targetEnergy = 0f;
                speechRms = 0f;
                speechOpen = 0f;
                speechWide = 0f;
                speechEmphasis = 0f;
                for (int i = 0; i < SPECTRUM_BARS; i++) spectrumTarget[i] = 0f;
            }
            scheduleNextFrame(true);
        }
    }

    public void setAccentColor(int rgb) {
        int opaque = 0xFF000000 | (rgb & 0x00FFFFFF);
        if (this.accentColor != opaque) {
            this.accentColor = opaque;
            coreGlowShader = null; // force shader rebuild
            postInvalidateOnAnimation();
        }
    }

    public void setAwake(boolean awake) {
        if (this.awake != awake) {
            this.awake = awake;
            scheduleNextFrame(true);
        }
    }

    public void setOffline(boolean offline) {
        if (this.offline != offline) {
            this.offline = offline;
            scheduleNextFrame(true);
        }
    }

    public void setTilt(float x, float y) {
        this.targetTiltX = clamp(x, -1f, 1f);
        this.targetTiltY = clamp(y, -1f, 1f);
    }

    public void pushEnergy(float rms) {
        float clamped = clamp(rms, 0f, 1f);
        this.targetEnergy = clamped;
        // Distribute energy across the 32 radial spectrum bars with organic harmonic spread
        for (int i = 0; i < SPECTRUM_BARS; i++) {
            float angle = (float) (i * (Math.PI * 2.0 / SPECTRUM_BARS));
            float mod = 0.55f
                    + 0.25f * (float) Math.sin(angle * 3f + timeSec * 7.5f)
                    + 0.20f * (float) Math.cos(angle * 5f - timeSec * 5.2f);
            float barVal = clamp(clamped * (0.65f + 0.85f * mod), 0.06f, 1f);
            spectrumTarget[i] = Math.max(spectrumTarget[i] * 0.72f, barVal);
        }
        if (!hostPaused) postInvalidateOnAnimation();
    }

    public void pushSpeechViseme(float rms, float mouthOpen, float mouthWide, float emphasis) {
        this.speechRms = clamp(rms, 0f, 1f);
        this.speechOpen = clamp(mouthOpen, 0f, 1f);
        this.speechWide = clamp(mouthWide, 0f, 1f);
        this.speechEmphasis = clamp(emphasis, 0f, 1f);
        this.targetEnergy = Math.max(this.speechRms, this.speechOpen * 0.85f);
        if (!hostPaused) postInvalidateOnAnimation();
    }

    public void triggerPulse() {
        pulseActive = true;
        pulseProgress = 0.01f;
        scheduleNextFrame(true);
    }

    public void onHostPause() {
        hostPaused = true;
    }

    public void onHostResume() {
        if (hostPaused) {
            hostPaused = false;
            lastFrameMs = SystemClock.uptimeMillis();
            scheduleNextFrame(true);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        lastFrameMs = SystemClock.uptimeMillis();
        scheduleNextFrame(true);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(idleFrameRunnable);
    }

    private final Runnable idleFrameRunnable = this::invalidate;

    private void scheduleNextFrame(boolean fast) {
        if (hostPaused || !isAttachedToWindow()) return;
        removeCallbacks(idleFrameRunnable);
        if (fast) {
            postInvalidateOnAnimation();
        } else {
            postDelayed(idleFrameRunnable, IDLE_FRAME_MS);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        long now = SystemClock.uptimeMillis();
        float dt = (lastFrameMs == 0L) ? 0.016f : Math.min(0.08f, Math.max(0.004f, (now - lastFrameMs) / 1000f));
        lastFrameMs = now;
        timeSec += dt;

        // Smoothly interpolate state weights
        float rate = Math.min(1f, dt * 8.5f);
        listenWeight  = lerp(listenWeight,  "listening".equals(state) ? 1f : 0f, rate);
        thinkWeight   = lerp(thinkWeight,   "thinking".equals(state)  ? 1f : 0f, rate);
        speakWeight   = lerp(speakWeight,   "speaking".equals(state)  ? 1f : 0f, rate);
        awakeWeight   = lerp(awakeWeight,   (awake && !offline)       ? 1f : 0f, rate);
        offlineWeight = lerp(offlineWeight, offline                   ? 1f : 0f, rate);

        tiltX = lerp(tiltX, targetTiltX, Math.min(1f, dt * 6f));
        tiltY = lerp(tiltY, targetTiltY, Math.min(1f, dt * 6f));
        energy = lerp(energy, targetEnergy, Math.min(1f, dt * 14f));
        targetEnergy *= (float) Math.pow(0.18, dt); // natural decay when no new push arrives

        float specDecay = (float) Math.pow(0.22, dt);
        for (int i = 0; i < SPECTRUM_BARS; i++) {
            spectrum[i] = lerp(spectrum[i], spectrumTarget[i], Math.min(1f, dt * 16f));
            spectrumTarget[i] *= specDecay;
        }

        if (pulseActive) {
            pulseProgress += dt * 1.9f;
            if (pulseProgress >= 1f) {
                pulseActive = false;
                pulseProgress = 0f;
            }
        }

        // Advance angular velocities based on state
        float speedMul = 1f + thinkWeight * 3.4f + listenWeight * 0.9f + speakWeight * 0.7f;
        if (offlineWeight > 0.5f) speedMul *= 0.25f;
        outerAngle = (outerAngle + dt * 18f * speedMul) % 360f;
        innerAngle = (innerAngle - dt * 28f * speedMul) % 360f;
        radarAngle = (radarAngle + dt * 195f * (0.4f + thinkWeight * 1.2f)) % 360f;

        float minDim = Math.min(w, h);
        boolean compact = minDim < 110f; // Compact inline mode (e.g. 48dp STREAM header)
        float radius = minDim * 0.44f;
        float cx = w * 0.5f;
        float cy = h * 0.5f;

        // Subtle holographic parallax offsets
        float px = tiltX * radius * 0.08f;
        float py = tiltY * radius * 0.08f;

        // Compute dynamic primary color (shifts warm coral/amber when listening, muted coral when offline)
        int listenColor = blendColor(COLOR_LISTEN_WARM, COLOR_LISTEN_PEAK, clamp(energy * 1.2f, 0f, 1f));
        int activeColor = blendColor(accentColor, listenColor, listenWeight);
        activeColor = blendColor(activeColor, COLOR_OFFLINE, offlineWeight * 0.85f);

        // Breathing modulation (0.25Hz when idle, livelier when speaking/listening)
        float breath = 0.5f + 0.5f * (float) Math.sin(timeSec * Math.PI * 0.5);
        float coreScale = 1f
                + 0.045f * breath
                + energy * 0.14f * (listenWeight + speakWeight)
                + speechEmphasis * 0.07f * speakWeight;

        // 1. Deep radial core glow (unit-radius shader scaled on the canvas: no per-frame shaders)
        float glowR = radius * (1.08f + 0.12f * energy);
        ensureGlowShader(activeColor);
        canvas.save();
        canvas.translate(cx + px * 0.4f, cy + py * 0.4f);
        canvas.scale(glowR, glowR);
        glowPaint.setShader(coreGlowShader);
        glowPaint.setAlpha(alpha(255 * (0.72f + 0.28f * breath - 0.35f * offlineWeight)));
        canvas.drawCircle(0f, 0f, 1f, glowPaint);
        canvas.restore();

        // 1b. Precision bezel: 60 hairline ticks, majors every 30° and a bright 12 o'clock index
        if (!compact) {
            float bezelOuter = radius * 0.985f;
            float hair = Math.max(1f, radius * 0.008f);
            float drift = outerAngle * 0.05f;
            canvas.save();
            canvas.rotate(drift, cx, cy);
            for (int i = 0; i < BEZEL_TICKS; i++) {
                boolean major = (i % 5 == 0);
                boolean index = (i == 0);
                float len = radius * (index ? 0.06f : (major ? 0.045f : 0.022f));
                tickPaint.setColor(index ? blendColor(activeColor, Color.WHITE, 0.4f) : activeColor);
                tickPaint.setStrokeWidth(index ? hair * 2.2f : (major ? hair * 1.5f : hair));
                tickPaint.setAlpha(alpha((index ? 210 : (major ? 92 : 38)) * (1f - offlineWeight * 0.6f)));
                float c = BEZEL_COS[i];
                float s = BEZEL_SIN[i];
                canvas.drawLine(cx + c * bezelOuter, cy + s * bezelOuter,
                        cx + c * (bezelOuter - len), cy + s * (bezelOuter - len), tickPaint);
            }
            canvas.restore();
        }

        // 2. Awake outer breathing halo (soft emerald/cyan ring) + orbiting sentinel dot
        if (awakeWeight > 0.02f) {
            float awakePulse = 0.5f + 0.5f * (float) Math.sin(timeSec * 2.4f);
            float haloR = radius * (0.895f + 0.025f * awakePulse);
            int haloColor = blendColor(COLOR_AWAKE_HALO, accentColor, 0.35f);
            arcPaint.setColor(haloColor);
            arcPaint.setStrokeWidth(Math.max(2f, radius * 0.026f));
            arcPaint.setAlpha(alpha(awakeWeight * (95 + 95 * awakePulse)));
            canvas.drawCircle(cx, cy, haloR, arcPaint);

            double sa = Math.toRadians(timeSec * 72.0 - 90.0);
            float sx = cx + (float) Math.cos(sa) * haloR;
            float sy = cy + (float) Math.sin(sa) * haloR;
            float dotR = Math.max(2f, radius * 0.03f);
            nodePaint.setColor(haloColor);
            nodePaint.setAlpha(alpha(awakeWeight * 90));
            canvas.drawCircle(sx, sy, dotR * 2.1f, nodePaint);
            nodePaint.setColor(blendColor(haloColor, Color.WHITE, 0.6f));
            nodePaint.setAlpha(alpha(awakeWeight * 240));
            canvas.drawCircle(sx, sy, dotR, nodePaint);
        }

        // 3. Offline dimmed dashed ring
        if (offlineWeight > 0.02f) {
            float dashUnit = Math.max(4f, radius * 0.09f);
            if (offlineDash == null || Math.abs(dashUnit - cachedDashUnit) > 0.5f) {
                cachedDashUnit = dashUnit;
                offlineDash = new DashPathEffect(new float[]{dashUnit, dashUnit * 0.85f}, 0f);
            }
            offlinePaint.setPathEffect(offlineDash);
            offlinePaint.setColor(COLOR_OFFLINE);
            offlinePaint.setStrokeWidth(Math.max(1.8f, radius * 0.026f));
            offlinePaint.setAlpha((int) (offlineWeight * 165));
            float offR = radius * 0.86f;
            canvas.save();
            canvas.rotate(outerAngle * 0.5f, cx, cy);
            canvas.drawCircle(cx, cy, offR, offlinePaint);
            canvas.restore();
        }

        // 4. Twin counter-rotating segmented precision telemetry arcs
        float onlineAlpha = 1f - offlineWeight * 0.65f;
        float outerR = radius * 0.82f;
        float midR = radius * 0.67f;
        float strokeOuter = Math.max(1.8f, radius * (compact ? 0.055f : 0.028f));
        float strokeMid = Math.max(1.5f, radius * (compact ? 0.045f : 0.022f));

        // Faint continuous guide hairlines
        arcPaint.setColor(activeColor);
        arcPaint.setStrokeWidth(Math.max(1f, radius * 0.011f));
        arcPaint.setAlpha((int) (46 * onlineAlpha));
        canvas.drawCircle(cx + px * 0.25f, cy + py * 0.25f, outerR, arcPaint);
        canvas.drawCircle(cx + px * 0.5f, cy + py * 0.5f, midR, arcPaint);

        // Outer segmented arc (3 precision segments)
        arcPaint.setStrokeWidth(strokeOuter);
        arcPaint.setAlpha((int) ((175 + 65 * thinkWeight) * onlineAlpha));
        oval.set(cx + px * 0.25f - outerR, cy + py * 0.25f - outerR,
                 cx + px * 0.25f + outerR, cy + py * 0.25f + outerR);
        for (int i = 0; i < 3; i++) {
            float start = outerAngle + i * 120f;
            float sweep = (i == 0) ? 74f : 48f;
            canvas.drawArc(oval, start, sweep, false, arcPaint);
        }

        // Inner counter-rotating segmented arc (4 segments)
        arcPaint.setStrokeWidth(strokeMid);
        arcPaint.setColor(blendColor(activeColor, 0xFFE2F5FF, 0.35f));
        arcPaint.setAlpha((int) ((155 + 75 * (thinkWeight + speakWeight)) * onlineAlpha));
        oval.set(cx + px * 0.5f - midR, cy + py * 0.5f - midR,
                 cx + px * 0.5f + midR, cy + py * 0.5f + midR);
        for (int i = 0; i < 4; i++) {
            float start = innerAngle + i * 90f;
            canvas.drawArc(oval, start, 42f, false, arcPaint);
        }

        // 5. Inner reticle: 36 ticks (10°), cardinal majors + 30° mids, rotated on the canvas
        if (!compact) {
            float tickInner = radius * 0.50f;
            float tickOuter = radius * 0.555f;
            float hair = Math.max(1f, radius * 0.010f);
            float tcx = cx + px * 0.7f;
            float tcy = cy + py * 0.7f;
            tickPaint.setColor(activeColor);
            canvas.save();
            canvas.rotate(innerAngle * 0.25f, tcx, tcy);
            for (int i = 0; i < RETICLE_TICKS; i++) {
                boolean major = (i % 9 == 0);
                boolean mid = !major && (i % 3 == 0);
                float r0 = major ? tickInner - radius * 0.035f : (mid ? tickInner - radius * 0.012f : tickInner);
                float r1 = major ? tickOuter + radius * 0.02f : tickOuter;
                tickPaint.setStrokeWidth(major ? hair * 1.7f : (mid ? hair * 1.25f : hair));
                tickPaint.setAlpha(alpha((major ? 175 : (mid ? 105 : 52)) * onlineAlpha));
                float c = RETICLE_COS[i];
                float s = RETICLE_SIN[i];
                canvas.drawLine(tcx + c * r0, tcy + s * r0, tcx + c * r1, tcy + s * r1, tickPaint);
            }
            canvas.restore();
        }

        // 6. Listening state: 32-bar audio-reactive radial spectrum + concentric ripple
        if (listenWeight > 0.02f) {
            float baseR = radius * 0.72f;
            float maxBar = radius * 0.24f;
            barPaint.setStrokeWidth(Math.max(2f, radius * (compact ? 0.05f : 0.026f)));
            for (int i = 0; i < SPECTRUM_BARS; i++) {
                double rad = Math.toRadians(i * (360.0 / SPECTRUM_BARS) - 90.0);
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                float lvl = Math.max(0.08f, spectrum[i]);
                float len = maxBar * lvl * listenWeight;
                barPaint.setColor(blendColor(COLOR_LISTEN_WARM, COLOR_LISTEN_PEAK, lvl));
                barPaint.setAlpha((int) (listenWeight * (150 + 105 * lvl)));
                canvas.drawLine(cx + cos * baseR, cy + sin * baseR,
                        cx + cos * (baseR + len), cy + sin * (baseR + len), barPaint);
            }
            // Expanding audio-reactive ripple
            float ripPhase = (timeSec * 1.15f) % 1f;
            float ripR = radius * (0.45f + 0.55f * ripPhase);
            arcPaint.setColor(COLOR_LISTEN_WARM);
            arcPaint.setStrokeWidth(Math.max(1.5f, radius * 0.018f));
            arcPaint.setAlpha((int) (listenWeight * (1f - ripPhase) * (90 + 110 * energy)));
            canvas.drawCircle(cx, cy, ripR, arcPaint);
        }

        // 7. Thinking state: high-velocity orbital radar scanner + orbiting data nodes
        if (thinkWeight > 0.02f) {
            float radR = radius * 0.75f;
            oval.set(cx - radR, cy - radR, cx + radR, cy + radR);
            // Sweeping scanner wedge (layered fading arcs)
            arcPaint.setColor(blendColor(activeColor, Color.WHITE, 0.45f));
            for (int s = 0; s < 4; s++) {
                arcPaint.setStrokeWidth(Math.max(2f, radius * (0.048f - s * 0.008f)));
                arcPaint.setAlpha((int) (thinkWeight * (190 - s * 42)));
                canvas.drawArc(oval, radarAngle - s * 14f, 16f, false, arcPaint);
            }
            // 4 orbiting data nodes
            float nodeR = Math.max(2.5f, radius * 0.040f);
            for (int n = 0; n < 4; n++) {
                double a = Math.toRadians(radarAngle * (n % 2 == 0 ? 1.0 : -0.75) + n * 90.0);
                float orbit = radius * (n % 2 == 0 ? 0.82f : 0.58f);
                float nx = cx + (float) Math.cos(a) * orbit;
                float ny = cy + (float) Math.sin(a) * orbit;
                nodePaint.setColor(Color.WHITE);
                nodePaint.setAlpha((int) (thinkWeight * 225));
                canvas.drawCircle(nx, ny, nodeR, nodePaint);
                nodePaint.setColor(activeColor);
                nodePaint.setAlpha((int) (thinkWeight * 110));
                canvas.drawCircle(nx, ny, nodeR * 1.9f, nodePaint);
            }
        }

        // 8. Speaking state: dual-harmonic voice waveform ring
        if (speakWeight > 0.02f) {
            float baseR = radius * (0.58f + 0.08f * speechOpen);
            float amp1 = radius * (0.045f + 0.14f * Math.max(speechRms, speechOpen));
            float amp2 = radius * (0.030f + 0.09f * Math.max(speechWide, speechEmphasis));
            wavePath1.reset();
            wavePath2.reset();
            for (int i = 0; i <= WAVE_POINTS; i++) {
                float u = (float) i / WAVE_POINTS;
                double theta = u * Math.PI * 2.0;
                float h1 = (float) Math.sin(theta * 6.0 + timeSec * 11.0) * 0.65f
                        + (float) Math.cos(theta * 10.0 - timeSec * 7.5) * 0.35f;
                float h2 = (float) Math.cos(theta * 4.0 - timeSec * 9.0) * 0.6f
                        + (float) Math.sin(theta * 8.0 + timeSec * 13.0) * 0.4f;
                float r1 = baseR + amp1 * h1;
                float r2 = baseR * 0.92f + amp2 * h2;
                float x1 = cx + px * 0.6f + (float) Math.cos(theta) * r1;
                float y1 = cy + py * 0.6f + (float) Math.sin(theta) * r1;
                float x2 = cx + px * 0.6f + (float) Math.cos(theta) * r2;
                float y2 = cy + py * 0.6f + (float) Math.sin(theta) * r2;
                if (i == 0) {
                    wavePath1.moveTo(x1, y1);
                    wavePath2.moveTo(x2, y2);
                } else {
                    wavePath1.lineTo(x1, y1);
                    wavePath2.lineTo(x2, y2);
                }
            }
            wavePath1.close();
            wavePath2.close();
            wavePaint.setColor(blendColor(activeColor, Color.WHITE, 0.55f));
            wavePaint.setStrokeWidth(Math.max(1.8f, radius * 0.026f));
            wavePaint.setAlpha((int) (speakWeight * 235));
            canvas.drawPath(wavePath1, wavePaint);

            wavePaint.setColor(activeColor);
            wavePaint.setStrokeWidth(Math.max(1.2f, radius * 0.017f));
            wavePaint.setAlpha((int) (speakWeight * 155));
            canvas.drawPath(wavePath2, wavePaint);
        }

        // 9. Central Arc Reactor Core (inner luminous ring + bright nucleus)
        float coreR = radius * 0.30f * coreScale;
        float ccx = cx + px;
        float ccy = cy + py;

        // Core translucent halo disc
        nodePaint.setColor(activeColor);
        nodePaint.setAlpha((int) ((75 + 85 * speakWeight + 60 * energy) * onlineAlpha));
        canvas.drawCircle(ccx, ccy, coreR * 1.12f, nodePaint);

        // Crisp core perimeter ring
        arcPaint.setColor(blendColor(activeColor, Color.WHITE, 0.55f));
        arcPaint.setStrokeWidth(Math.max(1.8f, radius * (compact ? 0.06f : 0.030f)));
        arcPaint.setAlpha((int) ((210 + 45 * breath) * onlineAlpha));
        canvas.drawCircle(ccx, ccy, coreR, arcPaint);

        // Luminous white-cyan center nucleus
        nodePaint.setColor(blendColor(activeColor, Color.WHITE, 0.78f));
        nodePaint.setAlpha((int) ((195 + 60 * Math.max(breath, energy)) * onlineAlpha));
        canvas.drawCircle(ccx, ccy, coreR * (0.44f + 0.14f * speakWeight + 0.10f * energy), nodePaint);

        // 10. Triggered pulse wave (on tap / wake / action confirmation)
        if (pulseActive) {
            float pr = radius * (0.35f + 0.72f * pulseProgress);
            arcPaint.setColor(Color.WHITE);
            arcPaint.setStrokeWidth(Math.max(1.5f, radius * 0.035f * (1f - pulseProgress)));
            arcPaint.setAlpha((int) (220 * (1f - pulseProgress)));
            canvas.drawCircle(cx, cy, pr, arcPaint);
        }

        // Pace frames: 60fps when active/transitioning, ~20fps when calm idle
        boolean needsFast = pulseActive
                || !"idle".equals(state)
                || awake
                || listenWeight > 0.02f
                || thinkWeight > 0.02f
                || speakWeight > 0.02f
                || energy > 0.02f;
        scheduleNextFrame(needsFast);
    }

    /** Shader is built at unit radius and scaled on the canvas; only a visible color shift rebuilds it. */
    private void ensureGlowShader(int color) {
        if (coreGlowShader != null && colorDistance(color, cachedGlowColor) <= 6) {
            return;
        }
        cachedGlowColor = color;
        int rgb = color & 0x00FFFFFF;
        coreGlowShader = new RadialGradient(
                0f, 0f, 1f,
                new int[]{(0x5E << 24) | rgb, (0x34 << 24) | rgb, (0x12 << 24) | rgb, 0x00000000},
                new float[]{0f, 0.34f, 0.68f, 1f},
                Shader.TileMode.CLAMP
        );
    }

    private static int colorDistance(int a, int b) {
        return Math.max(Math.abs(Color.red(a) - Color.red(b)),
                Math.max(Math.abs(Color.green(a) - Color.green(b)), Math.abs(Color.blue(a) - Color.blue(b))));
    }

    private static int alpha(float a) {
        return a <= 0f ? 0 : (a >= 255f ? 255 : (int) a);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static int blendColor(int c1, int c2, float t) {
        float k = clamp(t, 0f, 1f);
        int r = (int) (Color.red(c1)   + (Color.red(c2)   - Color.red(c1))   * k);
        int g = (int) (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * k);
        int b = (int) (Color.blue(c1)  + (Color.blue(c2)  - Color.blue(c1))  * k);
        return Color.rgb(r, g, b);
    }
}
