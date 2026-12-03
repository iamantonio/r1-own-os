package com.av.r1.home;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Half-duplex PTT audio engine:
 * - Captures 16 kHz mono PCM16 via AudioRecord with live RMS meter callback.
 * - Plays back 24 kHz mono PCM16 streaming TTS chunks on a dedicated background playback thread
 *   (decoupled from the WebSocket reader thread) with generation-fenced instant barge-in stop.
 */
public final class AudioEngine {
    private static final String TAG = "R1Audio";
    public static final int RECORD_RATE = 16000;
    public static final int CALL_RATE = 24000;
    public static final int CALL_FRAME_BYTES = 1920; // 40 ms @ 24 kHz mono PCM16LE

    public interface RecordCallback {
        void onChunk(byte[] pcm, int len, float rmsNorm);
    }

    public interface PlaybackLevelCallback {
        void onPlaybackLevel(float rmsNorm);
    }

    public interface PlaybackVisemeCallback {
        /**
         * Called at ~40 Hz during TTS playback with live acoustic speech features:
         * @param rms       overall voice amplitude (0..1)
         * @param mouthOpen vowel/jaw openness from low-mid energy (0..1)
         * @param mouthWide lip spread vs rounding from spectral balance / ZCR (0=round "oo", 0.5=neutral "ah", 1=wide "ee/s")
         * @param emphasis  syllable onset / stress spike (0..1)
         */
        void onPlaybackViseme(float rms, float mouthOpen, float mouthWide, float emphasis);
    }

    public interface PlaybackCompleteCallback {
        void onPlaybackComplete();
    }

    private static final class PlayItem {
        final byte[] pcm;
        final int sampleRate;
        final boolean isFinal;
        final int gen;

