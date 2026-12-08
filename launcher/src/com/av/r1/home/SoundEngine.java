package com.av.r1.home;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * Precision-engineered Jarvis acoustic signature synthesizer with a single reusable
 * low-latency AudioTrack worker (zero per-click thread or AudioTrack churn).
 *
 * - Wheel tick: warm damped 6 ms mechanical detent (Swiss watch crown feel)
 * - PTT engage: soft rising harmonic fifth (A4 + E5 glass chime)
 * - PTT release: gentle muted downward breath-tick
 * - Shutter: dual-curtain optical click
 * - Notify: resonant Stark-style harmonic shimmer (D5 -> A5)
 * - Timer bell: warm resonant 3-chime bell arpeggio
 */
public final class SoundEngine {
    private static final int RATE = 24000;

    private final byte[] wheelTickPcm;
    private final byte[] pttOnPcm;
    private final byte[] pttOffPcm;
    private final byte[] shutterPcm;
    private final byte[] notifyPcm;
    private final byte[] timerAlarmPcm;

    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(4);
    private volatile long lastWheelMs = 0L;

    public SoundEngine() {
        wheelTickPcm = synthWheelDetent();
        pttOnPcm = synthGlassEngage();
        pttOffPcm = synthSoftRelease();
        shutterPcm = synthShutter();
        notifyPcm = synthJarvisShimmer();
        timerAlarmPcm = synthTimerBell();

        Thread worker = new Thread(this::soundLoop, "r1-sfx-worker");
        worker.setDaemon(true);
        worker.start();
    }

