import com.av.r1.home.SpeechDsp;

public final class AudioDspTest {
    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static byte[] makeSine(int rate, double freqHz, double amp, int samples) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int s = (int) Math.round(Math.sin(2.0 * Math.PI * freqHz * i / rate) * amp * 32767.0);
            if (s > 32767) s = 32767;
            if (s < -32768) s = -32768;
            pcm[i * 2] = (byte) (s & 0xFF);
            pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return pcm;
    }

    private static double rmsOf(byte[] pcm, int startSample, int endSample) {
        double sum = 0.0;
        int n = 0;
        for (int i = startSample; i < endSample; i++) {
            short s = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            double v = s / 32768.0;
            sum += v * v;
            n++;
        }
        return n > 0 ? Math.sqrt(sum / n) : 0.0;
    }

    private static short sampleAt(byte[] pcm, int i) {
        return (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
    }

    public static void main(String[] args) {
        final int rate = 24000;
        final int n = 4800; // 200 ms

        // 1. High-pass filter attenuates 60 Hz rumble strongly while passing 1 kHz speech
        SpeechDsp dsp = new SpeechDsp();
        byte[] subBass = makeSine(rate, 60.0, 0.30, n);
        byte[] outSub = new byte[subBass.length];
        dsp.processPlayback(subBass, 0, outSub, subBass.length, rate, 1.0f);
        double inSubRms = rmsOf(subBass, 1200, n);
        double outSubRms = rmsOf(outSub, 1200, n);
        assertTrue(outSubRms < inSubRms * 0.25, "60 Hz rumble should be attenuated >12 dB, got ratio=" + (outSubRms / inSubRms));

        dsp.resetStream();
        byte[] midTone = makeSine(rate, 1000.0, 0.25, n);
        byte[] outMid = new byte[midTone.length];
        dsp.processPlayback(midTone, 0, outMid, midTone.length, rate, 1.0f);
        double outMidRms = rmsOf(outMid, 1200, n);
        assertTrue(outMidRms > 0.14, "1 kHz voice tone must pass strongly, got rms=" + outMidRms);

        // 2. Presence shelf boosts 3.2 kHz relative to 1 kHz
        dsp.resetStream();
        byte[] presTone = makeSine(rate, 3200.0, 0.20, n);
        byte[] outPres = new byte[presTone.length];
        dsp.processPlayback(presTone, 0, outPres, presTone.length, rate, 1.0f);
        double outPresRms = rmsOf(outPres, 1200, n);
        assertTrue(outPresRms > rmsOf(presTone, 1200, n) * 1.15, "3.2 kHz presence should boost speech clarity");

        // 3. Soft limiter keeps hot signal below hard digital clip (<= 30500)
        dsp.resetStream();
        byte[] hot = makeSine(rate, 3200.0, 0.98, n);
        byte[] outHot = new byte[hot.length];
        dsp.processPlayback(hot, 0, outHot, hot.length, rate, 1.0f);
        int peak = 0;
        for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(sampleAt(outHot, i)));
        assertTrue(peak <= 30500 && peak >= 18000, "soft limiter should cap hot peaks cleanly, peak=" + peak);

        // 4. Silence stays silent (zero noise floor injection)
        dsp.resetStream();
        byte[] silence = new byte[n * 2];
        byte[] outSil = new byte[n * 2];
        dsp.processPlayback(silence, 0, outSil, silence.length, rate, 1.0f);
        assertTrue(rmsOf(outSil, 0, n) == 0.0, "silence must stay exact zero");

        // 5. Anti-click fade-in starts at 0 on sample 0
        dsp.resetStream();
        byte[] step = new byte[200 * 2];
        for (int i = 0; i < 200; i++) {
            step[i * 2] = (byte) (16000 & 0xFF);
            step[i * 2 + 1] = (byte) ((16000 >> 8) & 0xFF);
        }
        byte[] outStep = new byte[step.length];
        dsp.processPlayback(step, 0, outStep, step.length, rate, 1.0f);
        assertTrue(Math.abs(sampleAt(outStep, 0)) <= 2, "fade-in must start at zero to prevent clicks, s0=" + sampleAt(outStep, 0));

        // 6. MicHighPass cuts 40 Hz handling rumble at 16 kHz while preserving 500 Hz voice
        SpeechDsp.MicHighPass micHpf = new SpeechDsp.MicHighPass();
        byte[] rumble = makeSine(16000, 40.0, 0.40, 3200);
        double rumbleIn = rmsOf(rumble, 800, 3200);
        micHpf.processInPlace(rumble, rumble.length, 16000);
        double rumbleOut = rmsOf(rumble, 800, 3200);
        assertTrue(rumbleOut < rumbleIn * 0.25, "mic HPF must attenuate 40 Hz thump");

        micHpf.reset();
        byte[] voice = makeSine(16000, 500.0, 0.30, 3200);
        double voiceIn = rmsOf(voice, 800, 3200);
        micHpf.processInPlace(voice, voice.length, 16000);
        double voiceOut = rmsOf(voice, 800, 3200);
        assertTrue(voiceOut > voiceIn * 0.90, "mic HPF must preserve 500 Hz voice");

        // 7. Hearing Clarity profile boosts 5.2 kHz consonant band stronger than Standard
        SpeechDsp stdDsp = new SpeechDsp();
        stdDsp.setProfile(SpeechDsp.Profile.STANDARD);
        SpeechDsp clarityDsp = new SpeechDsp();
        clarityDsp.setProfile(SpeechDsp.Profile.CLARITY);
        byte[] cons = makeSine(rate, 5200.0, 0.12, n);
        byte[] outStdCons = new byte[cons.length];
        byte[] outClarityCons = new byte[cons.length];
        stdDsp.processPlayback(cons, 0, outStdCons, cons.length, rate, 1.0f);
        clarityDsp.processPlayback(cons, 0, outClarityCons, cons.length, rate, 1.0f);
        assertTrue(rmsOf(outClarityCons, 1200, n) > rmsOf(outStdCons, 1200, n) * 1.35,
                "CLARITY profile must boost 5.2 kHz consonants noticeably over STANDARD");

        // 8. Speech Loudness profile lifts quiet speech strongly while capping hot peaks cleanly
        SpeechDsp loudDsp = new SpeechDsp();
        loudDsp.setProfile(SpeechDsp.Profile.LOUD);
        byte[] quiet = makeSine(rate, 1000.0, 0.05, n);
        byte[] outStdQuiet = new byte[quiet.length];
        byte[] outLoudQuiet = new byte[quiet.length];
        stdDsp.resetStream();
        stdDsp.processPlayback(quiet, 0, outStdQuiet, quiet.length, rate, 1.0f);
        loudDsp.processPlayback(quiet, 0, outLoudQuiet, quiet.length, rate, 1.0f);
        assertTrue(rmsOf(outLoudQuiet, 1200, n) > rmsOf(outStdQuiet, 1200, n) * 1.4,
                "LOUD profile must lift quiet speech significantly over STANDARD");

        loudDsp.resetStream();
        byte[] outLoudHot = new byte[hot.length];
        loudDsp.processPlayback(hot, 0, outLoudHot, hot.length, rate, 1.0f);
        int loudPeak = 0;
        for (int i = 0; i < n; i++) loudPeak = Math.max(loudPeak, Math.abs(sampleAt(outLoudHot, i)));
        assertTrue(loudPeak <= 31800, "LOUD profile must still soft-limit hot peaks, peak=" + loudPeak);

        // 9. BYPASS profile passes 1 kHz through without EQ boost (for BT hearing aids)
        SpeechDsp bypassDsp = new SpeechDsp();
        bypassDsp.setProfile(SpeechDsp.Profile.BYPASS);
        byte[] outBypass = new byte[midTone.length];
        bypassDsp.processPlayback(midTone, 0, outBypass, midTone.length, rate, 1.0f);
        double ratio = rmsOf(outBypass, 1200, n) / rmsOf(midTone, 1200, n);
        assertTrue(ratio > 0.95 && ratio < 1.05, "BYPASS profile must preserve unity gain, ratio=" + ratio);

        System.out.println("AudioDspTest: ALL PASS");
    }
}
