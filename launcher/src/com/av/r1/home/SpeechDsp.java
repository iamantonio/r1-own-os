package com.av.r1.home;

/**
 * Pure-Java, zero-allocation speech DSP tuned specifically for the Rabbit R1's
 * palm-sized micro-speaker and built-in MEMS microphone.
 *
 * Playback chain (per-sample, in-place on little-endian PCM16):
 *   1. 2nd-order Butterworth High-Pass @ 160 Hz — removes sub-bass rumble that
 *      causes micro-speaker buzz/excursion distortion.
 *   2. Warmth Peaking EQ (+1.6 dB @ 280 Hz, Q=1.0) — preserves vocal body.
 *   3. Presence Peaking EQ (+3.2 dB @ 3200 Hz, Q=0.85) — crisp vocal intelligibility.
 *   4. Smooth broadcast AGC / dynamic compressor + soft-knee tanh ceiling limiter
 *      — lifts quiet phrases without ever clipping or rattling the R1 speaker.
 *   5. 5 ms anti-click cosine fade-in on stream start / post-scrub.
 *
 * Mic capture filter:
 *   - 2nd-order Butterworth High-Pass @ 100 Hz — cuts hand-handling thumps,
 *     breath plosives, and low-frequency room hum before STT / wake-word.
 */
public final class SpeechDsp {

    /** 2nd-order Direct Form II Transposed biquad filter. */
    static final class Biquad {
        private double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        private double z1 = 0.0, z2 = 0.0;

        void reset() {
            z1 = 0.0;
            z2 = 0.0;
        }

