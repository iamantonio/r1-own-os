package com.av.r1.home;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * Zero-asset procedural mechanical micro-sound synthesizer for tactile hardware feel:
 * - crisp 8ms damped wheel detent click
 * - warm rising harmonic PTT engage tone
 * - soft release tick
 * - Leica-style optical shutter double-click
 */
public final class SoundEngine {
    private static final int RATE = 24000;

    private final byte[] wheelTickPcm;
    private final byte[] pttOnPcm;
    private final byte[] pttOffPcm;
    private final byte[] shutterPcm;
    private final byte[] notifyPcm;
    private final byte[] timerAlarmPcm;

    public SoundEngine() {
        wheelTickPcm = synthClick(9, 1750.0, 0.24);
        pttOnPcm = synthChirp(48, 440.0, 660.0, 0.22);
        pttOffPcm = synthChirp(36, 560.0, 420.0, 0.16);
        shutterPcm = synthShutter();
        notifyPcm = synthTwoTone(523.25, 783.99, 160, 0.20);
        timerAlarmPcm = synthTimerBell();
    }

    public void playWheelTick() { playAsync(wheelTickPcm); }
    public void playPttOn() { playAsync(pttOnPcm); }
    public void playPttOff() { playAsync(pttOffPcm); }
    public void playShutter() { playAsync(shutterPcm); }
    public void playNotify() { playAsync(notifyPcm); }
    public void playTimerAlarm() { playAsync(timerAlarmPcm); }

    private void playAsync(final byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        Thread t = new Thread(() -> {
            AudioTrack at = null;
            try {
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
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(pcm.length)
                        .build();
                at.write(pcm, 0, pcm.length);
                at.play();
                Thread.sleep((pcm.length * 1000L) / (RATE * 2) + 25L);
            } catch (Exception ignored) {
            } finally {
                if (at != null) {
                    try { at.stop(); } catch (Exception ignored) { }
                    try { at.release(); } catch (Exception ignored) { }
                }
            }
        }, "r1-sfx");
        t.setDaemon(true);
        t.start();
    }

    private static byte[] synthClick(int ms, double freq, double amp) {
        int n = (RATE * ms) / 1000;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double u = (double) i / n;
            double env = Math.exp(-u * 6.5) * Math.min(1.0, i / 8.0);
            double s = Math.sin(2.0 * Math.PI * freq * i / RATE)
                     + 0.35 * Math.sin(2.0 * Math.PI * (freq * 2.3) * i / RATE);
            writeSample(out, i, s * env * amp);
        }
        return out;
    }

    private static byte[] synthChirp(int ms, double f0, double f1, double amp) {
        int n = (RATE * ms) / 1000;
        byte[] out = new byte[n * 2];
        double phase = 0;
        for (int i = 0; i < n; i++) {
            double u = (double) i / n;
            double f = f0 + (f1 - f0) * u;
            phase += 2.0 * Math.PI * f / RATE;
            double env = Math.sin(Math.PI * u);
            writeSample(out, i, Math.sin(phase) * env * amp);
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
            // Two tiny crisp mechanical impulses (curtain open + curtain close)
            double e1 = Math.exp(-Math.pow((u - 0.14) / 0.07, 2));
            double e2 = 0.7 * Math.exp(-Math.pow((u - 0.62) / 0.08, 2));
            double tone = Math.sin(2.0 * Math.PI * 950.0 * i / RATE) * 0.4;
            writeSample(out, i, (noise * 0.6 + tone) * (e1 + e2) * 0.30);
        }
        return out;
    }

    private static byte[] synthTwoTone(double f1, double f2, int ms, double amp) {
        int n = (RATE * ms) / 1000;
        int half = n / 2;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double f = i < half ? f1 : f2;
            double u = i < half ? (double) i / half : (double) (i - half) / (n - half);
            double env = Math.sin(Math.PI * u) * Math.exp(-u * 1.4);
            writeSample(out, i, Math.sin(2.0 * Math.PI * f * i / RATE) * env * amp);
        }
        return out;
    }

    private static byte[] synthTimerBell() {
        // Warm 3-chime harmonic arpeggio (C5 -> E5 -> G5)
        int n = (RATE * 540) / 1000;
        byte[] out = new byte[n * 2];
        double[] freqs = { 523.25, 659.25, 783.99 };
        int seg = n / 3;
        for (int i = 0; i < n; i++) {
            int k = Math.min(2, i / seg);
            int local = i - k * seg;
            double u = (double) local / seg;
            double env = Math.sin(Math.PI * Math.min(1.0, u * 1.1)) * Math.exp(-u * 2.2);
            double f = freqs[k];
            double s = Math.sin(2.0 * Math.PI * f * i / RATE)
                    + 0.25 * Math.sin(2.0 * Math.PI * (f * 2.0) * i / RATE);
            writeSample(out, i, s * env * 0.34);
        }
        return out;
    }

    private static void writeSample(byte[] buf, int idx, double v) {
        int s = (int) Math.round(Math.max(-1.0, Math.min(1.0, v)) * 32760.0);
        buf[idx * 2] = (byte) (s & 0xFF);
        buf[idx * 2 + 1] = (byte) ((s >> 8) & 0xFF);
    }
}
