package com.av.r1.home;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

/**
 * Opt-in Dock / Desk Mode wake-word listener.
 *
 * Engines, best first: openWakeWord ("Hey Jarvis", on-device ONNX models) when
 * `launcher/fetch-wakeword.sh` has packaged it; Meta's `muse_wakeword` JNI library when
 * bundled via `launcher/build-wakeword.sh`; otherwise a two-syllable speech cadence
 * detector, which also fires on other speech.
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

    /** A packaged wake-word model fed fixed-size 16 kHz chunks (see OwwEngine in src-oww). */
    interface Engine {
        int chunkSamples();
        /** @return true when this chunk completes the wake phrase */
        boolean feed(short[] chunk) throws Exception;
        String name();
        /** Forget audio from earlier runs (the model stays loaded between turns). */
        void reset();
        void close();
    }

    private static final String OWW_ENGINE = "com.av.r1.home.OwwEngine";
    /** Set when the packaged engine failed to start here (e.g. its native library). */
    private static volatile boolean owwFailed = false;

    /** True if this build packages the openWakeWord engine and it hasn't failed to start. */
    public static boolean openWakeWordAvailable(Context ctx) {
        if (owwFailed) return false;
        try {
            Class.forName(OWW_ENGINE);
            ctx.getAssets().open("oww/hey_jarvis_v0.1.onnx").close();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The phrase the active engine listens for, for labels. */
    public static String phrase(Context ctx) {
        return openWakeWordAvailable(ctx) ? "HEY JARVIS" : "HEY MUSE";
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
    private final Context ctx;
    private final String modelPath = "";
    private volatile boolean running = false;
    /** Changes on every start, so a listener thread that outlived stop() can't resume. */
    private volatile int runId = 0;
    /**
     * The model is loaded once and kept across stop/start (the launcher stops the
     * listener for every turn); release() frees it.
     */
    private volatile Engine engine;
    private volatile boolean engineTried = false;
    private Thread thread;
    private long lastTriggerMs = 0L;

    public MuseWakeWord(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    private Engine createEngine() {
        try {
            Class.forName(OWW_ENGINE);
        } catch (Throwable notPackaged) {
            return null; // build without the wake-word files
        }
        try {
            return (Engine) Class.forName(OWW_ENGINE).getDeclaredMethod("create", Context.class).invoke(null, ctx);
        } catch (Throwable t) {
            owwFailed = true;
            Log.w(TAG, "openWakeWord failed to start; using the fallback: " + t);
            return null;
        }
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
        final int id = ++runId;
        thread = new Thread(() -> listenLoop(id), "r1-wakeword");
        thread.setDaemon(true);
        thread.start();
    }

    /** Stops listening and frees the model. */
    public void release() {
        stop();
        Engine e = engine;
        engine = null;
        engineTried = false;
        if (e != null) e.close();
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

    private boolean live(int id) {
        return running && runId == id;
    }

    /** A failing read returns at once; back off instead of spinning a core. */
    private static void readFailed() {
        try { Thread.sleep(20); } catch (InterruptedException ignored) { }
    }

    private void listenLoop(int id) {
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
                if (runId == id) running = false;
                return;
            }
            if (engine == null && !engineTried) {
                engineTried = true;
                engine = createEngine();
            }
            Engine engine = this.engine;
            if (engine == null && nativeLoaded && !modelPath.isEmpty()) {
                try { nativeHandle = nativeCreate(modelPath); } catch (Throwable ignored) { nativeHandle = 0L; }
            }
            rec.startRecording();

            if (engine != null) {
                engine.reset(); // the phrase that triggered last time must not trigger again
                Log.i(TAG, "listening with " + engine.name());
                short[] chunk = new short[engine.chunkSamples()];
                while (live(id)) {
                    int filled = 0;
                    while (live(id) && filled < chunk.length) {
                        int n = rec.read(chunk, filled, chunk.length - filled);
                        if (n <= 0) { readFailed(); break; }
                        filled += n;
                    }
                    if (filled < chunk.length) continue;
                    boolean hit = engine.feed(chunk); // keep feeding during cooldown so context stays current
                    long now = SystemClock.elapsedRealtime();
                    if (hit && now - lastTriggerMs >= COOLDOWN_MS) {
                        lastTriggerMs = now;
                        if (listener != null) listener.onWakeWordDetected(engine.name());
                    }
                }
                return;
            }
            short[] buf = new short[FRAME_SAMPLES];

            // Fallback docked double-syllable cadence detector ("Hey Muse" = 2 voiced peaks separated by 80-360 ms)
            double noiseFloor = 260.0;
            int syllableCount = 0;
            boolean inVoice = false;
            int voiceFrames = 0;
            int quietFrames = 0;

            while (live(id)) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) { readFailed(); continue; }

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
            if (runId == id) running = false;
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