        void configureHighPass(int sampleRate, double cutoffHz, double q) {
            double w0 = 2.0 * Math.PI * cutoffHz / sampleRate;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            b0 = ((1.0 + cosW0) * 0.5) / a0;
            b1 = (-(1.0 + cosW0)) / a0;
            b2 = ((1.0 + cosW0) * 0.5) / a0;
            a1 = (-2.0 * cosW0) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        void configurePeaking(int sampleRate, double centerHz, double q, double gainDb) {
            double a = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * centerHz / sampleRate;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha / a;
            b0 = (1.0 + alpha * a) / a0;
            b1 = (-2.0 * cosW0) / a0;
            b2 = (1.0 - alpha * a) / a0;
            a1 = (-2.0 * cosW0) / a0;
            a2 = (1.0 - alpha / a) / a0;
        }

        double process(double x) {
            double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
    }

    private int configuredRate = 0;
    private final Biquad hpf = new Biquad();
    private final Biquad warmthEq = new Biquad();
    private final Biquad presenceEq = new Biquad();

    // Smooth RMS envelope follower for gentle broadcast voice leveling
    private double envSq = 0.0;
    private double compGain = 1.0;
    private double attackCoeff = 0.0;
    private double releaseCoeff = 0.0;

    // 5 ms anti-click fade-in counter
    private int fadeInRemaining = 0;
    private int fadeInTotal = 120;

    public void configure(int sampleRate) {
        if (sampleRate <= 0) sampleRate = 24000;
        if (sampleRate == configuredRate) return;
        configuredRate = sampleRate;
        // Butterworth Q = 1 / sqrt(2)
        hpf.configureHighPass(sampleRate, 160.0, 0.70710678);
        warmthEq.configurePeaking(sampleRate, 280.0, 1.0, 1.6);
        presenceEq.configurePeaking(sampleRate, Math.min(3200.0, sampleRate * 0.38), 0.85, 3.2);
        // Fast attack (8 ms) to catch plosives, smooth release (140 ms) to avoid pumping
        attackCoeff = 1.0 - Math.exp(-1.0 / (sampleRate * 0.008));
        releaseCoeff = 1.0 - Math.exp(-1.0 / (sampleRate * 0.140));
        fadeInTotal = Math.max(32, (sampleRate * 5) / 1000);
        resetStream();
    }

    /** Call on every new utterance, barge-in, or sentence scrub to prevent clicks and stale filter state. */
    public void resetStream() {
        hpf.reset();
        warmthEq.reset();
        presenceEq.reset();
        envSq = 0.0;
        compGain = 1.0;
        fadeInRemaining = fadeInTotal;
    }

    /**
     * Processes little-endian mono PCM16 into {@code dst} (starting at offset 0).
     * {@code dst} must have length >= {@code len}. Safe if {@code dst == src && srcOff == 0}.
     */
    public void processPlayback(byte[] src, int srcOff, byte[] dst, int len, int sampleRate, float userGain) {
        configure(sampleRate);
        final double targetRms = 0.22;    // pleasant broadcast speech target (~ -13 dBFS)
        final double noiseGateSq = 1e-6;  // -60 dBFS: never boost silence/noise floor
        final double maxBoost = 1.65;     // up to +4.3 dB lift for quiet voices
        final double ceiling = 0.92;      // -0.7 dBFS soft limiter ceiling

        for (int i = 0; i + 1 < len; i += 2) {
            int idx = srcOff + i;
            short s = (short) ((src[idx] & 0xFF) | (src[idx + 1] << 8));
            double x = s / 32768.0;

            // 1. Speaker-tuned EQ chain
            double y = hpf.process(x);
            y = warmthEq.process(y);
            y = presenceEq.process(y);

            // 2. Smooth broadcast dynamics (gentle upward/downward leveling)
            double sq = y * y;
            double coeff = (sq > envSq) ? attackCoeff : releaseCoeff;
            envSq += coeff * (sq - envSq);

            double desiredGain = 1.0;
            if (envSq > noiseGateSq) {
                double rms = Math.sqrt(envSq);
                if (rms > targetRms) {
                    // 2.5:1 gentle downward compression above target
                    double over = rms / targetRms;
                    desiredGain = Math.pow(over, -0.60);
                } else if (rms > 0.018) {
                    // Gentle upward lift for quiet passages, smoothly tapered near noise floor
                    double ratio = targetRms / rms;
                    double lift = Math.min(maxBoost, Math.pow(ratio, 0.35));
                    double blend = Math.min(1.0, (rms - 0.018) / 0.045);
                    desiredGain = 1.0 + (lift - 1.0) * blend;
                }
            }
            compGain += 0.0025 * (desiredGain - compGain);
            y *= compGain * userGain;

            // 3. Soft-knee tanh saturation limiter (never harsh digital clip)
            double absY = Math.abs(y);
            if (absY > 0.72) {
                double excess = (absY - 0.72) / (ceiling - 0.72);
                double shaped = 0.72 + (ceiling - 0.72) * Math.tanh(excess);
                y = (y >= 0.0) ? shaped : -shaped;
            }

            // 4. 5 ms cosine anti-click fade-in at stream start
            if (fadeInRemaining > 0) {
                double p = 1.0 - ((double) fadeInRemaining / fadeInTotal);
                double fade = 0.5 - 0.5 * Math.cos(Math.PI * p);
                y *= fade;
                fadeInRemaining--;
            }

            int out = (int) Math.round(y * 32767.0);
            if (out > 32767) out = 32767;
            else if (out < -32768) out = -32768;
            dst[i] = (byte) (out & 0xFF);
            dst[i + 1] = (byte) ((out >> 8) & 0xFF);
        }
        if ((len & 1) != 0) {
            dst[len - 1] = 0;
        }
    }

    /** Lightweight 100 Hz high-pass filter for MEMS microphone capture (removes thumps/wind). */
    public static final class MicHighPass {
        private final Biquad hpf = new Biquad();
        private int rate = 0;

        public void configure(int sampleRate) {
            if (sampleRate <= 0) sampleRate = 16000;
            if (sampleRate == rate) return;
            rate = sampleRate;
            hpf.configureHighPass(sampleRate, 100.0, 0.70710678);
            hpf.reset();
        }

        public void reset() {
            hpf.reset();
        }

        public void processInPlace(byte[] pcm, int len, int sampleRate) {
            configure(sampleRate);
            for (int i = 0; i + 1 < len; i += 2) {
                short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                double y = hpf.process(s / 32768.0);
                int out = (int) Math.round(y * 32767.0);
                if (out > 32767) out = 32767;
                else if (out < -32768) out = -32768;
                pcm[i] = (byte) (out & 0xFF);
                pcm[i + 1] = (byte) ((out >> 8) & 0xFF);
            }
        }
    }
}
