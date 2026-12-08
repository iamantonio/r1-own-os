package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;

/**
 * Tactile & visual accessibility alert engine for hard-of-hearing users:
 * - Distinct multi-pulse waveform vibration signatures (PTT start/stop, notify, approval, timer alarm).
 * - Full-edge high-contrast visual flash overlay + persistent mic-live border glow.
 * - Brief screen wake when a timer or important notification fires while resting on a desk.
 */
final class HapticFlashHelper {
    private static final long[] TIMING_PTT_START = { 0, 45, 55, 70 };
    private static final int[] AMP_PTT_START = { 0, 220, 0, 255 };

    private static final long[] TIMING_PTT_STOP = { 0, 60 };
    private static final int[] AMP_PTT_STOP = { 0, 200 };

    private static final long[] TIMING_NOTIFY = { 0, 80, 90, 120 };
    private static final int[] AMP_NOTIFY = { 0, 230, 0, 255 };

    private static final long[] TIMING_APPROVAL = { 0, 75, 70, 75, 70, 110 };
    private static final int[] AMP_APPROVAL = { 0, 255, 0, 255, 0, 255 };

    private static final long[] TIMING_TIMER = { 0, 220, 110, 220, 110, 320 };
    private static final int[] AMP_TIMER = { 0, 255, 0, 255, 0, 255 };

    private final Context ctx;
    private final Vibrator vibrator;
    private final ConfigStore config;
    private final EdgeAlertView overlay;

    HapticFlashHelper(Context ctx, Vibrator vibrator, ConfigStore config) {
        this.ctx = ctx;
        this.vibrator = vibrator;
        this.config = config;
        this.overlay = new EdgeAlertView(ctx);
    }

    View overlayView() {
        return overlay;
    }

    void buzzPttStart() {
        if (strongHaptics()) vibrateWave(TIMING_PTT_START, AMP_PTT_START);
        else vibrateFallback(VibrationEffect.EFFECT_CLICK);
    }

    void buzzPttStop() {
        if (strongHaptics()) vibrateWave(TIMING_PTT_STOP, AMP_PTT_STOP);
        else vibrateFallback(VibrationEffect.EFFECT_TICK);
    }

    void buzzNotify(int flashColor) {
        if (strongHaptics()) vibrateWave(TIMING_NOTIFY, AMP_NOTIFY);
        else vibrateFallback(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (flashAlerts()) {
            wakeScreenBrief();
            overlay.flash(flashColor, 2, 260L);
        }
    }

    void buzzApproval(int flashColor) {
        if (strongHaptics()) vibrateWave(TIMING_APPROVAL, AMP_APPROVAL);
        else vibrateFallback(VibrationEffect.EFFECT_HEAVY_CLICK);
        if (flashAlerts()) {
            wakeScreenBrief();
            overlay.flash(flashColor, 3, 240L);
        }
    }

    void buzzTimerPulse(int flashColor) {
        if (strongHaptics()) vibrateWave(TIMING_TIMER, AMP_TIMER);
        else vibrateFallback(VibrationEffect.EFFECT_HEAVY_CLICK);
        if (flashAlerts()) {
            wakeScreenBrief();
            overlay.flash(flashColor, 2, 320L);
        }
    }

    void cancelVibration() {
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Exception ignored) { }
        }
        overlay.stopFlash();
    }

    void setMicBorder(boolean active, int color) {
        overlay.setSteadyBorder(active && flashAlerts(), color);
    }

    void flashOnce(int color) {
        if (flashAlerts()) overlay.flash(color, 1, 240L);
    }

    private boolean strongHaptics() {
        return config == null || config.isStrongHapticsEnabled();
    }

    private boolean flashAlerts() {
        return config == null || config.isFlashAlertsEnabled();
    }

    private void vibrateWave(long[] timings, int[] amps) {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        try {
            if (vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, amps, -1));
            } else {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, -1));
            }
        } catch (Exception ignored) { }
    }

    private void vibrateFallback(int effectId) {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        try {
            vibrator.vibrate(VibrationEffect.createPredefined(effectId));
        } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void wakeScreenBrief() {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "r1:accessibility_alert");
                wl.acquire(4000L);
            }
        } catch (Exception ignored) { }
    }

    /** Non-interactive full-screen border flash + persistent mic-live frame. */
    private static final class EdgeAlertView extends View {
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint washPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float strokePx;
        private final float radiusPx;

        private boolean steadyOn = false;
        private int steadyColor = 0;

        private int flashColor = 0;
        private int flashesLeft = 0;
        private long flashPulseMs = 260L;
        private boolean flashLit = false;

        private final Runnable flashStep = new Runnable() {
            @Override public void run() {
                if (flashesLeft <= 0 && !flashLit) {
                    setVisibility(steadyOn ? VISIBLE : GONE);
                    invalidate();
                    return;
                }
                if (flashLit) {
                    flashLit = false;
                    invalidate();
                    if (flashesLeft > 0) {
                        ui.postDelayed(this, Math.max(90L, flashPulseMs / 2));
                    } else {
                        setVisibility(steadyOn ? VISIBLE : GONE);
                    }
                } else {
                    flashLit = true;
                    flashesLeft--;
                    setVisibility(VISIBLE);
                    invalidate();
                    ui.postDelayed(this, flashPulseMs);
                }
            }
        };

        EdgeAlertView(Context ctx) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            strokePx = 8f * d;
            radiusPx = 18f * d;
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(strokePx);
            washPaint.setStyle(Paint.Style.FILL);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setVisibility(GONE);
        }

        void flash(int color, int pulses, long pulseMs) {
            ui.removeCallbacks(flashStep);
            flashColor = color;
            flashesLeft = Math.max(1, pulses);
            flashPulseMs = Math.max(120L, pulseMs);
            flashLit = false;
            ui.post(flashStep);
        }

        void stopFlash() {
            ui.removeCallbacks(flashStep);
            flashesLeft = 0;
            flashLit = false;
            setVisibility(steadyOn ? VISIBLE : GONE);
            invalidate();
        }

        void setSteadyBorder(boolean on, int color) {
            if (steadyOn == on && steadyColor == color) return;
            steadyOn = on;
            steadyColor = color;
            if (on || flashLit) setVisibility(VISIBLE);
            else setVisibility(GONE);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float half = strokePx * 0.5f;
            rect.set(half, half, w - half, h - half);

            if (flashLit) {
                washPaint.setColor((flashColor & 0x00FFFFFF) | 0x38000000);
                c.drawRect(0, 0, w, h, washPaint);
                borderPaint.setColor((flashColor & 0x00FFFFFF) | 0xFF000000);
                c.drawRoundRect(rect, radiusPx, radiusPx, borderPaint);
            } else if (steadyOn) {
                borderPaint.setColor((steadyColor & 0x00FFFFFF) | 0xE6000000);
                c.drawRoundRect(rect, radiusPx, radiusPx, borderPaint);
            }
        }
    }
}
