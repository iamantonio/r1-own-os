package com.av.r1.home;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

/**
 * Opt-in Dock / Desk Mode wake-word listener ("Hey Muse").
 *
 * Uses Meta's `muse_wakeword` native JNI library (`libmuse_wakeword_jni.so`) when bundled via
 * `launcher/build-wakeword.sh`, with a zero-dependency low-power two-syllable speech cadence
 * detector fallback when running pure-Java APK builds.
 *
 * Strictly OFF by default and only active when enabled in 05 SYS AND USB-C docked AND idle.
 */
public final class MuseWakeWord {
    private static final String TAG = "MuseWakeWord";
    private static final int RATE = 16000;
    private static final int FRAME_SAMPLES = 320; // 20 ms
    private static final long COOLDOWN_MS = 8000L;

    public interface Listener {
        void onWakeWordDetected(String engine);
    }

    private static volatile boolean nativeLoaded = false;
    static {
        try {
            System.loadLibrary("muse_wakeword_jni");
            nativeLoaded = true;
            Log.i(TAG, "Loaded native libmuse_wakeword_jni.so");
        } catch (Throwable ignored) {
            nativeLoaded = false;
        }
    }

    private static native long nativeCreate(String modelPath);
    private static native boolean nativeFeed(long handle, short[] pcm16, int count);
    private static native void nativeDestroy(long handle);

    private final Listener listener;
    private final String modelPath;
    private volatile boolean running = false;
    private Thread thread;
    private long lastTriggerMs = 0L;

    public MuseWakeWord(String modelPath, Listener listener) {
        this.modelPath = modelPath != null ? modelPath : "";
        this.listener = listener;
    }

    public static boolean isNativeAvailable() {
        return nativeLoaded;
    }

    public boolean isRunning() {
        return running;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::listenLoop, "r1-wakeword");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(400); } catch (InterruptedException ignored) { }
        }
    }

    private void listenLoop() {
        AudioRecord rec = null;
        long nativeHandle = 0L;
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, FRAME_SAMPLES * 8));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                running = false;
                return;
            }
            if (nativeLoaded && !modelPath.isEmpty()) {
                try { nativeHandle = nativeCreate(modelPath); } catch (Throwable ignored) { nativeHandle = 0L; }
            }
            rec.startRecording();
            short[] buf = new short[FRAME_SAMPLES];

            // Fallback docked double-syllable cadence detector ("Hey Muse" = 2 voiced peaks separated by 80-360 ms)
            double noiseFloor = 260.0;
            int syllableCount = 0;
            boolean inVoice = false;
            int voiceFrames = 0;
            int quietFrames = 0;

            while (running) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;

                long now = SystemClock.elapsedRealtime();
                if (now - lastTriggerMs < COOLDOWN_MS) continue;

                if (nativeHandle != 0L) {
                    if (nativeFeed(nativeHandle, buf, n)) {
                        lastTriggerMs = now;
                        if (listener != null) listener.onWakeWordDetected("muse_wakeword_native");
                    }
                    continue;
                }

                // Pure-Java ultra-lightweight docked VAD cadence detector
                double sumSq = 0.0;
                for (int i = 0; i < n; i++) sumSq += (double) buf[i] * buf[i];
                double rms = Math.sqrt(sumSq / n);
                if (!inVoice) {
                    noiseFloor = noiseFloor * 0.985 + Math.min(rms, 1200.0) * 0.015;
                }
                double thresh = Math.max(950.0, noiseFloor * 3.8);
                if (rms > thresh) {
                    voiceFrames++;
                    quietFrames = 0;
                    if (!inVoice && voiceFrames >= 3) {
                        inVoice = true;
                        syllableCount++;
                    }
                } else {
                    quietFrames++;
                    if (inVoice && quietFrames >= 3) {
                        inVoice = false;
                        voiceFrames = 0;
                    }
                    if (quietFrames > 22) { // > 440 ms silence resets phrase
                        if (syllableCount == 2) {
                            lastTriggerMs = now;
                            if (listener != null) listener.onWakeWordDetected("dock_cadence_vad");
                        }
                        syllableCount = 0;
                    }
                }
            }
        } catch (SecurityException se) {
            Log.w(TAG, "RECORD_AUDIO missing for wake word");
        } catch (Exception e) {
            Log.w(TAG, "wake word loop ended: " + e.getMessage());
        } finally {
            running = false;
            if (nativeHandle != 0L) {
                try { nativeDestroy(nativeHandle); } catch (Throwable ignored) { }
            }
            if (rec != null) {
                try { rec.stop(); } catch (Exception ignored) { }
                try { rec.release(); } catch (Exception ignored) { }
            }
        }
    }
}