    public void playWheelTick() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastWheelMs < 24L) return; // coalesce ultra-fast wheel bursts
        lastWheelMs = now;
        enqueue(wheelTickPcm);
    }

    public void playPttOn() { enqueue(pttOnPcm); }
    public void playPttOff() { enqueue(pttOffPcm); }
    public void playShutter() { enqueue(shutterPcm); }
    public void playNotify() { enqueue(notifyPcm); }
    public void playTimerAlarm() { enqueue(timerAlarmPcm); }

    private void enqueue(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        if (!queue.offer(pcm)) {
            queue.poll();
            queue.offer(pcm);
        }
    }

    private void soundLoop() {
        AudioTrack at = null;
        final byte[] tailSilence = new byte[(RATE * 20 / 1000) * 2]; // 20 ms clean drain pad
        try {
            int minBuf = AudioTrack.getMinBufferSize(
                    RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            at = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 4800))
                    .build();

            while (true) {
                byte[] pcm = queue.take();
                try {
                    if (at.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                        at.play();
                    }
                    at.write(pcm, 0, pcm.length);
                    if (queue.isEmpty()) {
                        at.write(tailSilence, 0, tailSilence.length);
                        // Pause briefly after idle so the audio HAL can sleep cleanly
                        byte[] next = queue.poll(350, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (next != null) {
                            at.write(next, 0, next.length);
                        } else {
                            at.pause();
                            at.flush();
                        }
                    }
                } catch (Exception ignored) { }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception ignored) {
        } finally {
            if (at != null) {
                try { at.stop(); } catch (Exception ignored) { }
                try { at.release(); } catch (Exception ignored) { }
            }
        }
    }

    /** Crisp 7 ms warm damped mechanical detent — zero harsh ping. */
    private static byte[] synthWheelDetent() {
        int n = (RATE * 7) / 1000;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double u = (double) i / n;
            double attack = Math.min(1.0, i / 10.0);
            double env = attack * Math.exp(-u * 7.5);
            double body = Math.sin(2.0 * Math.PI * 980.0 * i / RATE);
            double click = 0.28 * Math.sin(2.0 * Math.PI * 2240.0 * i / RATE) * Math.exp(-u * 12.0);
            writeSample(out, i, (body + click) * env * 0.22);
        }
        return out;
    }

    /** Soft rising harmonic fifth (A4 -> E5) glass chime for PTT engage. */
    private static byte[] synthGlassEngage() {
        int n = (RATE * 58) / 1000;
        byte[] out = new byte[n * 2];
        double p1 = 0.0, p2 = 0.0;
        for (int i = 0; i < n; i++) {
            double u = (double) i / n;
            double f1 = 440.0 + 110.0 * u;
            double f2 = 659.25 + 165.0 * u;
            p1 += 2.0 * Math.PI * f1 / RATE;
            p2 += 2.0 * Math.PI * f2 / RATE;
            double env = Math.sin(Math.PI * Math.pow(u, 0.72)) * Math.exp(-u * 1.4);
            double s = 0.68 * Math.sin(p1) + 0.32 * Math.sin(p2);
            writeSample(out, i, s * env * 0.22);
        }
        return out;
    }

    /** Subtle downward breath-tick for PTT release. */
    private static byte[] synthSoftRelease() {
        int n = (RATE * 34) / 1000;
        byte[] out = new byte[n * 2];
        double p = 0.0;
        for (int i = 0; i < n; i++) {
            double u = (double) i / n;
            double f = 490.0 - 150.0 * u;
            p += 2.0 * Math.PI * f / RATE;
            double env = Math.sin(Math.PI * u) * Math.exp(-u * 1.8);
            writeSample(out, i, Math.sin(p) * env * 0.14);
        }
        return out;
    }

    private static byte[] synthShutter() {
        int n = (RATE * 46) / 1000;
        byte[] out = new byte[n * 2];
        long seed = 1337L;
        for (int i = 0; i < n; i++) {
            seed = (seed * 1103515245L + 12345L) & 0x7fffffffL;
            double noise = ((seed / (double) 0x7fffffffL) * 2.0) - 1.0;
            double u = (double) i / n;
            double e1 = Math.exp(-Math.pow((u - 0.14) / 0.07, 2));
            double e2 = 0.7 * Math.exp(-Math.pow((u - 0.62) / 0.08, 2));
            double tone = Math.sin(2.0 * Math.PI * 950.0 * i / RATE) * 0.4;
            writeSample(out, i, (noise * 0.6 + tone) * (e1 + e2) * 0.28);
        }
        return out;
    }

    /** Sleek resonant two-note harmonic shimmer (D5 -> A5) for proactive nudges. */
    private static byte[] synthJarvisShimmer() {
        int n = (RATE * 220) / 1000;
        int split = (RATE * 85) / 1000;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double s = 0.0;
            // First chime (D5 = 587.33 Hz) with soft decay tail
            double u1 = (double) i / n;
            double e1 = Math.min(1.0, i / 48.0) * Math.exp(-u1 * 4.5);
            s += (0.75 * Math.sin(2.0 * Math.PI * 587.33 * i / RATE)
                    + 0.25 * Math.sin(2.0 * Math.PI * 1174.66 * i / RATE)) * e1;
            // Second chime (A5 = 880.0 Hz) enters at 85 ms
            if (i >= split) {
                int j = i - split;
                double u2 = (double) j / (n - split);
                double e2 = Math.min(1.0, j / 48.0) * Math.exp(-u2 * 3.6);
                s += (0.78 * Math.sin(2.0 * Math.PI * 880.0 * j / RATE)
                        + 0.22 * Math.sin(2.0 * Math.PI * 1760.0 * j / RATE)) * e2;
            }
            writeSample(out, i, s * 0.19);
        }
        return out;
    }

    /** Warm resonant 3-chime bell arpeggio (D5 -> F#5 -> A5) for timer alarm. */
    private static byte[] synthTimerBell() {
        int n = (RATE * 580) / 1000;
        byte[] out = new byte[n * 2];
        double[] freqs = { 587.33, 739.99, 880.0 };
        int step = (RATE * 140) / 1000;
        for (int i = 0; i < n; i++) {
            double s = 0.0;
            for (int k = 0; k < 3; k++) {
                int start = k * step;
                if (i >= start) {
                    int j = i - start;
                    double u = (double) j / (n - start);
                    double env = Math.min(1.0, j / 40.0) * Math.exp(-u * 3.2);
                    double f = freqs[k];
                    s += (0.75 * Math.sin(2.0 * Math.PI * f * j / RATE)
                            + 0.20 * Math.sin(2.0 * Math.PI * (f * 2.0) * j / RATE)
                            + 0.05 * Math.sin(2.0 * Math.PI * (f * 3.0) * j / RATE)) * env;
                }
            }
            writeSample(out, i, s * 0.26);
        }
        return out;
    }

    private static void writeSample(byte[] buf, int idx, double v) {
        int s = (int) Math.round(Math.max(-1.0, Math.min(1.0, v)) * 32760.0);
        buf[idx * 2] = (byte) (s & 0xFF);
        buf[idx * 2 + 1] = (byte) ((s >> 8) & 0xFF);
    }
}