        PlayItem(byte[] pcm, int sampleRate, boolean isFinal, int gen) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
            this.isFinal = isFinal;
            this.gen = gen;
        }
    }

    private volatile boolean recording = false;
    private volatile boolean callCapturing = false;
    private volatile boolean playing = false;
    private volatile boolean released = false;
    private volatile PlaybackLevelCallback playbackLevelCb;
    private volatile PlaybackVisemeCallback playbackVisemeCb;
    private volatile PlaybackCompleteCallback playbackCompleteCb;
    private float prevSpeechRms = 0f;
    private Thread recordThread;
    private Thread callRecordThread;
    private final ByteArrayOutputStream capturedAll = new ByteArrayOutputStream();

    // Dedicated playback worker & generation fence for instant non-blocking barge-in
    private final LinkedBlockingQueue<PlayItem> playQueue = new LinkedBlockingQueue<>(512);
    private final AtomicInteger playGen = new AtomicInteger(1);
    private final Object trackLock = new Object();
    private volatile AudioTrack track;
    private int trackRate = 0;
    private final Thread playThread;
    private volatile long playbackQueuedMs = 0L;
    private volatile long playbackPlayedMs = 0L;

    public AudioEngine() {
        playThread = new Thread(this::playbackLoop, "r1-audio-play");
        playThread.setDaemon(true);
        playThread.start();
    }

    public void setPlaybackLevelCallback(PlaybackLevelCallback cb) {
        this.playbackLevelCb = cb;
    }

    public void setPlaybackVisemeCallback(PlaybackVisemeCallback cb) {
        this.playbackVisemeCb = cb;
    }

    public void setPlaybackCompleteCallback(PlaybackCompleteCallback cb) {
        this.playbackCompleteCb = cb;
    }

    public boolean isRecording() {
        return recording;
    }

    public boolean isCallCapturing() {
        return callCapturing;
    }

    public boolean isPlaying() {
        return playing;
    }

    /** Starts 24 kHz mono PCM16LE 40 ms frame capture for Muse Realtime VoiceCall/VideoCall with optional AEC. */
    public void startCallCapture(final boolean enableAec, final RecordCallback cb) {
        if (callCapturing) return;
        if (recording) stopRecording();
        callCapturing = true;
        callRecordThread = new Thread(() -> {
            int minBuf = AudioRecord.getMinBufferSize(
                    CALL_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 2, CALL_FRAME_BYTES * 4);
            AudioRecord rec = null;
            AcousticEchoCanceler aec = null;
            try {
                int src = enableAec
                        ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        : MediaRecorder.AudioSource.VOICE_RECOGNITION;
                rec = new AudioRecord(
                        src,
                        CALL_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize);
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "Call AudioRecord init failed");
                    callCapturing = false;
                    return;
                }
                if (enableAec && AcousticEchoCanceler.isAvailable()) {
                    try {
                        aec = AcousticEchoCanceler.create(rec.getAudioSessionId());
                        if (aec != null) aec.setEnabled(true);
                    } catch (Exception ignored) { }
                }
                rec.startRecording();
                byte[] frame = new byte[CALL_FRAME_BYTES];
                while (callCapturing && !released) {
                    int off = 0;
                    while (off < frame.length && callCapturing && !released) {
                        int n = rec.read(frame, off, frame.length - off);
                        if (n <= 0) break;
                        off += n;
                    }
                    if (off > 0 && callCapturing && cb != null) {
                        byte[] copy = new byte[off];
                        System.arraycopy(frame, 0, copy, 0, off);
                        cb.onChunk(copy, off, computeRms(copy, off));
                    }
                }
            } catch (SecurityException se) {
                Log.e(TAG, "RECORD_AUDIO missing for call capture");
            } catch (Exception e) {
                Log.e(TAG, "call capture error: " + e.getMessage());
            } finally {
                callCapturing = false;
                if (aec != null) {
                    try { aec.release(); } catch (Exception ignored) { }
                }
                if (rec != null) {
                    try { rec.stop(); } catch (Exception ignored) { }
                    try { rec.release(); } catch (Exception ignored) { }
                }
            }
        }, "r1-call-rec");
        callRecordThread.setDaemon(true);
        callRecordThread.start();
    }

    public void stopCallCapture() {
        callCapturing = false;
        Thread t = callRecordThread;
        callRecordThread = null;
        if (t != null) {
            try { t.join(400); } catch (InterruptedException ignored) { }
        }
    }

    public void flushPlaybackImmediate() {
        stopPlayback();
    }

    public void startRecording(final RecordCallback cb) {
        if (recording) return;
        stopPlayback();
        synchronized (capturedAll) {
            capturedAll.reset();
        }
        recording = true;
        recordThread = new Thread(() -> {
            int minBuf = AudioRecord.getMinBufferSize(
                    RECORD_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 2, 6400);
            AudioRecord rec = null;
            try {
                rec = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        RECORD_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize);
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord init failed");
                    recording = false;
                    return;
                }
                rec.startRecording();
                byte[] chunk = new byte[3200]; // 100 ms @ 16 kHz PCM16
                while (recording) {
                    int n = rec.read(chunk, 0, chunk.length);
                    if (n > 0) {
                        synchronized (capturedAll) {
                            capturedAll.write(chunk, 0, n);
                        }
                        float rms = computeRms(chunk, n);
                        if (cb != null) cb.onChunk(chunk, n, rms);
                    }
                }
            } catch (SecurityException se) {
                Log.e(TAG, "RECORD_AUDIO permission missing");
            } catch (Exception e) {
                Log.e(TAG, "record error: " + e.getMessage());
            } finally {
                recording = false;
                if (rec != null) {
                    try { rec.stop(); } catch (Exception ignored) { }
                    try { rec.release(); } catch (Exception ignored) { }
                }
            }
        }, "r1-audio-rec");
        recordThread.setDaemon(true);
        recordThread.start();
    }

    public byte[] stopRecording() {
        recording = false;
        Thread t = recordThread;
        if (t != null) {
            try { t.join(400); } catch (InterruptedException ignored) { }
        }
        synchronized (capturedAll) {
            return capturedAll.toByteArray();
        }
    }

    public long getPlaybackPlayedMs() {
        return playbackPlayedMs;
    }

    public long getPlaybackQueuedMs() {
        return playbackQueuedMs;
    }

    public void resetPlaybackClock() {
        playbackQueuedMs = 0L;
        playbackPlayedMs = 0L;
    }

    /**
     * Enqueues a streaming TTS PCM chunk without blocking the caller (e.g. WebSocket reader thread).
     */
    public void playPcmChunk(byte[] pcm, int sampleRate, boolean isFinal) {
        if (released) return;
        int gen = playGen.get();
        if (pcm != null && pcm.length > 0) {
            playing = true;
            if (sampleRate > 0) {
                playbackQueuedMs += (pcm.length * 1000L) / (sampleRate * 2L);
            }
        }
        if (!playQueue.offer(new PlayItem(pcm, sampleRate, isFinal, gen))) {
            // Queue saturated; drop oldest non-final chunk to prevent blocking WS reader
            playQueue.poll();
            playQueue.offer(new PlayItem(pcm, sampleRate, isFinal, gen));
        }
    }

    public void stopPlayback() {
        playGen.incrementAndGet();
        playing = false;
        prevSpeechRms = 0f;
        playbackQueuedMs = 0L;
        playbackPlayedMs = 0L;
        playQueue.clear();
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Exception ignored) { }
        }
        resetSpeechCallbacks();
    }

    public void release() {
        released = true;
        recording = false;
        callCapturing = false;
        playGen.incrementAndGet();
        playing = false;
        playQueue.clear();
        playThread.interrupt();
        synchronized (trackLock) {
            if (track != null) {
                try { track.stop(); } catch (Exception ignored) { }
                try { track.release(); } catch (Exception ignored) { }
                track = null;
            }
        }
    }

    private void playbackLoop() {
        while (!released) {
            PlayItem item;
            try {
                item = playQueue.take();
            } catch (InterruptedException ie) {
                if (released) break;
                continue;
            }
            if (released || item.gen != playGen.get()) continue;

            if (item.pcm != null && item.pcm.length > 0) {
                AudioTrack t = ensureTrack(item.sampleRate);
                if (t != null && item.gen == playGen.get()) {
                    if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                        try { t.play(); } catch (Exception ignored) { }
                    }
                    playing = true;
                    // Slice into ~25 ms frames so viseme lip-sync updates smoothly at ~40 Hz
                    int sliceBytes = Math.max(480, ((item.sampleRate / 40) * 2) & ~1);
                    int off = 0;
                    while (off < item.pcm.length && !released && item.gen == playGen.get()) {
                        int n = Math.min(sliceBytes, item.pcm.length - off);
                        emitSpeechFeatures(item.pcm, off, n, item.sampleRate);
                        try {
                            int written = t.write(item.pcm, off, n);
                            if (written <= 0) break;
                            if (item.sampleRate > 0) {
                                playbackPlayedMs += (written * 1000L) / (item.sampleRate * 2L);
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "AudioTrack write interrupted: " + e.getMessage());
                            break;
                        }
                        off += n;
                    }
                }
            }

            if (item.isFinal && item.gen == playGen.get()) {
                playing = false;
                prevSpeechRms = 0f;
                AudioTrack t = track;
                // stop() in MODE_STREAM lets already-buffered samples drain cleanly, then idles the audio HAL
                if (t != null && t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    try { t.stop(); } catch (Exception ignored) { }
                }
                resetSpeechCallbacks();
                PlaybackCompleteCallback ccb = playbackCompleteCb;
                if (ccb != null) ccb.onPlaybackComplete();
            }
        }
    }

    private void resetSpeechCallbacks() {
        PlaybackLevelCallback cb = playbackLevelCb;
        if (cb != null) cb.onPlaybackLevel(0f);
        PlaybackVisemeCallback vcb = playbackVisemeCb;
        if (vcb != null) vcb.onPlaybackViseme(0f, 0f, 0.5f, 0f);
    }

    private AudioTrack ensureTrack(int sampleRate) {
        synchronized (trackLock) {
            if (released) return null;
            if (track != null && trackRate == sampleRate) return track;
            if (track != null) {
                try { track.release(); } catch (Exception ignored) { }
                track = null;
            }
            int minBuf = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            trackRate = sampleRate;
            track.play();
            return track;
        }
    }

    private void emitSpeechFeatures(byte[] pcm, int off, int len, int sampleRate) {
        PlaybackLevelCallback lcb = playbackLevelCb;
        PlaybackVisemeCallback vcb = playbackVisemeCb;
        if (lcb == null && vcb == null) return;
        int samples = len / 2;
        if (samples < 4) return;

        double sumSq = 0.0;
        double lowSq = 0.0;
        double hiSq = 0.0;
        int zc = 0;
        double lp = 0.0;
        // 1-pole low-pass around ~850 Hz to isolate fundamental + F1 vowel jaw energy
        double lpAlpha = (sampleRate > 0) ? Math.min(0.45, (2.0 * Math.PI * 850.0) / sampleRate) : 0.22;
        int prevS = 0;

        for (int i = 0; i + 1 < len; i += 2) {
            int idx = off + i;
            short s = (short) ((pcm[idx] & 0xFF) | (pcm[idx + 1] << 8));
            double v = s;
            sumSq += v * v;

            lp += lpAlpha * (v - lp);
            lowSq += lp * lp;

            double diff = v - prevS;
            hiSq += diff * diff;
            if ((s >= 0 && prevS < 0) || (s < 0 && prevS >= 0)) zc++;
            prevS = s;
        }

        double rawRms = Math.sqrt(sumSq / samples);
        double lowRms = Math.sqrt(lowSq / samples);
        double hiRms = Math.sqrt(hiSq / samples);

        float rms = (float) Math.min(1.0, Math.max(0.0, rawRms / 9000.0));
        // Gentle non-linear boost so soft syllables still visibly articulate the mouth
        float mouthOpen = (float) Math.min(1.0, Math.pow(Math.min(1.0, lowRms / 7200.0), 0.72));
        if (rms < 0.045f) mouthOpen = 0f;

        // Spectral tilt + zero-crossing rate separates rounded vowels ("oh"/"oo") from spread ("ee"/"s")
        float zcrNorm = (float) Math.min(1.0, (zc / (double) samples) * 7.5);
        float hiRatio = (float) Math.min(1.0, hiRms / (lowRms + 900.0));
        float mouthWide = Math.max(0.08f, Math.min(1.0f, 0.22f + 0.48f * hiRatio + 0.35f * zcrNorm));

        float delta = Math.max(0f, rms - prevSpeechRms * 0.82f);
        float emphasis = Math.min(1f, delta * 2.8f);
        prevSpeechRms = prevSpeechRms * 0.65f + rms * 0.35f;

        if (lcb != null) lcb.onPlaybackLevel(rms);
        if (vcb != null) vcb.onPlaybackViseme(rms, mouthOpen, mouthWide, emphasis);
    }

    private static float computeRms(byte[] pcm, int len) {
        if (len < 2) return 0f;
        double sum = 0;
        int samples = len / 2;
        for (int i = 0; i + 1 < len; i += 2) {
            int s = (pcm[i] & 0xFF) | (pcm[i + 1] << 8);
            sum += (double) s * s;
        }
        double rms = Math.sqrt(sum / samples) / 14000.0;
        return (float) Math.min(1.0, Math.max(0.0, rms));
    }
}
