package com.av.r1.home;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.PlaybackParams;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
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
        final int clipPos;

        PlayItem(byte[] pcm, int sampleRate, boolean isFinal, int gen, int clipPos) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
            this.isFinal = isFinal;
            this.gen = gen;
            this.clipPos = clipPos;
        }
    }

    private static final class SentenceClip {
        final int index;
        String text;
        int sampleRate;
        final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        /** All audio received for this clip, including any the scrub cache had no room for. */
        long receivedBytes = 0L;
        /** No more audio will arrive for this clip (a later clip started, or the stream ended). */
        boolean closed = false;

        SentenceClip(int index, String text, int sampleRate) {
            this.index = index;
            this.text = text != null ? text : "";
            this.sampleRate = sampleRate;
        }
    }

    /**
     * Where playback is, for closed captions: which sentence clip is sounding and how far in.
     * Times count audio handed to the AudioTrack, so they lead the speaker by its buffer (<0.5 s).
     */
    public static final class CaptionClock {
        /** Clip being played, or -1 before any audio of this utterance has played. */
        public int clip = -1;
        public long clipPlayedMs = 0L;
        /** The clip's full length once all of its audio has arrived, else -1. */
        public long clipTotalMs = -1L;
        /** Whole utterance: audio played and audio received so far. */
        public long playedMs = 0L;
        public long queuedMs = 0L;
    }

    private static final int MAX_CLIPS = 48;
    private static final int MAX_CLIP_BYTES = 4 * 1024 * 1024;

    private volatile boolean recording = false;
    private volatile boolean callCapturing = false;
    private volatile boolean playing = false;
    private volatile boolean released = false;
    private volatile boolean lastRecordingWhisper = false;
    private volatile float playbackGain = 1.0f;
    private volatile float speechRate = 1.0f;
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
    private final SpeechDsp speechDsp = new SpeechDsp();
    private volatile boolean dspNeedsReset = true;
    private volatile long playbackQueuedMs = 0L;
    private volatile long playbackPlayedMs = 0L;

    // Tape-deck per-turn sentence cache for zero-latency scrubbing
    private final Object clipLock = new Object();
    private final java.util.ArrayList<SentenceClip> clips = new java.util.ArrayList<>();
    private int totalClipBytes = 0;
    private boolean streamReceivedFinal = false;
    private volatile int activeClipPos = 0;
    private volatile long activeClipStartedAtMs = 0L;
    private volatile long activeClipPlayedBytes = 0L;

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

    public boolean wasLastRecordingWhisper() {
        return lastRecordingWhisper;
    }

    public void setPlaybackGain(float gain) {
        this.playbackGain = Math.max(0.15f, Math.min(1.0f, gain));
    }

    public void setHearingProfile(SpeechDsp.Profile profile) {
        speechDsp.setProfile(profile);
    }

    public void setSpeechRate(float rate) {
        float clamped = Math.max(0.75f, Math.min(1.25f, rate));
        this.speechRate = clamped;
        synchronized (trackLock) {
            if (track != null) applyPlaybackRateLocked(track, clamped);
        }
    }

    public float getSpeechRate() {
        return speechRate;
    }

    private static void applyPlaybackRateLocked(AudioTrack t, float rate) {
        try {
            PlaybackParams pp = new PlaybackParams();
            pp.setSpeed(rate);
            pp.setPitch(1.0f);
            t.setPlaybackParams(pp);
        } catch (Exception e) {
            Log.w(TAG, "setPlaybackParams(" + rate + ") failed: " + e.getMessage());
        }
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
            NoiseSuppressor ns = null;
            AutomaticGainControl agc = null;
            SpeechDsp.MicHighPass micHpf = new SpeechDsp.MicHighPass();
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
                int sid = rec.getAudioSessionId();
                if (enableAec && AcousticEchoCanceler.isAvailable()) {
                    try {
                        aec = AcousticEchoCanceler.create(sid);
                        if (aec != null) aec.setEnabled(true);
                    } catch (Exception ignored) { }
                }
                if (NoiseSuppressor.isAvailable()) {
                    try {
                        ns = NoiseSuppressor.create(sid);
                        if (ns != null) ns.setEnabled(true);
                    } catch (Exception ignored) { }
                }
                if (AutomaticGainControl.isAvailable()) {
                    try {
                        agc = AutomaticGainControl.create(sid);
                        if (agc != null) agc.setEnabled(true);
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
                        micHpf.processInPlace(copy, off, CALL_RATE);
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
                if (ns != null) {
                    try { ns.release(); } catch (Exception ignored) { }
                }
                if (agc != null) {
                    try { agc.release(); } catch (Exception ignored) { }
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
        lastRecordingWhisper = false;
        recording = true;
        recordThread = new Thread(() -> {
            int minBuf = AudioRecord.getMinBufferSize(
                    RECORD_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 2, 6400);
            AudioRecord rec = null;
            NoiseSuppressor ns = null;
            AutomaticGainControl agc = null;
            SpeechDsp.MicHighPass micHpf = new SpeechDsp.MicHighPass();
            int voicedChunks = 0;
            int totalChunks = 0;
            float maxRms = 0f;
            float sumVoicedRms = 0f;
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
                int sid = rec.getAudioSessionId();
                if (NoiseSuppressor.isAvailable()) {
                    try {
                        ns = NoiseSuppressor.create(sid);
                        if (ns != null) ns.setEnabled(true);
                    } catch (Exception ignored) { }
                }
                if (AutomaticGainControl.isAvailable()) {
                    try {
                        agc = AutomaticGainControl.create(sid);
                        if (agc != null) agc.setEnabled(true);
                    } catch (Exception ignored) { }
                }
                rec.startRecording();
                byte[] chunk = new byte[3200]; // 100 ms @ 16 kHz PCM16
                while (recording) {
                    int n = rec.read(chunk, 0, chunk.length);
                    if (n > 0) {
                        micHpf.processInPlace(chunk, n, RECORD_RATE);
                        synchronized (capturedAll) {
                            capturedAll.write(chunk, 0, n);
                        }
                        float rms = computeRms(chunk, n);
                        totalChunks++;
                        if (rms >= 0.010f) {
                            voicedChunks++;
                            maxRms = Math.max(maxRms, rms);
                            sumVoicedRms += rms;
                        }
                        lastRecordingWhisper = (totalChunks >= 5)
                                && (voicedChunks >= 2)
                                && (maxRms <= 0.075f)
                                && ((sumVoicedRms / voicedChunks) <= 0.048f);
                        if (cb != null) cb.onChunk(chunk, n, rms);
                    }
                }
            } catch (SecurityException se) {
                Log.e(TAG, "RECORD_AUDIO permission missing");
            } catch (Exception e) {
                Log.e(TAG, "record error: " + e.getMessage());
            } finally {
                lastRecordingWhisper = (totalChunks >= 5)
                        && (voicedChunks >= 2)
                        && (maxRms <= 0.075f)
                        && ((sumVoicedRms / voicedChunks) <= 0.048f);
                recording = false;
                if (ns != null) {
                    try { ns.release(); } catch (Exception ignored) { }
                }
                if (agc != null) {
                    try { agc.release(); } catch (Exception ignored) { }
                }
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
        synchronized (clipLock) {
            clips.clear();
            totalClipBytes = 0;
            streamReceivedFinal = false;
            activeClipPos = 0;
            activeClipStartedAtMs = 0L;
            activeClipPlayedBytes = 0L;
        }
    }

    /**
     * Files the next sentence: the audio that follows belongs to it. Call it on the thread that
     * delivers the audio (the socket thread), so a sentence's sound never lands in the clip before.
     *
     * @return the clip the sentence's audio goes into (the last clip, shared, once the cache is full)
     */
    public int markIncomingSentence(int index, String text) {
        synchronized (clipLock) {
            String t = text != null ? text : "";
            if (clips.size() < MAX_CLIPS) {
                if (!clips.isEmpty()) clips.get(clips.size() - 1).closed = true;
                clips.add(new SentenceClip(index, t, 24000));
            } else {
                SentenceClip last = clips.get(clips.size() - 1);
                last.text = last.text.isEmpty() ? t : (last.text + " " + t);
            }
            return clips.size() - 1;
        }
    }

    /** Snapshot of the playback position for captions (see {@link CaptionClock}). */
    public void readCaptionClock(CaptionClock out) {
        out.playedMs = playbackPlayedMs;
        out.queuedMs = playbackQueuedMs;
        synchronized (clipLock) {
            int pos = activeClipPos;
            if (activeClipStartedAtMs == 0L || pos < 0 || pos >= clips.size()) {
                out.clip = -1;
                out.clipPlayedMs = 0L;
                out.clipTotalMs = -1L;
                return;
            }
            SentenceClip c = clips.get(pos);
            long bytesPerSec = Math.max(1, c.sampleRate) * 2L;
            out.clip = pos;
            out.clipPlayedMs = (activeClipPlayedBytes * 1000L) / bytesPerSec;
            out.clipTotalMs = c.closed ? (c.receivedBytes * 1000L) / bytesPerSec : -1L;
        }
    }

    /**
     * Enqueues a streaming TTS PCM chunk without blocking the caller (e.g. WebSocket reader thread).
     */
    public void playPcmChunk(byte[] pcm, int sampleRate, boolean isFinal) {
        if (released) return;
        synchronized (clipLock) {
            int gen = playGen.get();
            if (isFinal) {
                streamReceivedFinal = true;
                if (!clips.isEmpty()) clips.get(clips.size() - 1).closed = true;
            }
            if (pcm != null && pcm.length > 0) {
                if (clips.isEmpty()) {
                    clips.add(new SentenceClip(0, "", sampleRate > 0 ? sampleRate : 24000));
                }
                SentenceClip currentClip = clips.get(clips.size() - 1);
                if (currentClip.text.isEmpty()
                        && currentClip.pcm.size() >= 168_000
                        && clips.size() < MAX_CLIPS) {
                    currentClip.closed = true;
                    currentClip = new SentenceClip(clips.size(), "", sampleRate > 0 ? sampleRate : 24000);
                    clips.add(currentClip);
                }
                if (sampleRate > 0) currentClip.sampleRate = sampleRate;
                currentClip.receivedBytes += pcm.length;
                if (totalClipBytes + pcm.length <= MAX_CLIP_BYTES) {
                    currentClip.pcm.write(pcm, 0, pcm.length);
                    totalClipBytes += pcm.length;
                }
            }
            int clipPos = Math.max(0, clips.size() - 1);
            if (pcm != null && pcm.length > 0) {
                playing = true;
                if (sampleRate > 0) {
                    playbackQueuedMs += (pcm.length * 1000L) / (sampleRate * 2L);
                }
            }
            if (!playQueue.offer(new PlayItem(pcm, sampleRate, isFinal, gen, clipPos))) {
                // Queue saturated; drop oldest non-final chunk to prevent blocking WS reader
                playQueue.poll();
                playQueue.offer(new PlayItem(pcm, sampleRate, isFinal, gen, clipPos));
            }
        }
    }

    /**
     * Zero-latency tape-deck sentence scrubber.
     * @param delta < 0 to rewind (restarts current sentence if > 1.4 s in, else previous), > 0 to skip forward.
     * @return { 1-based target index, total clips, skippedToEnd (1 or 0) }, or null if no clips cached.
     */
    public int[] scrubSentence(int delta) {
        synchronized (clipLock) {
            if (clips.isEmpty()) return null;
            int total = clips.size();
            int cur = Math.max(0, Math.min(total - 1, activeClipPos));
            int target;
            if (delta < 0) {
                long elapsed = activeClipStartedAtMs > 0L
                        ? (android.os.SystemClock.elapsedRealtime() - activeClipStartedAtMs)
                        : 0L;
                if (activeClipStartedAtMs > 0L && elapsed > 1400L) {
                    target = cur;
                } else {
                    target = Math.max(0, cur - 1);
                }
            } else {
                target = cur + 1;
            }

            int newGen = playGen.incrementAndGet();
            playQueue.clear();
            prevSpeechRms = 0f;
            dspNeedsReset = true;
            synchronized (trackLock) {
                AudioTrack t = track;
                if (t != null) {
                    try {
                        t.pause();
                        t.flush();
                    } catch (Exception ignored) { }
                }
            }

            if (target >= total) {
                playing = false;
                resetSpeechCallbacks();
                return new int[]{ total, total, 1 };
            }

            final int chunkBytes = 9600;
            java.util.ArrayList<PlayItem> items = new java.util.ArrayList<>();
            int lastRate = 24000;
            for (int i = target; i < total; i++) {
                SentenceClip clip = clips.get(i);
                byte[] data = clip.pcm.toByteArray();
                int rate = clip.sampleRate > 0 ? clip.sampleRate : 24000;
                lastRate = rate;
                if (data.length == 0) continue;
                for (int off = 0; off < data.length; off += chunkBytes) {
                    int n = Math.min(chunkBytes, data.length - off);
                    byte[] slice = new byte[n];
                    System.arraycopy(data, off, slice, 0, n);
                    items.add(new PlayItem(slice, rate, false, newGen, i));
                }
            }

            if (items.isEmpty()) {
                if (streamReceivedFinal) {
                    playQueue.offer(new PlayItem(null, lastRate, true, newGen, target));
                }
            } else {
                int lastIdx = items.size() - 1;
                for (int k = 0; k < items.size(); k++) {
                    PlayItem pi = items.get(k);
                    if (k == lastIdx && streamReceivedFinal) {
                        pi = new PlayItem(pi.pcm, pi.sampleRate, true, pi.gen, pi.clipPos);
                    }
                    playQueue.offer(pi);
                }
            }

            activeClipPos = target;
            activeClipStartedAtMs = android.os.SystemClock.elapsedRealtime();
            activeClipPlayedBytes = 0L;
            playing = true;
            return new int[]{ target + 1, total, 0 };
        }
    }

    public void stopPlayback() {
        playGen.incrementAndGet();
        playing = false;
        prevSpeechRms = 0f;
        dspNeedsReset = true;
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
        byte[] dspScratch = null;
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
                if (item.clipPos != activeClipPos || activeClipStartedAtMs == 0L) {
                    activeClipPos = item.clipPos;
                    activeClipStartedAtMs = android.os.SystemClock.elapsedRealtime();
                    activeClipPlayedBytes = 0L;
                }
                AudioTrack t = ensureTrack(item.sampleRate);
                if (t != null && item.gen == playGen.get()) {
                    if (dspNeedsReset) {
                        speechDsp.configure(item.sampleRate);
                        speechDsp.resetStream();
                        dspNeedsReset = false;
                    }
                    if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                        try { t.play(); } catch (Exception ignored) { }
                    }
                    playing = true;
                    // Slice into ~25 ms frames so viseme lip-sync updates smoothly at ~40 Hz
                    int sliceBytes = Math.max(480, ((item.sampleRate / 40) * 2) & ~1);
                    int off = 0;
                    while (off < item.pcm.length && !released && item.gen == playGen.get()) {
                        int n = Math.min(sliceBytes, item.pcm.length - off);
                        if (dspScratch == null || dspScratch.length < n) {
                            dspScratch = new byte[n];
                        }
                        speechDsp.processPlayback(item.pcm, off, dspScratch, n, item.sampleRate, playbackGain);
                        emitSpeechFeatures(dspScratch, 0, n, item.sampleRate);
                        try {
                            int written = t.write(dspScratch, 0, n);
                            if (written <= 0) break;
                            if (item.sampleRate > 0) {
                                playbackPlayedMs += (written * 1000L) / (item.sampleRate * 2L);
                            }
                            if (item.gen == playGen.get()) activeClipPlayedBytes += written;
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
                dspNeedsReset = true;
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
                    .setBufferSizeInBytes(Math.max(minBuf * 3, 24000))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            trackRate = sampleRate;
            if (Math.abs(speechRate - 1.0f) > 0.01f) {
                applyPlaybackRateLocked(track, speechRate);
            }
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
